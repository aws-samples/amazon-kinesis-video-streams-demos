import jenkins.model.*

RUNNER_JOB_NAME_PREFIX = "webrtc-canary-runner"

// SDK tracks. Every scenario runs once per track.
//   release  builds webrtc-c RELEASE_WEBRTC_C_REF. Labels are unchanged, so the existing dashboards keep working.
//   develop  builds webrtc-c from the WEBRTC_DEVELOP_REF build parameter (default develop). Labels get
//            DEVELOP_LABEL_SUFFIX, so the track has its own channels, IoT things and metric dimensions.
SDK_TRACKS = ["release", "develop"]
RELEASE_WEBRTC_C_REF = "main"
DEFAULT_WEBRTC_DEVELOP_REF = "develop"
DEVELOP_LABEL_SUFFIX = "Develop"
PERIODIC_DURATION_IN_SECONDS = 90
PERIODIC_PROFILING_DURATION_IN_SECONDS = 90
LONG_RUNNING_DURATION_IN_SECONDS = 0

MIN_RETRY_DELAY_IN_SECONDS = 60
COLD_STARTUP_DELAY_IN_SECONDS = 60 * 60
GIT_URL = 'https://github.com/aws-samples/amazon-kinesis-video-streams-demos.git'
GIT_HASH = 'stability-fix'
COMMON_PARAMS = [
    string(name: 'AWS_KVS_LOG_LEVEL', value: "2"),
    string(name: 'DEBUG_LOG_SDP', value: "TRUE"),
    string(name: 'MIN_RETRY_DELAY_IN_SECONDS', value: MIN_RETRY_DELAY_IN_SECONDS.toString()),
    string(name: 'GIT_URL', value: GIT_URL),
    string(name: 'LOG_GROUP_NAME', value: "WebrtcSDK"),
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

def webrtcDevelopRef() {
    return params.WEBRTC_DEVELOP_REF?.trim() ?: DEFAULT_WEBRTC_DEVELOP_REF
}

def extraCmakeArgsForTrack(track) {
    def args = track == "develop" ? params.DEVELOP_EXTRA_CMAKE_ARGS : params.RELEASE_EXTRA_CMAKE_ARGS
    return args?.trim() ?: ""
}

// Same rule as the runner: only -D<NAME>=<value> entries made of safe characters, because the runner puts the
// string on the shell command line.
@NonCPS
def isValidCmakeArgs(args) {
    def trimmed = args?.trim()
    if (!trimmed) {
        return true
    }
    return trimmed.split(/\s+/).every { it ==~ /-D[A-Za-z_][A-Za-z0-9_]*(:[A-Z]+)?=[A-Za-z0-9._\/+,:=@-]*/ }
}

def webrtcRefForTrack(track) {
    return track == "develop" ? webrtcDevelopRef() : RELEASE_WEBRTC_C_REF
}

// Starts one scenario on one track. The develop track appends DEVELOP_LABEL_SUFFIX to RUNNER_LABEL and
// SCENARIO_LABEL. The runner derives the channel, IoT thing and log stream names from RUNNER_LABEL, and the
// CloudWatch label dimension from SCENARIO_LABEL, so the two tracks never share resources or metrics.
def spawnScenario(job, track, runnerLabel, scenarioLabel, scenarioParams) {
    def suffix = track == "develop" ? DEVELOP_LABEL_SUFFIX : ""
    build(
        job: job,
        parameters: COMMON_PARAMS + scenarioParams + [
            string(name: 'RUNNER_LABEL', value: runnerLabel + suffix),
            string(name: 'SCENARIO_LABEL', value: scenarioLabel + suffix),
            string(name: 'SDK_TRACK', value: track),
            string(name: 'WEBRTC_C_REF', value: webrtcRefForTrack(track)),
            string(name: 'EXTRA_CMAKE_ARGS', value: extraCmakeArgsForTrack(track)),
        ],
        wait: false
    )
}

NEXT_AVAILABLE_RUNNER = null
ACTIVE_RUNNERS = [] 

pipeline {
    agent {
        label 'profiling'
    }

    options {
        disableConcurrentBuilds()
    }

    parameters {
        string(name: 'WEBRTC_DEVELOP_REF', defaultValue: DEFAULT_WEBRTC_DEVELOP_REF,
               description: 'webrtc-c branch, tag or SHA for the develop track, for example a feature branch. The release track always builds ' + RELEASE_WEBRTC_C_REF + '.')
        string(name: 'RELEASE_EXTRA_CMAKE_ARGS', defaultValue: '',
               description: 'Extra cmake arguments for every release scenario, -D<NAME>=<value> entries separated by spaces, for example -DUSE_AWS_LC=ON.')
        string(name: 'DEVELOP_EXTRA_CMAKE_ARGS', defaultValue: '',
               description: 'Extra cmake arguments for every develop scenario, -D<NAME>=<value> entries separated by spaces, for example -DUSE_AWS_LC=ON.')
    }

    stages {
        stage('Checkout') {
            steps {
                script {
                    // The ref reaches cmake and git on the runner command line, so only allow git ref characters.
                    if (!(webrtcDevelopRef() ==~ /[A-Za-z0-9._\/-]+/)) {
                        error "Invalid WEBRTC_DEVELOP_REF '${webrtcDevelopRef()}'"
                    }
                    for (def track in SDK_TRACKS) {
                        if (!isValidCmakeArgs(extraCmakeArgsForTrack(track))) {
                            error "Invalid ${track.toUpperCase()}_EXTRA_CMAKE_ARGS '${extraCmakeArgsForTrack(track)}'. Use -D<NAME>=<value> entries separated by spaces."
                        }
                        echo "${track}: webrtc-c ref ${webrtcRefForTrack(track)}, extra cmake args: ${extraCmakeArgsForTrack(track) ?: 'none'}"
                    }
                }
                checkout([$class: 'GitSCM', branches: [[name: GIT_HASH ]],
                          userRemoteConfigs: [[url: GIT_URL]]])
            }
        }

        stage('Update runners') {
            /* TODO: Add a conditional step to check if there's any update in webrtc canary
            when {
              changeset 'webrtc-c/canary/**'
            }
            */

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

                            // Lock in current commit hash to avoid inconsistent version across runners
                            def gitHash = sh(returnStdout: true, script: 'git rev-parse HEAD').trim()
                            COMMON_PARAMS << string(name: 'GIT_HASH', value: gitHash)
                        }

                        script {
                            // Every scenario runs once per SDK track. See spawnScenario() for how the
                            // develop track keeps its channels, IoT things and metrics apart.
                            for (def track in SDK_TRACKS) {
                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcPeriodicOpenSSL", "OpenSSLPeriodic", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'FORCE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: true),
                                    booleanParam(name: 'USE_MBEDTLS', value: false),
                                    string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
                                    string(name: 'MASTER_NODE_LABEL', value: "openssl-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "openssl-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcLongRunningOpenSSL", "WebrtcLongRunning", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: true),
                                    booleanParam(name: 'USE_MBEDTLS', value: false),
                                    string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
                                    string(name: 'MASTER_NODE_LABEL', value: "openssl-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "openssl-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcPeriodicStaticMbedTLS", "MbedTLSPeriodic", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'FORCE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: false),
                                    booleanParam(name: 'USE_MBEDTLS', value: true),
                                    string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
                                    string(name: 'MASTER_NODE_LABEL', value: "mbedtls-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "mbedtls-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcLongRunningStaticMbedTLS", "WebrtcLongRunning", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'FORCE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: false),
                                    booleanParam(name: 'USE_MBEDTLS', value: true),
                                    string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
                                    string(name: 'MASTER_NODE_LABEL', value: "mbedtls-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "mbedtls-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcPeriodicOpenSSL-H265", "OpenSSLPeriodic-H265", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'FORCE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: true),
                                    booleanParam(name: 'USE_MBEDTLS', value: false),
                                    string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
                                    string(name: 'VIDEO_CODEC', value: "h265"),
                                    string(name: 'MASTER_NODE_LABEL', value: "openssl-h265-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "openssl-h265-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcLongRunningOpenSSL-H265", "WebrtcLongRunning-H265", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: true),
                                    booleanParam(name: 'USE_MBEDTLS', value: false),
                                    string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
                                    string(name: 'VIDEO_CODEC', value: "h265"),
                                    string(name: 'MASTER_NODE_LABEL', value: "openssl-h265-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "openssl-h265-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcPeriodicStaticMbedTLS-H265", "MbedTLSPeriodic-H265", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: false),
                                    booleanParam(name: 'USE_MBEDTLS', value: true),
                                    string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
                                    string(name: 'VIDEO_CODEC', value: "h265"),
                                    string(name: 'MASTER_NODE_LABEL', value: "mbedtls-h265-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "mbedtls-h265-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcLongRunningStaticMbedTLS-H265", "WebrtcLongRunning-H265", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: false),
                                    booleanParam(name: 'USE_MBEDTLS', value: true),
                                    string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
                                    string(name: 'VIDEO_CODEC', value: "h265"),
                                    string(name: 'MASTER_NODE_LABEL', value: "mbedtls-h265-master"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "mbedtls-h265-viewer"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "SignalingStaticPeriodic", "SignalingPeriodic", [
                                    booleanParam(name: 'IS_SIGNALING', value: true),
                                    booleanParam(name: 'USE_IOT', value: false),
                                    booleanParam(name: 'USE_MBEDTLS', value: false),
                                    string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
                                    string(name: 'MASTER_NODE_LABEL', value: "signaling"),
                                    // TODO: should not need viewer node label for signaling. If not set, Jenkins pipeline will crash
                                    //       because it's used to defined an agent
                                    string(name: 'VIEWER_NODE_LABEL', value: "signaling"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "SignalingLongRunning", "SignalingLongRunning", [
                                    booleanParam(name: 'IS_SIGNALING', value: true),
                                    booleanParam(name: 'USE_IOT', value: true),
                                    booleanParam(name: 'USE_MBEDTLS', value: false),
                                    string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
                                    string(name: 'MASTER_NODE_LABEL', value: "signaling"),
                                    // TODO: should not need viewer node label for signaling. If not set, Jenkins pipeline will crash
                                    //       because it's used to defined an agent
                                    string(name: 'VIEWER_NODE_LABEL', value: "signaling"),
                                ])

                                spawnScenario(NEXT_AVAILABLE_RUNNER, track, "WebrtcPeriodicProfiling", "WebrtcProfiling", [
                                    booleanParam(name: 'USE_TURN', value: true),
                                    booleanParam(name: 'TRICKLE_ICE', value: true),
                                    booleanParam(name: 'USE_IOT', value: false),
                                    booleanParam(name: 'USE_MBEDTLS', value: false),
                                    booleanParam(name: 'IS_PROFILING', value: true),
                                    string(name: 'DURATION_IN_SECONDS', value: PERIODIC_PROFILING_DURATION_IN_SECONDS.toString()),
                                    string(name: 'MASTER_NODE_LABEL', value: "profiling"),
                                    string(name: 'VIEWER_NODE_LABEL', value: "profiling"),
                                ])
                            }
                        }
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
