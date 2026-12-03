#!/usr/bin/env bash
# Compatibility entry point for callers that still run publish-event.sh.
set -euo pipefail
exec python3 "$(dirname "$0")/publish_event.py" "$@"
