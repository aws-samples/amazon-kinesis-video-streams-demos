#!/usr/bin/env bash
# Shared implementation for the per-repository kvs-notify caller workflows.
set -euo pipefail

: "${GITHUB_EVENT_NAME:?GITHUB_EVENT_NAME is required}"
: "${GITHUB_EVENT_PATH:?GITHUB_EVENT_PATH is required}"
: "${TOPIC_ARN:?TOPIC_ARN is required}"
test -f "$GITHUB_EVENT_PATH" || { echo "GITHUB_EVENT_PATH is not a file" >&2; exit 64; }

jq --arg ev "$GITHUB_EVENT_NAME" '
  (if $ev == "issues" then .issue else .pull_request end) as $o
  | select($o.user.type != "Bot" and ($o.user.login | endswith("[bot]") | not))
  | select($ev == "issues" or .action == "ready_for_review" or ($o.draft | not))
  | ({kind: (if $ev == "issues" then "issue" else "pr" end),
      repo: .repository.full_name,
      number: $o.number,
      title: ($o.title | .[0:300]),
      url: $o.html_url,
      author: $o.user.login,
      created_at: $o.created_at}
     + if $ev == "issues" then {} else {
         head_sha: $o.head.sha,
         base_sha: $o.base.sha,
         base_ref: $o.base.ref,
         is_fork: $o.head.repo.fork,
         author_association: ($o.author_association // ""),
         body: (($o.body // "") | .[0:20000])
       } end)
' "$GITHUB_EVENT_PATH" > message.json

if [ ! -s message.json ]; then
  echo "Filtered out (bot author or draft)."
  exit 0
fi

aws sns publish \
  --region us-west-2 \
  --topic-arn "$TOPIC_ARN" \
  --message file://message.json
