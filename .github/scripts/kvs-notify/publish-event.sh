#!/usr/bin/env bash
# Shared implementation for the per-repository kvs-notify caller workflows.
set -euo pipefail

: "${GITHUB_EVENT_NAME:?GITHUB_EVENT_NAME is required}"
: "${GITHUB_EVENT_PATH:?GITHUB_EVENT_PATH is required}"
: "${TOPIC_ARN:?TOPIC_ARN is required}"
test -f "$GITHUB_EVENT_PATH" || { echo "GITHUB_EVENT_PATH is not a file" >&2; exit 64; }

# issue_comment payloads do not say whether the pull request is a draft. Read that one
# public PR record with the job's read-only GitHub token, and fail closed.
if [ "$GITHUB_EVENT_NAME" = "issue_comment" ]; then
  : "${GITHUB_TOKEN:?GITHUB_TOKEN is required for issue_comment draft checks}"
  comment_pr=$(jq -er '
    def bot($u): (($u.type // "") == "Bot") or (($u.login // "") | endswith("[bot]"));
    select(.issue.pull_request != null)
    | .action as $action
    | select(["created", "edited", "deleted"] | index($action))
    | select((bot(.sender) or bot(.issue.user)) | not)
    | [.repository.full_name, (.issue.number | tostring)] | @tsv
  ' "$GITHUB_EVENT_PATH") || {
    echo "Filtered out (bot author or sender, unsupported action, or non-PR comment)."
    exit 0
  }
  repo=${comment_pr%%$'\t'*}
  number=${comment_pr#*$'\t'}
  [[ "$repo" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ && "$number" =~ ^[1-9][0-9]{0,7}$ ]] || {
    echo "Invalid PR identity in issue_comment event." >&2
    exit 64
  }
  api_url="https://api.github.com/repos/$repo/pulls/$number"
  {
    printf 'header = "Authorization: Bearer %s"\n' "$GITHUB_TOKEN"
    printf 'header = "Accept: application/vnd.github+json"\n'
    printf 'header = "X-GitHub-Api-Version: 2022-11-28"\n'
    printf 'user-agent = "kvs-notify"\n'
  } | curl --fail --silent --show-error --retry 2 --connect-timeout 10 --max-time 20 \
      --config - "$api_url" > pr-state.json
  jq -e --arg repo "$repo" --argjson number "$number" '
    def bot($u): (($u.type // "") == "Bot") or (($u.login // "") | endswith("[bot]"));
    .number == $number and .base.repo.full_name == $repo and .draft == false and (bot(.user) | not)
  ' pr-state.json >/dev/null || {
    echo "Filtered out (draft or bot-authored pull request)."
    exit 0
  }
fi

jq --arg ev "$GITHUB_EVENT_NAME" '
  def bounded($size): (. // "" | tostring | .[0:$size]);
  def bot($user):
    (($user.type // "") == "Bot") or
    (($user.login // "") | endswith("[bot]"));
  def common($object; $kind; $action; $route):
    {schema_version: 2,
     kind: $kind,
     event: $ev,
     action: $action,
     route: $route,
     repo: .repository.full_name,
     number: $object.number,
     title: ($object.title | bounded(300)),
     url: $object.html_url,
     author: $object.user.login,
     actor: (.sender.login // ""),
     actor_type: (.sender.type // ""),
     created_at: $object.created_at};
  def pr_fields($pr):
    {head_sha: $pr.head.sha,
     base_sha: $pr.base.sha,
     base_ref: $pr.base.ref,
     is_fork: $pr.head.repo.fork,
     author_association: ($pr.author_association // "")};
  def comment_fields($comment; $action):
    {activity: {
       type: "issue_comment",
       id: $comment.id,
       author: $comment.user.login,
       author_type: ($comment.user.type // ""),
       body: (if $action == "deleted" then "" else ($comment.body | bounded(1000)) end),
       url: $comment.html_url,
       path: "",
       line: null,
       created_at: $comment.created_at,
       updated_at: $comment.updated_at}};

  select(bot(.sender) | not)
  | .action as $action
  | if $ev == "issues" then
      select($action == "opened")
      | select(bot(.issue.user) | not)
      | common(.issue; "issue"; $action; "notify-only")

    elif $ev == "pull_request_target" then
      .pull_request as $pr
      | select(["opened", "ready_for_review", "reopened", "synchronize"] | index($action))
      | select(bot($pr.user) | not)
      | select($pr.draft | not)
      | (if ["opened", "ready_for_review", "reopened"] | index($action)
         then "review"
         else "notify-only"
         end) as $route
      | common($pr; (if $route == "review" then "pr" else "pr_activity" end); $action; $route)
        + pr_fields($pr)
        + {draft: $pr.draft,
           body: ($pr.body | bounded(20000)),
           activity: {
             type: "pull_request",
             before: (.before // ""),
             after: (.after // $pr.head.sha),
             merged: false}}

    elif $ev == "issue_comment" then
      select(.issue.pull_request != null)
      | select(["created", "edited", "deleted"] | index($action))
      | select(bot(.issue.user) | not)
      | common(.issue; "pr_activity"; $action; "notify-only")
        + {draft: false}
        + comment_fields(.comment; $action)

    else
      empty
    end
' "$GITHUB_EVENT_PATH" > message.json

if [ ! -s message.json ]; then
  echo "Filtered out (unsupported event, bot author or sender, draft, or non-PR comment)."
  exit 0
fi

route=$(jq -er '.route' message.json)
event=$(jq -er '.event' message.json)
message_attributes=$(jq -nc --arg route "$route" --arg event "$event" '{
  route: {DataType: "String", StringValue: $route},
  event: {DataType: "String", StringValue: $event}
}')

aws sns publish \
  --region us-west-2 \
  --topic-arn "$TOPIC_ARN" \
  --message file://message.json \
  --message-attributes "$message_attributes"
