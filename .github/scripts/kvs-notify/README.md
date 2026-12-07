# Shared `kvs-notify` publisher

`publish_event.py` is the shared implementation used by the small `kvs-notify` caller workflow in each KVS public repository. The caller owns its event trigger, permissions, GitHub environment and secrets; this dependency-free Python program turns the trusted GitHub event file into a bounded JSON message and publishes it to the configured SNS topic without invoking a shell. `publish-event.sh` remains as a compatibility wrapper while existing callers move to the Python entry point.

## Required caller environment

- `GITHUB_EVENT_NAME`: supplied by GitHub Actions.
- `GITHUB_EVENT_PATH`: supplied by GitHub Actions and must name a regular file.
- `TOPIC_ARN`: passed from the caller repository's `KVS_NOTIFY_TOPIC_ARN` environment secret.
- Python 3.14: set up by the caller's `actions/setup-python@v7` step before AWS credentials are configured. The publisher uses only the standard library. Its tests pass on Python 3.9 through 3.14.
- AWS CLI: configured by the caller with GitHub OIDC before this program runs.

## Supported events

The publisher accepts these caller events:

- `pull_request_target`: `opened`, `ready_for_review`, `reopened` and `synchronize`;
- `issue_comment`: `created`, `edited` and `deleted`, only when the issue is a non-draft pull request; and
- `issues`: `opened`.

PR intake events use `route=review`. New commits and PR comments use `route=notify-only`. The SNS message carries the route as a message attribute so routing remains explicit.

A shared-script update changes how subscribed events are processed. It cannot add a GitHub event subscription. Each caller owns its `on:` block and must explicitly subscribe to every event it sends.

## Adding a new caller repository

Configure the AWS trust and GitHub environment before merging the caller workflow. Do not let a workflow run create the environment implicitly, because an implicitly created environment has no secrets or protection rules.

### 1. Prepare the AWS role privately

Ask the infrastructure owner to authorize the new repository before adding secrets:

- Restrict the GitHub OIDC trust policy to the repository's exact environment subject and audience `sts.amazonaws.com`. A typical subject is `repo:OWNER/REPOSITORY:environment:kvs-notify`; repositories using GitHub's immutable subject claims also include owner and repository IDs. Confirm the repository's subject format and never replace any part with a wildcard.
- Limit the role's permissions to `sns:Publish` on the intended topic.
- Obtain the exact role ARN and topic ARN through an approved private channel.

This README intentionally contains no account IDs, role names, topic names or ARN values. Never put those values in a workflow, README, issue, pull request, commit, Actions variable or log output.

### 2. Create the GitHub environment

Repository administrators configure the environment in **Settings → Environments**:

1. Select **New environment**, enter `kvs-notify`, and select **Configure environment**.
2. Under **Deployment branches and tags**, choose **Selected branches and tags** and allow only the repository's default branch.
3. Do not add a required reviewer when notifications must run automatically; manual approval would block every notification job before it can read the secrets.
4. Under **Environment secrets**, add exactly these two secrets:
   - `KVS_NOTIFY_ROLE_ARN`: the private ARN of the least-privilege GitHub OIDC role.
   - `KVS_NOTIFY_TOPIC_ARN`: the private ARN of the intended SNS topic.

Use environment secrets, not plaintext workflow values or environment variables. GitHub shows each secret name after creation but does not reveal its stored value.

### 3. Allow the workflow events

From December 2, 2026, GitHub blocks some events in public repositories unless an Actions event policy allows them. Without that policy, the workflow may not start even when its `on:` block names the event.

Add an Actions event policy that applies to the repository and allows `pull_request_target`, `issue_comment` and `issues` for `.github/workflows/kvs-notify.yml` only. See GitHub's documentation [about Actions policies](https://docs.github.com/en/actions/concepts/about-actions-policies).

### 4. Add and verify the caller workflow

Add `.github/workflows/kvs-notify.yml` to the new repository. Keep `environment: kvs-notify`, `id-token: write`, the two existing secret references, the pinned Python version and the step order unchanged: shared checkout, then Python setup, then AWS credentials.

Before enabling notifications, verify:

- the environment allows only the default branch;
- both secret names exist under the `kvs-notify` environment;
- the AWS trust policy names the exact repository and `kvs-notify` environment;
- an Actions event policy allows every event in `.github/workflows/kvs-notify.yml`;
- the workflow checks out only this trusted shared directory before AWS credentials are configured; and
- Actions logs contain no secret values, account IDs or ARNs.

See GitHub's public documentation for [managing environments](https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments) and [configuring OIDC in AWS](https://docs.github.com/en/actions/how-tos/secure-your-work/security-harden-deployments/oidc-in-aws).

## Central rollout policy

Callers intentionally check out the demos default branch (`master`). A reviewed publisher change therefore reaches every caller automatically on its next event, without per-repository reference updates. This makes the demos default branch a shared execution trust boundary with a larger blast radius than an immutable commit pin.

The shared checkout must finish before AWS credentials are configured. The publisher then runs with the caller's temporary `sns:Publish` credentials. Because the job has `id-token: write`, every step in it can also request the job's OIDC token. That includes the publisher and the GitHub actions the job uses. Any IAM role that trusts `repo:OWNER/REPOSITORY:environment:kvs-notify` is therefore reachable from the job. Keep that subject trusted only by the publisher role.

## Security contract

- Protect the demos default branch from force pushes and deletion.
- Require review and CODEOWNERS approval for `.github/scripts/kvs-notify/**`, `.github/workflows/kvs-notify.yml` and `.github/CODEOWNERS`, with **Require review from Code Owners** turned on for the demos default branch.
- Use the same major version tags in every caller: `actions/checkout@v6`, `actions/setup-python@v7` and `aws-actions/configure-aws-credentials@v6`. Do not add other actions to the job.
- Keep the shared checkout before AWS credential configuration, scoped to this repository and directory, with persisted Git credentials disabled.
- Keep the caller workflow on the caller repository's default branch and use its `kvs-notify` environment.
- Never check out or execute pull request code under `pull_request_target`.
- Parse untrusted event fields only from `GITHUB_EVENT_PATH` with Python's `json` module. Never evaluate them as Python or shell source.
- Invoke AWS CLI with an argument list and `shell=False`; never construct a shell command from event data.
- Filter bot senders, bot-authored pull requests, all draft pull request activity and comments on regular issues.
- Bound pull request bodies, titles and comment text before publication.
- Route comments and new commits as `notify-only`; they must never enter the automatic-review queue.

## Updating

1. Change the publisher on a feature branch in this repository.
2. From the repository root, run `git fetch origin master`, then `python3 .github/scripts/kvs-notify/test_publish_event.py -v`, `python3 -m py_compile .github/scripts/kvs-notify/publish_event.py .github/scripts/kvs-notify/test_publish_event.py` and `git diff --check FETCH_HEAD...HEAD`. Run `git diff FETCH_HEAD...HEAD | grep -nE '[0-9]{12}|arn:aws[:]'` to find account IDs and ARNs, and read the diff for tokens and internal hostnames. The media-viewer canary in step 4 tests the publisher's behaviour.
3. Obtain the required review and CODEOWNERS approval before merging.
4. After merge, verify the merged default-branch SHA and immediately run the media-viewer canary.
5. If the canary fails, revert the demos change before testing other callers.

Caller workflows do not need updates when only the shared publisher implementation changes. They do need an `on:` update when a new GitHub event is added.
