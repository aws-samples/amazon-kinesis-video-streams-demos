import jenkins.model.*

WORKSPACE_PRODUCER="canary/producer-c"
WORKSPACE_CONSUMER="canary/consumer-java"
GIT_URL='https://github.com/aws-samples/amazon-kinesis-video-streams-demos.git'
GIT_HASH='master'
RUNNER_JOB_NAME_PREFIX = "producer-runner"

// TODO: Set up configurability to run different parameter combinations
// Run long run canary for 12 hours
LONG_RUN_DURATION_IN_SECONDS = 12 * 60 * 60
SHORT_RUN_DURATION_IN_SECONDS = 30
COLD_STARTUP_DELAY_IN_SECONDS = 60 * 60
MIN_RETRY_DELAY_IN_SECONDS = 60
FRAGMENT_SIZE_IN_BYTES = 250000
AWS_DEFAULT_REGION = "us-west-2"

COMMON_PARAMS = [
    string(name: 'AWS_KVS_LOG_LEVEL', value: "1"),
    string(name: 'GIT_URL', value: GIT_URL),
    string(name: 'GIT_HASH', value: GIT_HASH),
    string(name: 'MIN_RETRY_DELAY_IN_SECONDS', value: MIN_RETRY_DELAY_IN_SECONDS.toString()),
]

def getJobLastBuildTimestamp(job) {
    def timestamp = 0
    def lastBuild = job.getLastBuild()      
    if (lastBuild != null) {
        timestamp = lastBuild.getTimeInMillis()
    }

    return timestamp
}

def cancelJob(jobName) {
    def job = Jenkins.instance.getItemByFullName(jobName)

    echo "Tear down ${jobName}"
    job.setDisabled(true)
    job.getBuilds()
       .findAll({ build -> build.isBuilding() })
       .each({ build -> 
            echo "Kill $build"
            build.doKill()
        })
}

def findRunners() {
    def filterClosure = { item -> item.getDisplayName().startsWith(RUNNER_JOB_NAME_PREFIX) }
    return Jenkins.instance
                    .getAllItems(Job.class)
                    .findAll(filterClosure)
}

// Refs (branch, tag or SHA) the develop track builds, one per SDK layer. Set them with Build with Parameters,
// for example to run a feature branch. The runner passes them to cmake as KVS_PIC_REF and KVS_PRODUCER_C_REF
// (see canary/cmake/KvsSdkSource.cmake). The release track ignores them.
DEVELOP_REF_PARAMS = [PIC_DEVELOP_REF: 'KVS_PIC_REF', PRODUCER_C_DEVELOP_REF: 'KVS_PRODUCER_C_REF']

def developRef(paramName) {
    return params[paramName]?.trim() ?: "develop"
}

// Extra cmake arguments for a track. The develop track builds on Producer C's AWS-LC backend by default: an
// empty or unset DEVELOP_EXTRA_CMAKE_ARGS means -DUSE_AWS_LC=ON (see canary/producer-c/CMakeLists.txt). To build
// the develop track on OpenSSL, for example for a Producer C ref without the AWS-LC backend, pass
// -DUSE_AWS_LC=OFF. Other arguments replace the default, so keep -DUSE_AWS_LC=ON next to them. The release track
// has no default.
def extraCmakeArgsForTrack(track) {
    if (track == "develop") {
        return params.DEVELOP_EXTRA_CMAKE_ARGS?.trim() ?: "-DUSE_AWS_LC=ON"
    }
    return params.RELEASE_EXTRA_CMAKE_ARGS?.trim() ?: ""
}

// Same rule as the runner: only -D<NAME>=<value> entries made of safe characters, because the runner puts the
// string on the cmake command line.
@NonCPS
def isValidCmakeArgs(args) {
    def trimmed = args?.trim()
    if (!trimmed) {
        return true
    }
    return trimmed.split(/\s+/).every { it ==~ /-D[A-Za-z_][A-Za-z0-9_]*(:[A-Z]+)?=[A-Za-z0-9._\/+,:=@-]*/ }
}

// Parameters every release job gets: the release extra cmake arguments.
def releaseParams() {
    return [string(name: 'EXTRA_CMAKE_ARGS', value: extraCmakeArgsForTrack("release"))]
}

// Parameters every develop job gets: the per-layer refs and the develop extra cmake arguments.
def developRefParams() {
    def refParams = []
    for (def paramName in DEVELOP_REF_PARAMS.keySet()) {
        refParams << string(name: DEVELOP_REF_PARAMS[paramName], value: developRef(paramName))
    }
    refParams << string(name: 'EXTRA_CMAKE_ARGS', value: extraCmakeArgsForTrack("develop"))
    return refParams
}

NEXT_AVAILABLE_RUNNER = null
ACTIVE_RUNNERS = [] 

pipeline {
    agent {
        label 'producer-uw2'
    }

    options {
        disableConcurrentBuilds()
    }

    parameters {
        string(name: 'RELEASE_EXTRA_CMAKE_ARGS', defaultValue: '', description: 'Extra cmake arguments for every release job, -D<NAME>=<value> entries separated by spaces.')
        string(name: 'DEVELOP_EXTRA_CMAKE_ARGS', defaultValue: '-DUSE_AWS_LC=ON', description: 'Extra cmake arguments for every develop job, -D<NAME>=<value> entries separated by spaces. Empty means -DUSE_AWS_LC=ON, the AWS-LC build; keep it when adding other arguments. Use -DUSE_AWS_LC=OFF to build on OpenSSL.')
        string(name: 'PIC_DEVELOP_REF', defaultValue: 'develop', description: 'amazon-kinesis-video-streams-pic branch, tag or SHA for the develop track')
        string(name: 'PRODUCER_C_DEVELOP_REF', defaultValue: 'develop', description: 'amazon-kinesis-video-streams-producer-c branch, tag or SHA for the develop track')
    }

    stages {
        stage('Checkout') {
            steps {
                script {
                    // The refs reach cmake and git on the runner command line, so only allow git ref characters.
                    for (def paramName in DEVELOP_REF_PARAMS.keySet()) {
                        if (!(developRef(paramName) ==~ /[A-Za-z0-9._\/-]+/)) {
                            error "Invalid ${paramName} '${developRef(paramName)}'"
                        }
                        echo "Develop track ${paramName}=${developRef(paramName)}"
                    }
                    for (def track in ["release", "develop"]) {
                        if (!isValidCmakeArgs(extraCmakeArgsForTrack(track))) {
                            error "Invalid ${track.toUpperCase()}_EXTRA_CMAKE_ARGS '${extraCmakeArgsForTrack(track)}'. Use -D<NAME>=<value> entries separated by spaces."
                        }
                        echo "${track} extra cmake args: ${extraCmakeArgsForTrack(track) ?: 'none'}"
                    }
                }
                checkout([$class: 'GitSCM', branches: [[name: GIT_HASH ]],
                          userRemoteConfigs: [[url: GIT_URL]]])
            }
        }

        stage('Update runners') {
            stages {
                stage("Find the next available runner and current active runners") {
                    steps {
                        script {
                            def runners = findRunners()
                            def nextRunner = null 
                            def oldestTimestamp = Long.MAX_VALUE

                            // find the least active runner
                            runners.each {
                                def timestamp = getJobLastBuildTimestamp(it)
                                if ((it.isDisabled() || !it.isBuilding()) && timestamp < oldestTimestamp) {
                                    nextRunner = it
                                    oldestTimestamp = timestamp
                                }
                            }

                            if (nextRunner == null) {
                                error "There's no available runner"
                            }

                            NEXT_AVAILABLE_RUNNER = nextRunner.getDisplayName()
                            echo "Found next available runner: ${NEXT_AVAILABLE_RUNNER}"

                            ACTIVE_RUNNERS = runners.findAll({ item -> item != nextRunner && (!item.isDisabled() || item.isBuilding()) })
                                                    .collect({ item -> item.getDisplayName() })
                            echo "Found current active runners: ${ACTIVE_RUNNERS}"
                        }
                    }
                }
            
                stage("Spawn new runners") {
                    steps {
                        script {
                            echo "New runner: ${NEXT_AVAILABLE_RUNNER}"
                            Jenkins.instance.getItemByFullName(NEXT_AVAILABLE_RUNNER).setDisabled(false)

                            def gitHash = sh(returnStdout: true, script: 'git rev-parse HEAD')
                            COMMON_PARAMS << string(name: 'GIT_HASH', value: gitHash)
                        }

                        // TODO: Use matrix to provide configurability in parameters
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + releaseParams() + [
                                booleanParam(name: 'USE_IOT', value: false),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "RealtimeStatic"),
                                string(name: 'RUNNER_LABEL', value: "Longrun"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Continuous"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )

                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + releaseParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "Longrun"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Continuous"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + releaseParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: SHORT_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "Periodic"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Continuous"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + releaseParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "IntermittentSingleTrack"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Intermittent"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + releaseParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "IntermittentMultiTrack"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Intermittent"),
                                string(name: 'TRACK_TYPE', value: "MultiTrack"),
                            ],
                            wait: false
                        )

                        // Develop track: every release scenario above, built from the develop branches of PIC
                        // and Producer C, with the same credentials. The *Develop labels are separate
                        // ProducerSDKCanaryType values, so they never mix with the release numbers. Develop IoT
                        // jobs use their own things (see runner iotPrefix).
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + developRefParams() + [
                                booleanParam(name: 'USE_IOT', value: false),
                                string(name: 'KVS_SDK_TRACK', value: "develop"),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "RealtimeStatic"),
                                string(name: 'RUNNER_LABEL', value: "LongrunDevelop"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Continuous"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + developRefParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'KVS_SDK_TRACK', value: "develop"),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "LongrunDevelop"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Continuous"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + developRefParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'KVS_SDK_TRACK', value: "develop"),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: SHORT_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "PeriodicDevelop"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Continuous"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + developRefParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'KVS_SDK_TRACK', value: "develop"),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "IntermittentSingleTrackDevelop"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Intermittent"),
                                string(name: 'TRACK_TYPE', value: "SingleTrack"),
                            ],
                            wait: false
                        )
                        build(
                            job: NEXT_AVAILABLE_RUNNER,
                            parameters: COMMON_PARAMS + developRefParams() + [
                                booleanParam(name: 'USE_IOT', value: true),
                                string(name: 'KVS_SDK_TRACK', value: "develop"),
                                string(name: 'CANARY_DURATION_IN_SECONDS', value: LONG_RUN_DURATION_IN_SECONDS.toString()),
                                string(name: 'PRODUCER_NODE_LABEL', value: "producer-uw2"),
                                string(name: 'CONSUMER_NODE_LABEL', value: "consumer-uw2"),
                                string(name: 'CANARY_TYPE', value: "Realtime"),
                                string(name: 'RUNNER_LABEL', value: "IntermittentMultiTrackDevelop"),
                                string(name: 'FRAGMENT_SIZE_IN_BYTES', value: FRAGMENT_SIZE_IN_BYTES.toString()),
                                string(name: 'AWS_DEFAULT_REGION', value: AWS_DEFAULT_REGION),
                                string(name: 'CANARY_RUN_SCENARIO', value: "Intermittent"),
                                string(name: 'TRACK_TYPE', value: "MultiTrack"),
                            ],
                            wait: false
                        )
                    }
                }

                stage("Tear down old runners") {
                    when {
                        expression { return ACTIVE_RUNNERS.size() > 0 }
                    }

                    steps {
                        script {
                            try {
                                sleep COLD_STARTUP_DELAY_IN_SECONDS
                            } catch(err) {
                                // rollback the newly spawned runner
                                echo "Rolling back ${NEXT_AVAILABLE_RUNNER}"
                                cancelJob(NEXT_AVAILABLE_RUNNER)
                                throw err
                            }

                            for (def runner in ACTIVE_RUNNERS) {
                                cancelJob(runner)
                            }
                        }
                    }
                }
            }
        }
    }
}
