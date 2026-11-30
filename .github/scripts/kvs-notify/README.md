# Shared `kvs-notify` publisher

`publish-event.sh` is the shared implementation used by the small `kvs-notify` caller workflow in each KVS public repository. The caller owns its event trigger, permissions, GitHub environment and secrets; this script only turns the trusted GitHub event file into a bounded JSON message and publishes it to the configured SNS topic.

## Required caller environment

- `GITHUB_EVENT_NAME`: supplied by GitHub Actions.
- `GITHUB_EVENT_PATH`: supplied by GitHub Actions and must name a regular file.
- `TOPIC_ARN`: passed from the caller repository's `KVS_NOTIFY_TOPIC_ARN` environment secret.
- AWS credentials: configured by the caller with GitHub OIDC before this script runs.

## Security contract

- Callers must use this script from an immutable full commit SHA.
- The caller workflow must remain on the caller repository's default branch and use its `kvs-notify` environment.
- The caller must never check out or execute pull request code under `pull_request_target`.
- Untrusted event fields enter `jq` only through `GITHUB_EVENT_PATH`; they are never interpolated into shell source.
- Bot-authored and draft pull requests are filtered out.
- Pull request bodies and titles are bounded before publication.

## Updating

1. Change and review this script in this repository.
2. Merge the change and record the full commit SHA from the default branch.
3. Update each caller workflow's demos `ref` to that immutable SHA.
4. Verify every caller before merging its update.
