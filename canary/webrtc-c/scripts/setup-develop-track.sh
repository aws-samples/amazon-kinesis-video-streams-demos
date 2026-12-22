#!/bin/bash
# setup-develop-track.sh
#
# One-time AWS setup for the WebRTC canary's SDK tracks. Every P2P scenario runs on both tracks, and the develop
# track appends "Develop" to every RUNNER_LABEL, so the script creates:
#
#   1. IoT thing, thing type, role, role alias and policies for each P2P IoT scenario on both tracks (via
#      generate-iot-credential.sh). The runner creates a fresh certificate every run with cert_setup.sh. The thing
#      must already exist. Run the script again after adding an IoT scenario to jobs/orchestrator.groovy.
#   2. A signaling channel, a stream and the channel-to-stream media storage link for each storage scenario of the
#      develop storage job. The storage master and the consumer do not create the stream or the link themselves.
#
# Names follow the runners: <jenkins job>-<RUNNER_LABEL>, for example
# webrtc-storage-canary-runner-develop-StoragePeriodicDevelop. Stream retention matches the release streams.
#
# Usage:
#   AWS_PROFILE=<profile> ./setup-develop-track.sh                                   print what would be created
#   AWS_PROFILE=<profile> EXPECTED_ACCOUNT=<account id> ./setup-develop-track.sh --apply   create the missing resources
#
# Uses the AWS CLI's normal credentials: AWS_PROFILE if set, else the default credential chain. The dry run prints
# the account it would use. --apply needs EXPECTED_ACCOUNT set to the canary account ID and stops if the
# credentials belong to any other account. Existing resources are left as they are.

set -euo pipefail

APPLY=false
if [ "${1:-}" = "--apply" ]; then
    APPLY=true
fi

SUFFIX="Develop"
EXPECTED_ACCOUNT="${EXPECTED_ACCOUNT:-}"
# P2P scenarios run on the orchestrator's rolling runner jobs. Storage scenarios run on one cron-triggered job, a
# copy of webrtc-storage-canary-runner with SDK_TRACK=develop.
ROLLING_JOBS=("webrtc-canary-runner-0" "webrtc-canary-runner-1")
STORAGE_JOB="webrtc-storage-canary-runner-develop"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

# RUNNER_LABELs, without the Develop suffix, of the P2P scenarios that run with USE_IOT=true (see SCENARIOS in
# jobs/orchestrator.groovy).
IOT_LABELS=(
    "WebrtcPeriodicOpenSSL"
    "WebrtcPeriodicAwsLc"
    "WebrtcLongRunningOpenSSL"
    "WebrtcPeriodicOpenSSL-H265"
    "WebrtcLongRunningOpenSSL-H265"
    "SignalingLongRunning"
)

# RUNNER_LABEL:retention hours of the release storage scenarios (job webrtc-storage-canary-runner).
STORAGE_LABELS=(
    "StoragePeriodic:48"
    "StoragePeriodic-500kbps:48"
    "StorageLowFps:48"
    "StorageSubReconnect:48"
    "StorageSingleReconnect:48"
    "StorageWithViewer:48"
    "StorageTwoViewers:48"
    "StorageThreeViewers:48"
    "VOMasterMixedViewer:48"
)

run() {
    if [ "$APPLY" = true ]; then
        "$@"
    else
        echo "  [dry run] $*"
    fi
}

setup_iot() {
    local prefix="$1"
    # IAM role names are limited to 64 characters. generate-iot-credential.sh names the role <prefix>_role.
    if [ "${#prefix}" -gt 59 ]; then
        echo "ERROR: ${prefix}_role is longer than 64 characters"
        exit 1
    fi
    if aws iot describe-thing --thing-name "${prefix}_thing" > /dev/null 2>&1; then
        echo "IoT thing ${prefix}_thing exists, skipping"
        return
    fi
    echo "IoT setup for ${prefix}"
    local work_dir
    work_dir="$(mktemp -d)"
    (cd "$work_dir" && run "${SCRIPT_DIR}/generate-iot-credential.sh" "$prefix")
    rm -rf "$work_dir"
}

setup_storage() {
    local name="$1"
    local retention_hours="$2"
    echo "Storage setup for ${name} (retention ${retention_hours}h)"

    if ! aws kinesisvideo describe-signaling-channel --channel-name "$name" > /dev/null 2>&1; then
        run aws kinesisvideo create-signaling-channel --channel-name "$name"
    fi
    if ! aws kinesisvideo describe-stream --stream-name "$name" > /dev/null 2>&1; then
        run aws kinesisvideo create-stream --stream-name "$name" --data-retention-in-hours "$retention_hours"
    fi
    if [ "$APPLY" = false ]; then
        echo "  [dry run] link channel ${name} to stream ${name}"
        return
    fi

    local channel_arn stream_arn status
    channel_arn=$(aws kinesisvideo describe-signaling-channel --channel-name "$name" --query 'ChannelInfo.ChannelARN' --output text)
    stream_arn=$(aws kinesisvideo describe-stream --stream-name "$name" --query 'StreamInfo.StreamARN' --output text)
    status=$(aws kinesisvideo describe-media-storage-configuration --channel-arn "$channel_arn" \
        --query 'MediaStorageConfiguration.Status' --output text)
    if [ "$status" = "ENABLED" ]; then
        echo "  media storage already enabled"
        return
    fi
    aws kinesisvideo update-media-storage-configuration --channel-arn "$channel_arn" \
        --media-storage-configuration "StreamARN=${stream_arn},Status=ENABLED"
}

# The canary runs in us-west-2. AWS_REGION, if set, wins over AWS_DEFAULT_REGION in the AWS CLI.
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-us-west-2}"
ACCOUNT=$(aws sts get-caller-identity --query Account --output text)
echo "Profile: ${AWS_PROFILE:-<default chain>}, account: ${ACCOUNT}, region: ${AWS_REGION:-$AWS_DEFAULT_REGION}"
if [ "$APPLY" = true ] && [ -z "$EXPECTED_ACCOUNT" ]; then
    echo "ERROR: --apply needs EXPECTED_ACCOUNT=<canary account id>, so resources are never created in the wrong account."
    exit 1
fi
if [ -n "$EXPECTED_ACCOUNT" ] && [ "$ACCOUNT" != "$EXPECTED_ACCOUNT" ]; then
    echo "ERROR: these credentials are for account ${ACCOUNT}, expected ${EXPECTED_ACCOUNT}. Check AWS_PROFILE."
    exit 1
fi
[ "$APPLY" = true ] || echo "Dry run. Pass --apply to create resources."

for job in "${ROLLING_JOBS[@]}"; do
    for label in "${IOT_LABELS[@]}"; do
        for track_suffix in "" "${SUFFIX}"; do
            setup_iot "${job}-${label}${track_suffix}"
        done
    done
done
for entry in "${STORAGE_LABELS[@]}"; do
    setup_storage "${STORAGE_JOB}-${entry%%:*}${SUFFIX}" "${entry##*:}"
done

echo "Done"
