import jenkins.model.*

RUNNER_JOB_NAME_PREFIX = "webrtc-canary-runner"

// SDK tracks. Every entry of SCENARIOS runs once on each track, so a new scenario is one SCENARIOS entry. A track
// skips the entries whose crypto library its webrtc-c ref cannot build (see CRYPTO_LIBRARIES).
//   release  builds webrtc-c RELEASE_WEBRTC_C_REF. Labels are unchanged, so the existing dashboards keep working.
//   develop  builds webrtc-c from the WEBRTC_DEVELOP_REF build parameter (default develop). Labels get
//            DEVELOP_LABEL_SUFFIX, so the track has its own channels, IoT things and metric dimensions.
SDK_TRACKS = ["release", "develop"]
RELEASE_WEBRTC_C_REF = "main"
DEFAULT_WEBRTC_DEVELOP_REF = "develop"
DEVELOP_LABEL_SUFFIX = "Develop"
// Crypto libraries a scenario can build webrtc-c with. The runner passes the choice to the canary's cmake as
// CANARY_USE_<LIBRARY>. The orchestrator does not start a scenario on a track whose webrtc-c ref has no
// USE_<LIBRARY> option, for example AWS_LC on a release from before AWS-LC support. It starts the scenario on that
// track again once the ref has the option.
CRYPTO_LIBRARIES = ["OPENSSL", "MBEDTLS", "AWS_LC"]
WEBRTC_C_GIT_URL = 'https://github.com/awslabs/amazon-kinesis-video-streams-webrtc-sdk-c.git'
// Crypto libraries the webrtc-c ref of each track has a USE_<LIBRARY> option for. Filled in by the Checkout stage.
TRACK_CRYPTO_LIBRARIES = [:]
// Jenkins node labels for the P2P scenarios. Every scenario runs its master on a P2P_MASTER_NODE_LABEL node and its
// viewer on a P2P_VIEWER_NODE_LABEL node, whatever its crypto library or codec, so media always crosses two hosts.
P2P_MASTER_NODE_LABEL = "webrtc-p2p-master"
P2P_VIEWER_NODE_LABEL = "webrtc-p2p-viewer"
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

// Every canary scenario. runnerLabel names the channel, IoT thing and log streams. scenarioLabel is the CloudWatch
// label dimension. cryptoLibrary is one of CRYPTO_LIBRARIES. params are the scenario's other runner parameters.
// The orchestrator starts each entry on every SDK track. There is no per-scenario track list.
SCENARIOS = [
    [runnerLabel: "WebrtcPeriodicOpenSSL", scenarioLabel: "OpenSSLPeriodic", cryptoLibrary: "OPENSSL", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'FORCE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: true),
        string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    // The OpenSSL periodic scenario with webrtc-c built on AWS-LC, so the two compare directly.
    [runnerLabel: "WebrtcPeriodicAwsLc", scenarioLabel: "AwsLcPeriodic", cryptoLibrary: "AWS_LC", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'FORCE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: true),
        string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "WebrtcLongRunningOpenSSL", scenarioLabel: "WebrtcLongRunning", cryptoLibrary: "OPENSSL", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: true),
        string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "WebrtcPeriodicStaticMbedTLS", scenarioLabel: "MbedTLSPeriodic", cryptoLibrary: "MBEDTLS", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'FORCE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: false),
        string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "WebrtcLongRunningStaticMbedTLS", scenarioLabel: "WebrtcLongRunning", cryptoLibrary: "MBEDTLS", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'FORCE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: false),
        string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "WebrtcPeriodicOpenSSL-H265", scenarioLabel: "OpenSSLPeriodic-H265", cryptoLibrary: "OPENSSL", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'FORCE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: true),
        string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
        string(name: 'VIDEO_CODEC', value: "h265"),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "WebrtcLongRunningOpenSSL-H265", scenarioLabel: "WebrtcLongRunning-H265", cryptoLibrary: "OPENSSL", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: true),
        string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
        string(name: 'VIDEO_CODEC', value: "h265"),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "WebrtcPeriodicStaticMbedTLS-H265", scenarioLabel: "MbedTLSPeriodic-H265", cryptoLibrary: "MBEDTLS", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: false),
        string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
        string(name: 'VIDEO_CODEC', value: "h265"),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "WebrtcLongRunningStaticMbedTLS-H265", scenarioLabel: "WebrtcLongRunning-H265", cryptoLibrary: "MBEDTLS", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: false),
        string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
        string(name: 'VIDEO_CODEC', value: "h265"),
        string(name: 'MASTER_NODE_LABEL', value: P2P_MASTER_NODE_LABEL),
        string(name: 'VIEWER_NODE_LABEL', value: P2P_VIEWER_NODE_LABEL),
    ]],
    [runnerLabel: "SignalingStaticPeriodic", scenarioLabel: "SignalingPeriodic", cryptoLibrary: "OPENSSL", params: [
        booleanParam(name: 'IS_SIGNALING', value: true),
        booleanParam(name: 'USE_IOT', value: false),
        string(name: 'DURATION_IN_SECONDS', value: PERIODIC_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: "signaling"),
        // TODO: should not need viewer node label for signaling. If not set, Jenkins pipeline will crash
        //       because it's used to defined an agent
        string(name: 'VIEWER_NODE_LABEL', value: "signaling"),
    ]],
    [runnerLabel: "SignalingLongRunning", scenarioLabel: "SignalingLongRunning", cryptoLibrary: "OPENSSL", params: [
        booleanParam(name: 'IS_SIGNALING', value: true),
        booleanParam(name: 'USE_IOT', value: true),
        string(name: 'DURATION_IN_SECONDS', value: LONG_RUNNING_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: "signaling"),
        // TODO: should not need viewer node label for signaling. If not set, Jenkins pipeline will crash
        //       because it's used to defined an agent
        string(name: 'VIEWER_NODE_LABEL', value: "signaling"),
    ]],
    [runnerLabel: "WebrtcPeriodicProfiling", scenarioLabel: "WebrtcProfiling", cryptoLibrary: "OPENSSL", params: [
        booleanParam(name: 'USE_TURN', value: true),
        booleanParam(name: 'TRICKLE_ICE', value: true),
        booleanParam(name: 'USE_IOT', value: false),
        booleanParam(name: 'IS_PROFILING', value: true),
        string(name: 'DURATION_IN_SECONDS', value: PERIODIC_PROFILING_DURATION_IN_SECONDS.toString()),
        string(name: 'MASTER_NODE_LABEL', value: "profiling"),
        string(name: 'VIEWER_NODE_LABEL', value: "profiling"),
    ]],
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

// True when the arguments set a crypto library option, for example -DUSE_AWS_LC=ON. Each scenario picks its crypto
// library, so a track-wide value would build scenarios with a library their label does not name.
@NonCPS
def setsCryptoLibrary(args) {
    def trimmed = args?.trim()
    if (!trimmed) {
        return false
    }
    return !trimmed.split(/\s+/).every { !(it ==~ /-D(CANARY_)?USE_(OPENSSL|MBEDTLS|AWS_LC)[A-Z0-9_]*(:[A-Z]+)?=.*/) }
}

def webrtcRefForTrack(track) {
    return track == "develop" ? webrtcDevelopRef() : RELEASE_WEBRTC_C_REF
}

// The CRYPTO_LIBRARIES entries webrtc-c has a USE_<LIBRARY> option for at ref. The canary's configure stops on a
// ref without the option, and a runner build that fails there starts again at once, so it would loop. The ref is
// checked against git ref characters in the Checkout stage before it reaches the shell.
def webrtcCryptoLibraries(ref) {
    def cmake = sh(returnStdout: true, script: """
        dir="\$(mktemp -d)"
        trap 'rm -rf "\$dir"' EXIT
        git -C "\$dir" init -q
        git -C "\$dir" fetch -q --depth 1 '${WEBRTC_C_GIT_URL}' '${ref}' || {
            echo "Cannot fetch webrtc-c ref ${ref}. Use a branch, a tag or a full commit SHA." >&2
            exit 1
        }
        git -C "\$dir" show FETCH_HEAD:CMakeLists.txt
    """)
    return librariesWithOption(cmake)
}

// Same match as the canary's CMakeLists.txt: a line that starts with option(USE_<LIBRARY> followed by a space or a
// tab, so USE_AWS_LC_FIPS does not count as USE_AWS_LC.
@NonCPS
def librariesWithOption(cmake) {
    def lines = cmake.split('\n')
    return CRYPTO_LIBRARIES.findAll { library ->
        !lines.every { line -> !(line ==~ /[ \t]*option[ \t]*\([ \t]*USE_${library}[ \t].*/) }
    }
}

// Starts one SCENARIOS entry on one track. The develop track appends DEVELOP_LABEL_SUFFIX to RUNNER_LABEL and
// SCENARIO_LABEL. The runner derives the channel, IoT thing and log stream names from RUNNER_LABEL, and the
// CloudWatch label dimension from SCENARIO_LABEL, so the two tracks never share resources or metrics.
def spawnScenario(job, track, scenario) {
    def suffix = track == "develop" ? DEVELOP_LABEL_SUFFIX : ""
    build(
        job: job,
        parameters: COMMON_PARAMS + scenario.params + [
            string(name: 'RUNNER_LABEL', value: scenario.runnerLabel + suffix),
            string(name: 'SCENARIO_LABEL', value: scenario.scenarioLabel + suffix),
            string(name: 'CRYPTO_LIBRARY', value: scenario.cryptoLibrary),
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
               description: 'Extra cmake arguments for every release scenario, -D<NAME>=<value> entries separated by spaces. Not for the crypto library: each scenario picks it.')
        string(name: 'DEVELOP_EXTRA_CMAKE_ARGS', defaultValue: '',
               description: 'Extra cmake arguments for every develop scenario, -D<NAME>=<value> entries separated by spaces. Not for the crypto library: each scenario picks it.')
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
                        if (setsCryptoLibrary(extraCmakeArgsForTrack(track))) {
                            error "${track.toUpperCase()}_EXTRA_CMAKE_ARGS '${extraCmakeArgsForTrack(track)}' sets a crypto library option. Each scenario picks its crypto library in SCENARIOS, so leave it out of the track arguments."
                        }
                        echo "${track}: webrtc-c ref ${webrtcRefForTrack(track)}, extra cmake args: ${extraCmakeArgsForTrack(track) ?: 'none'}"
                    }
                    for (def scenario in SCENARIOS) {
                        if (!CRYPTO_LIBRARIES.contains(scenario.cryptoLibrary)) {
                            error "Scenario ${scenario.runnerLabel} has cryptoLibrary '${scenario.cryptoLibrary}'. Use one of ${CRYPTO_LIBRARIES.join(', ')}."
                        }
                    }
                }
                checkout([$class: 'GitSCM', branches: [[name: GIT_HASH ]],
                          userRemoteConfigs: [[url: GIT_URL]]])
                script {
                    // The runners build the canary from this checkout. Stop before touching a runner if it cannot
                    // build a crypto library a scenario asks for, for example a commit from before CANARY_USE_AWS_LC.
                    def canaryCmake = readFile('canary/webrtc-c/CMakeLists.txt')
                    for (def scenario in SCENARIOS) {
                        if (!canaryCmake.contains("option(CANARY_USE_${scenario.cryptoLibrary}")) {
                            error "The canary on ${GIT_HASH} has no CANARY_USE_${scenario.cryptoLibrary} option, which ${scenario.runnerLabel} needs. Merge the canary change on ${GIT_HASH} first."
                        }
                    }
                }
                script {
                    // The runners build webrtc-c from each track's ref. Find the crypto libraries each ref can build,
                    // so the spawn loop skips the scenarios it cannot.
                    for (def track in SDK_TRACKS) {
                        def ref = webrtcRefForTrack(track)
                        TRACK_CRYPTO_LIBRARIES[track] = webrtcCryptoLibraries(ref)
                        if (TRACK_CRYPTO_LIBRARIES[track].isEmpty()) {
                            error "webrtc-c ${ref} has none of the USE_${CRYPTO_LIBRARIES.join(', USE_')} options in its CMakeLists.txt. Check the ref."
                        }
                        echo "${track}: webrtc-c ${ref} can build ${TRACK_CRYPTO_LIBRARIES[track].join(', ')}"
                    }
                }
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
                            // Every SCENARIOS entry runs once per SDK track. See spawnScenario() for how the
                            // develop track keeps its channels, IoT things and metrics apart.
                            for (def track in SDK_TRACKS) {
                                for (def scenario in SCENARIOS) {
                                    if (TRACK_CRYPTO_LIBRARIES[track].contains(scenario.cryptoLibrary)) {
                                        spawnScenario(NEXT_AVAILABLE_RUNNER, track, scenario)
                                    } else {
                                        echo "Not starting ${scenario.runnerLabel} on ${track}: webrtc-c ${webrtcRefForTrack(track)} has no USE_${scenario.cryptoLibrary} option."
                                    }
                                }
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
