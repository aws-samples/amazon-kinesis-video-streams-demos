import jenkins.model.*
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

START_TIMESTAMP = new Date().getTime()
HAS_ERROR = false

RUNNING_NODES=0

// IoT identity prefix. With IoT the stream is named after the thing (p<prefix>_thing), so develop builds use
// their own per-node things to stay off the release streams. Create them once with generate-iot-credentials.sh.
def iotPrefix(params) {
  return params.KVS_SDK_TRACK == 'develop' ? "dev${env.NODE_NAME}" : "${env.NODE_NAME}"
}

// Per-layer refs for the develop track (KVS_PIC_REF and KVS_PRODUCER_C_REF), passed to cmake.
// Empty keeps the KvsSdkSource.cmake default, develop. The release track ignores them.
DEVELOP_REF_NAMES = ['KVS_PIC_REF', 'KVS_PRODUCER_C_REF']

// The string goes on the cmake command line, so only -D<NAME>=<value> entries made of safe characters are allowed.
@NonCPS
def isValidCmakeArgs(args) {
  def trimmed = args?.trim()
  if (!trimmed) {
    return true
  }
  return trimmed.split(/\s+/).every { it ==~ /-D[A-Za-z_][A-Za-z0-9_]*(:[A-Z]+)?=[A-Za-z0-9._\/+,:=@-]*/ }
}

// Develop-track cmake flags: the per-layer refs.
def developRefFlags(params) {
  if (params.KVS_SDK_TRACK != 'develop') {
    return ''
  }
  def flags = ''
  for (def name in DEVELOP_REF_NAMES) {
    def ref = params[name]?.trim()
    if (ref) {
      // The ref is placed on the cmake command line, so only allow characters a git ref can use.
      if (!(ref ==~ /[A-Za-z0-9._\/-]+/)) {
        error "Invalid ${name} '${ref}'"
      }
      flags += " -D${name}=${ref}"
    }
  }
  return flags
}

// EXTRA_CMAKE_ARGS on either track, normalised to single spaces. Empty when unset.
def extraCmakeArgs(params) {
  def extraArgs = params.EXTRA_CMAKE_ARGS?.trim()
  if (!extraArgs) {
    return ''
  }
  if (!isValidCmakeArgs(extraArgs)) {
    error "Invalid EXTRA_CMAKE_ARGS '${extraArgs}'. Use -D<NAME>=<value> entries separated by spaces."
  }
  return extraArgs.split(/\s+/).join(' ')
}

def buildProducer(params) {
  // cert_setup.sh runs with AWS_PROFILE=default: it uses the node's default AWS profile, as before, not the STS credentials exported in this build.
  // A develop-track build always starts from a clean build dir so FetchContent re-resolves the branch heads
  // instead of reusing the SDK sources cached by the previous iteration.
  def cleanBuildDir = params.KVS_SDK_TRACK == 'develop' ? 'rm -rf build &&' : ''
  // A release-track build reuses build/, and cmake keeps -D values in CMakeCache.txt. Wipe build/ when
  // EXTRA_CMAKE_ARGS differs from the last successful build, so removed arguments do not linger.
  def extraArgs = extraCmakeArgs(params)
  def wipeOnArgsChange = params.KVS_SDK_TRACK == 'develop' ? '' : """
    if [ "\$(cat .extra-cmake-args 2>/dev/null)" != '${extraArgs}' ]; then
      echo "Extra cmake args changed since the last build, wiping build/" &&
      rm -rf build .extra-cmake-args
    fi &&
  """
  def recordArgs = params.KVS_SDK_TRACK == 'develop' ? '' : "&& echo '${extraArgs}' > ../.extra-cmake-args"
  sh  """
    cd ./canary/producer-c &&
    chmod a+x cert_setup.sh &&
    AWS_PROFILE=default ./cert_setup.sh ${iotPrefix(params)} &&
    ${cleanBuildDir}
    ${wipeOnArgsChange}
    mkdir -p build &&
    cd build && 
    cmake .. -DKVS_SDK_TRACK=${params.KVS_SDK_TRACK}${developRefFlags(params)} ${extraArgs} && 
    make -j4 ${recordArgs}
  """
}

def buildConsumer(envs) {
  withEnv(envs) {
    sh '''
        PATH="$JAVA_HOME/bin:$PATH"
        export PATH="$M2_HOME/bin:$PATH"
        cd $WORKSPACE/canary/consumer-java
        make -j4
    '''
  }
}
  
def withRunnerWrapper(envs, fn) {
    withEnv(envs) {
        try {
            fn()
        } catch (FlowInterruptedException err) {
            echo 'Aborted due to cancellation'
            throw err
        } catch (err) {
            HAS_ERROR = true
            // Ignore errors so that we can auto recover by retrying
            unstable err.toString()
        }
    }
}

def runClient(isProducer, params) {
    def consumerEnvs = [        
        'JAVA_HOME': "/usr/lib/jvm/default-java",
        'M2_HOME': "/usr/share/maven"
    ].collect({k,v -> "${k}=${v}" })

    // TODO: get the branch and version from orchestrator
    if (params.FIRST_ITERATION) {

        // TODO: Move to deletDir(). deleteDir() causes an exception right now 
        sh """
            cd $WORKSPACE
            rm -rf *
        """
    }
    
    def consumerStartUpDelay = 45
    echo "NODE_NAME = ${env.NODE_NAME}"
    checkout([
        scm: [
            $class: 'GitSCM', 
            branches: [[name: params.GIT_HASH]],
            userRemoteConfigs: [[url: params.GIT_URL]]
        ]
    ])

    RUNNING_NODES++
    echo "Number of running nodes: ${RUNNING_NODES}"
    if(isProducer) {
        buildProducer(params)
    }
    else {
        // This is to make sure that the consumer does not make RUNNING_NODES
        // zero before producer build starts. Should handle this in a better
        // way
        sleep consumerStartUpDelay
        buildConsumer(consumerEnvs)
    }

    RUNNING_NODES--
    echo "Number of running nodes after build: ${RUNNING_NODES}"
    waitUntil {
        RUNNING_NODES == 0
    }
    
    echo "Done waiting in NODE_NAME = ${env.NODE_NAME}"

    def scripts_dir = "$WORKSPACE/canary/producer-c"
    def endpoint = "${scripts_dir}/iot-credential-provider.txt"
    def prefix = iotPrefix(params)
    def core_cert_file = "${scripts_dir}/p${prefix}_certificate.pem"
    def private_key_file = "${scripts_dir}/p${prefix}_private.key"
    def role_alias = "p${prefix}_role_alias"
    def thing_name = "p${prefix}_thing"

    def envs = [
        'JAVA_HOME': "/opt/jdk-13.0.1",
        'M2_HOME': "/opt/apache-maven-3.6.3",
        'AWS_KVS_LOG_LEVEL': params.AWS_KVS_LOG_LEVEL,
        'CANARY_STREAM_NAME': "${env.JOB_NAME}",
        'CANARY_LABEL': params.RUNNER_LABEL,
        'CANARY_TYPE': params.CANARY_TYPE,
        'FRAGMENT_SIZE_IN_BYTES' : params.FRAGMENT_SIZE_IN_BYTES,
        'CANARY_DURATION_IN_SECONDS': params.CANARY_DURATION_IN_SECONDS,
        'AWS_DEFAULT_REGION': params.AWS_DEFAULT_REGION,
        'CANARY_RUN_SCENARIO': params.CANARY_RUN_SCENARIO,
        'TRACK_TYPE': params.TRACK_TYPE,
        'CANARY_USE_IOT_PROVIDER': params.USE_IOT,
        'AWS_IOT_CORE_CREDENTIAL_ENDPOINT': "${endpoint}",
        'AWS_IOT_CORE_CERT': "${core_cert_file}",
        'AWS_IOT_CORE_PRIVATE_KEY': "${private_key_file}",
        'AWS_IOT_CORE_ROLE_ALIAS': "${role_alias}",
        'AWS_IOT_CORE_THING_NAME': "${thing_name}"
    ].collect({k,v -> "${k}=${v}" })

    if(!isProducer) {
        // Run consumer
        withRunnerWrapper(envs) {
            sh '''
                cd $WORKSPACE/canary/consumer-java
                java -classpath target/aws-kinesisvideo-producer-sdk-canary-consumer-1.0-SNAPSHOT.jar:$(cat tmp_jar) -Daws.accessKeyId=${AWS_ACCESS_KEY_ID} -Daws.secretKey=${AWS_SECRET_ACCESS_KEY} -Daws.sessionToken=${AWS_SESSION_TOKEN} com.amazon.kinesis.video.canary.consumer.ProducerSdkCanaryConsumer
            '''
        }
    }
    else {
        withRunnerWrapper(envs) {
            sh """
                echo "Running producer"
                ls ./canary/producer-c
                cd ./canary/producer-c/build && 
                ./kvsProducerSampleCloudwatch
            """
        }
    }
}

pipeline {
    agent {
        label params.PRODUCER_NODE_LABEL
    }

    parameters {
        choice(name: 'AWS_KVS_LOG_LEVEL', choices: ["1", "2", "3", "4", "5"])
        string(name: 'PRODUCER_NODE_LABEL')
        string(name: 'CONSUMER_NODE_LABEL')
        string(name: 'GIT_URL')
        string(name: 'GIT_HASH')
        string(name: 'CANARY_TYPE')
        string(name: 'FRAGMENT_SIZE_IN_BYTES')
        string(name: 'RUNNER_LABEL')
        string(name: 'CANARY_DURATION_IN_SECONDS')
        string(name: 'MIN_RETRY_DELAY_IN_SECONDS')
        string(name: 'AWS_DEFAULT_REGION')
        string(name: 'CANARY_RUN_SCENARIO')
        string(name: 'TRACK_TYPE')
        // release: Producer C master with its pinned PIC tag. develop: PIC and Producer C from develop.
        choice(name: 'KVS_SDK_TRACK', choices: ["release", "develop"])
        string(name: 'KVS_PIC_REF', defaultValue: '', description: 'amazon-kinesis-video-streams-pic ref for the develop track. Empty means develop.')
        string(name: 'KVS_PRODUCER_C_REF', defaultValue: '', description: 'amazon-kinesis-video-streams-producer-c ref for the develop track. Empty means develop.')
        string(name: 'EXTRA_CMAKE_ARGS', defaultValue: '', description: 'Extra cmake arguments, -D<NAME>=<value> entries separated by spaces.')
        booleanParam(name: 'FIRST_ITERATION', defaultValue: true)
        booleanParam(name: 'USE_IOT')
    }

    // Set the role ARN to environment to avoid string interpolation to follow Jenkins security guidelines.
    environment {
        AWS_KVS_STS_ROLE_ARN = credentials('CANARY_STS_ROLE_ARN')
    }

    stages {
        stage('Echo params') {
            steps {
                echo params.toString()
            }
        }
        
        stage('Fetch STS credentials and export to env vars') {
            steps {
                script {
                    def assumeRoleOutput = sh(script: 'aws sts assume-role --role-arn $AWS_KVS_STS_ROLE_ARN --role-session-name roleSessionName --duration-seconds 43200 --output json',
                                                returnStdout: true
                                                ).trim()
                    def assumeRoleJson = readJSON text: assumeRoleOutput

                    env.AWS_ACCESS_KEY_ID = assumeRoleJson.Credentials.AccessKeyId
                    env.AWS_SECRET_ACCESS_KEY = assumeRoleJson.Credentials.SecretAccessKey
                    env.AWS_SESSION_TOKEN = assumeRoleJson.Credentials.SessionToken
                }
            }
        }

        stage('Set build description') {
            steps {
                script {
                    currentBuild.displayName = "${params.CANARY_TYPE}-${params.RUNNER_LABEL} [#${BUILD_NUMBER}]"
                    currentBuild.description = "Executed on: ${NODE_NAME}\nSDK track: ${params.KVS_SDK_TRACK}${developRefFlags(params)}\nExtra cmake args: ${extraCmakeArgs(params) ?: 'none'}\n"
                }
            }
        }
        stage('Run') {
            failFast true
            parallel {
                stage('Producer') {
                    steps {
                        script {
                            runClient(true, params)
                        }
                    }
                }
                stage('Consumer') {
                    agent {
                        label params.CONSUMER_NODE_LABEL
                    }
                    steps {
                        script {

                            // Only run consumer if it is not intermittent scenario
                            if(params.CANARY_RUN_SCENARIO == "Continuous") {
                                    runClient(false, params)
                            }
                        }
                    }
                }
            }
        }

        stage('Unset credentials') {
            steps {
                script {
                    env.AWS_ACCESS_KEY_ID = ''
                    env.AWS_SECRET_ACCESS_KEY = ''
                    env.AWS_SESSION_TOKEN = ''
                }
            }
        }

        // In case of failures, we should add some delays so that we don't get into a tight loop of retrying
        stage('Throttling Retry') {
            when {
                equals expected: true, actual: HAS_ERROR
            }

            steps {
                sleep Math.max(0, params.MIN_RETRY_DELAY_IN_SECONDS.toInteger() - currentBuild.duration.intdiv(1000))
            }
        }
        
        stage('Reschedule') {
            steps {
                // TODO: Maybe there's a better way to write this instead of duplicating it
                build(
                    job: env.JOB_NAME,
                            parameters: [
                                string(name: 'AWS_KVS_LOG_LEVEL', value: params.AWS_KVS_LOG_LEVEL),
                                booleanParam(name: 'USE_IOT', value: params.USE_IOT),
                                string(name: 'PRODUCER_NODE_LABEL', value: params.PRODUCER_NODE_LABEL),
                                string(name: 'CONSUMER_NODE_LABEL', value: params.CONSUMER_NODE_LABEL),
                                string(name: 'GIT_URL', value: params.GIT_URL),
                                string(name: 'GIT_HASH', value: params.GIT_HASH),
                                string(name: 'CANARY_TYPE', value: params.CANARY_TYPE),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: params.FRAGMENT_SIZE_IN_BYTES),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: params.CANARY_DURATION_IN_SECONDS),
                                string(name: 'MIN_RETRY_DELAY_IN_SECONDS', value: params.MIN_RETRY_DELAY_IN_SECONDS),
                                string(name: 'AWS_DEFAULT_REGION', value: params.AWS_DEFAULT_REGION),
                                string(name: 'RUNNER_LABEL', value: params.RUNNER_LABEL),
                                string(name: 'CANARY_RUN_SCENARIO', value: params.CANARY_RUN_SCENARIO),
                                string(name: 'TRACK_TYPE', value: params.TRACK_TYPE),
                                string(name: 'KVS_SDK_TRACK', value: params.KVS_SDK_TRACK),
                                string(name: 'KVS_PIC_REF', value: params.KVS_PIC_REF),
                                string(name: 'KVS_PRODUCER_C_REF', value: params.KVS_PRODUCER_C_REF),
                                string(name: 'EXTRA_CMAKE_ARGS', value: params.EXTRA_CMAKE_ARGS),
                                booleanParam(name: 'FIRST_ITERATION', value: false)
                            ],
                    wait: false
                )
            }
        }
    }
}
