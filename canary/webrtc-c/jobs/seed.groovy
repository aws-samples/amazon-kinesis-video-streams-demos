import java.lang.reflect.*;
import jenkins.model.*;
import org.jenkinsci.plugins.scriptsecurity.scripts.*;
import org.jenkinsci.plugins.scriptsecurity.sandbox.whitelists.*;

NAMESPACE="webrtc-canary"
WORKSPACE="canary/webrtc-c"
JOBS_DIR="$WORKSPACE/jobs"
NUM_LOGS=20

void approveSignatures(ArrayList<String> signatures) {
    scriptApproval = ScriptApproval.get()
    alreadyApproved = new HashSet<>(Arrays.asList(scriptApproval.getApprovedSignatures()))
    signatures.each {
      if (!alreadyApproved.contains(it)) {
        scriptApproval.approveSignature(it)
      }
    }
}

approveSignatures([
    "method hudson.model.ItemGroup getAllItems java.lang.Class",
    "method hudson.model.Job getBuilds",
    "method hudson.model.Job getLastBuild",
    "method hudson.model.Job isBuilding",
    "method hudson.model.Run getTimeInMillis",
    "method hudson.model.Run isBuilding",
    "method jenkins.model.Jenkins getItemByFullName java.lang.String",
    "method jenkins.model.ParameterizedJobMixIn\$ParameterizedJob isDisabled",
    "method jenkins.model.ParameterizedJobMixIn\$ParameterizedJob setDisabled boolean",
    "method org.jenkinsci.plugins.workflow.job.WorkflowRun doKill",
    "staticMethod jenkins.model.Jenkins getInstance",
    "staticField java.lang.Long MAX_VALUE"
])

/**
 * Build parameters, declared here as well as in the parameters {} blocks of orchestrator.groovy and runner.groovy.
 * Jenkins drops build parameters a job does not declare, and a seed run rewrites the job configs. Without these,
 * the first orchestrator run after a seed would start the runners without SDK_TRACK, WEBRTC_C_REF and
 * EXTRA_CMAKE_ARGS. Keep each list the same as its pipeline file.
 */
def orchestratorParameters = {
    stringParam('WEBRTC_DEVELOP_REF', 'develop', 'webrtc-c branch, tag or SHA for the develop track, for example a feature branch. The release track always builds main.')
    stringParam('RELEASE_EXTRA_CMAKE_ARGS', '', 'Extra cmake arguments for every release scenario, -D<NAME>=<value> entries separated by spaces. Not for the crypto library: each scenario picks it.')
    stringParam('DEVELOP_EXTRA_CMAKE_ARGS', '', 'Extra cmake arguments for every develop scenario, -D<NAME>=<value> entries separated by spaces. Not for the crypto library: each scenario picks it.')
}

def runnerParameters = {
    choiceParam('AWS_KVS_LOG_LEVEL', ['1', '2', '3', '4', '5'])
    booleanParam('IS_SIGNALING', false)
    booleanParam('USE_TURN', false)
    booleanParam('FORCE_TURN', false)
    booleanParam('IS_PROFILING', false)
    booleanParam('TRICKLE_ICE', false)
    booleanParam('USE_IOT', false)
    booleanParam('USE_MBEDTLS', false, 'Read only when CRYPTO_LIBRARY is empty, for runs rescheduled by runner builds from before CRYPTO_LIBRARY.')
    booleanParam('DEBUG_LOG_SDP', true)
    stringParam('LOG_GROUP_NAME', '')
    stringParam('MASTER_NODE_LABEL', '')
    stringParam('VIEWER_NODE_LABEL', '')
    stringParam('RUNNER_LABEL', '')
    stringParam('SCENARIO_LABEL', '')
    stringParam('DURATION_IN_SECONDS', '')
    stringParam('VIDEO_CODEC', '')
    stringParam('MIN_RETRY_DELAY_IN_SECONDS', '')
    stringParam('GIT_URL', '')
    stringParam('GIT_HASH', '')
    stringParam('AWS_DEFAULT_REGION', '')
    booleanParam('FIRST_ITERATION', true)
    choiceParam('SDK_TRACK', ['release', 'develop'], 'release builds webrtc-c main. develop builds webrtc-c develop.')
    stringParam('WEBRTC_C_REF', '', 'webrtc-c branch, tag or SHA. Empty uses the track default.')
    stringParam('EXTRA_CMAKE_ARGS', '', 'Extra cmake arguments, -D<NAME>=<value> entries separated by spaces. CRYPTO_LIBRARY picks the crypto library.')
    stringParam('CRYPTO_LIBRARY', '', 'Crypto library webrtc-c builds with: OPENSSL, MBEDTLS or AWS_LC. The orchestrator sets it for each scenario.')
}

pipelineJob("${NAMESPACE}-orchestrator") {
    parameters(orchestratorParameters)
    throttleConcurrentBuilds {
        maxTotal(1)
    }
    logRotator {
        numToKeep(NUM_LOGS)
    }
    definition {
        cps {
            script(readFileFromWorkspace("${JOBS_DIR}/orchestrator.groovy"))
            sandbox()
        }
    }
}

/**
 * Create Runners. Runner 0 and runner 1 are identical, the backup is being
 * used for rolling updates
 */
pipelineJob("${NAMESPACE}-runner-0") {
    parameters(runnerParameters)
    logRotator {
        numToKeep(NUM_LOGS)
    }
    definition {
        cps {
          script(readFileFromWorkspace("${JOBS_DIR}/runner.groovy"))
          sandbox()
        }
    }
}

pipelineJob("${NAMESPACE}-runner-1") {
    parameters(runnerParameters)
    logRotator {
        numToKeep(NUM_LOGS)
    }
    definition {
        cps {
          script(readFileFromWorkspace("${JOBS_DIR}/runner.groovy"))
          sandbox()
        }
    }
}

queue("${NAMESPACE}-orchestrator")
