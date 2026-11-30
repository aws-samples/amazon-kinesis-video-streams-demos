# Shared `kvs-notify` publisher

`publish-event.sh` is the shared implementation used by the small `kvs-notify` caller workflow in each KVS public repository. The caller owns its event trigger, permissions, GitHub environment and secrets; this script only turns the trusted GitHub event file into a bounded JSON message and publishes it to the configured SNS topic.

## Required caller environment

- `GITHUB_EVENT_NAME`: supplied by GitHub Actions.
- `GITHUB_EVENT_PATH`: supplied by GitHub Actions and must name a regular file.
- `TOPIC_ARN`: passed from the caller repository's `KVS_NOTIFY_TOPIC_ARN` environment secret.
- AWS credentials: configured by the caller with GitHub OIDC before this script runs.

## Central rollout policy

Callers intentionally check out the demos default branch (`master`). A reviewed publisher change therefore reaches every caller automatically on its next event, without per-repository reference updates. This makes the demos default branch a shared execution trust boundary with a larger blast radius than an immutable commit pin.

The shared checkout must finish before AWS credentials are configured. The publisher receives only temporary credentials for the caller's fixed, least-privilege `sns:Publish` role.

## Security contract

- Protect the demos default branch from force pushes and deletion.
- Require review and CODEOWNERS approval for `.github/scripts/kvs-notify/**` and `.github/workflows/kvs-notify.yml`.
- Pin third-party actions to immutable full commit SHAs even though the shared publisher tracks the demos default branch.
- Keep the shared checkout before AWS credential configuration, scoped to this repository and directory, with persisted Git credentials disabled.
- Keep the caller workflow on the caller repository's default branch and use its `kvs-notify` environment.
- Never check out or execute pull request code under `pull_request_target`.
- Pass untrusted event fields to `jq` only through `GITHUB_EVENT_PATH`; never interpolate them into shell source.
- Filter bot-authored and draft pull requests.
- Bound pull request bodies and titles before publication.

## Updating

1. Change the publisher on a feature branch in this repository.
2. Run the shell syntax, fixture, injection, bot-filter and public-information checks.
3. Obtain the required review and CODEOWNERS approval before merging.
4. After merge, verify the merged default-branch SHA and immediately run the media-viewer canary.
5. If the canary fails, revert the demos change before testing other callers.

Caller workflows do not need updates when the shared publisher changes.
