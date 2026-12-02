#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
PUBLISHER="$SCRIPT_DIR/publish-event.sh"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/kvs-notify-test.XXXXXX")
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/bin"
cat > "$WORK/bin/aws" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$@" > "${AWS_ARGS_FILE:?}"
printf '%s\n' '{"MessageId":"test-message-id"}'
STUB
cat > "$WORK/bin/curl" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
cat > "${CURL_ARGS_FILE:?}.config"
printf '%s\n' "$@" > "${CURL_ARGS_FILE:?}"
printf '{"number":42,"draft":%s,"user":{"login":"author","type":"%s"},"base":{"repo":{"full_name":"aws-samples/test-repo"}}}\n' \
  "${CURL_DRAFT:-false}" "${CURL_AUTHOR_TYPE:-User}"
STUB
chmod +x "$WORK/bin/aws" "$WORK/bin/curl"

pass_count=0
fail() {
  echo "FAIL: $*" >&2
  exit 1
}
pass() {
  pass_count=$((pass_count + 1))
  echo "PASS: $*"
}

run_event() {
  local name=$1 event_name=$2 payload=$3 draft=${4:-false} api_author_type=${5:-User}
  local case_dir="$WORK/$name"
  mkdir -p "$case_dir"
  printf '%s\n' "$payload" > "$case_dir/event.json"
  (
    cd "$case_dir"
    PATH="$WORK/bin:$PATH" \
    AWS_ARGS_FILE="$case_dir/aws-args" \
    CURL_ARGS_FILE="$case_dir/curl-args" \
    CURL_DRAFT="$draft" \
    CURL_AUTHOR_TYPE="$api_author_type" \
    GITHUB_TOKEN='FAKE_GITHUB_TOKEN_FOR_TEST' \
    GITHUB_EVENT_NAME="$event_name" \
    GITHUB_EVENT_PATH="$case_dir/event.json" \
    TOPIC_ARN='test-topic-arn' \
      bash "$PUBLISHER" >/dev/null
  )
}

pr_payload() {
  local action=$1 sender_type=${2:-User} draft=${3:-false} author_type=${4:-User}
  jq -nc \
    --arg action "$action" \
    --arg sender_type "$sender_type" \
    --arg author_type "$author_type" \
    --argjson draft "$draft" \
    '{action:$action,
      repository:{full_name:"aws-samples/test-repo"},
      sender:{login:(if $sender_type == "Bot" then "sender[bot]" else "reviewer" end),type:$sender_type},
      before:"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      after:"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
      pull_request:{number:42,title:"Test PR",html_url:"https://github.com/aws-samples/test-repo/pull/42",
        created_at:"2026-12-02T00:00:00Z",draft:$draft,merged:false,body:"PR body",
        user:{login:(if $author_type == "Bot" then "author[bot]" else "author" end),type:$author_type},
        author_association:"CONTRIBUTOR",
        head:{sha:"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",repo:{fork:true}},
        base:{sha:"cccccccccccccccccccccccccccccccccccccccc",ref:"master"}}}'
}

comment_payload() {
  local action=$1 body=$2 sender_type=${3:-User} author_type=${4:-User}
  jq -nc --arg action "$action" --arg body "$body" --arg sender_type "$sender_type" --arg author_type "$author_type" \
    '{action:$action,repository:{full_name:"aws-samples/test-repo"},
      sender:{login:(if $sender_type == "Bot" then "sender[bot]" else "commenter" end),type:$sender_type},
      issue:{number:42,title:"Test PR",html_url:"https://github.com/aws-samples/test-repo/pull/42",
        created_at:"2026-12-02T00:00:00Z",
        user:{login:(if $author_type == "Bot" then "author[bot]" else "author" end),type:$author_type},
        pull_request:{url:"https://api.github.com/repos/aws-samples/test-repo/pulls/42"}},
      comment:{id:7,body:$body,html_url:"https://github.com/aws-samples/test-repo/pull/42#issuecomment-7",
        created_at:"2026-12-02T01:00:00Z",updated_at:"2026-12-02T01:00:00Z",
        user:{login:"commenter",type:"User"}}}'
}

payload=$(pr_payload opened)
run_event pr-opened pull_request_target "$payload"
jq -e '.kind == "pr" and .route == "review" and .action == "opened"' "$WORK/pr-opened/message.json" >/dev/null || fail 'opened PR routing'
grep -q 'StringValue.*review' "$WORK/pr-opened/aws-args" || fail 'review message attribute'
pass 'opened PR routes to review'

payload=$(pr_payload synchronize)
run_event pr-synchronize pull_request_target "$payload"
jq -e '.kind == "pr_activity" and .route == "notify-only" and .draft == false and .action == "synchronize" and .activity.after == .head_sha' "$WORK/pr-synchronize/message.json" >/dev/null || fail 'synchronize payload'
grep -q 'StringValue.*notify-only' "$WORK/pr-synchronize/aws-args" || fail 'synchronize notify-only message attribute'
pass 'new commit routes to notification only'

for case in opened:review ready_for_review:review reopened:review synchronize:notify-only; do
  action=${case%%:*} route=${case#*:}
  run_event "route-$action" pull_request_target "$(pr_payload "$action")"
  jq -e --arg route "$route" '.route == $route' "$WORK/route-$action/message.json" >/dev/null || fail "$action route"
  grep -qxF "{\"route\":{\"DataType\":\"String\",\"StringValue\":\"$route\"},\"event\":{\"DataType\":\"String\",\"StringValue\":\"pull_request_target\"}}" \
    "$WORK/route-$action/aws-args" || fail "$action route attribute"
done
pass 'each PR action has the expected route and SNS attribute'

payload=$(pr_payload synchronize User true)
run_event draft-synchronize pull_request_target "$payload"
test ! -s "$WORK/draft-synchronize/message.json" || fail 'draft synchronize was published'
test ! -e "$WORK/draft-synchronize/aws-args" || fail 'draft synchronize called aws'
pass 'draft commit activity is filtered'

payload=$(pr_payload opened User false Bot)
run_event bot-pr pull_request_target "$payload"
test ! -s "$WORK/bot-pr/message.json" || fail 'bot-authored PR entered review'
test ! -e "$WORK/bot-pr/aws-args" || fail 'bot-authored PR called aws'
pass 'bot-authored PR is filtered'

injection_marker="$WORK/injection-ran"
injection_body='$(touch '"$injection_marker"')'
payload=$(comment_payload created "$injection_body")
run_event issue-comment issue_comment "$payload"
jq -e --arg body "$injection_body" '.kind == "pr_activity" and .route == "notify-only" and .draft == false and .activity.type == "issue_comment" and .activity.body == $body' "$WORK/issue-comment/message.json" >/dev/null || fail 'issue comment payload'
grep -q 'StringValue.*notify-only' "$WORK/issue-comment/aws-args" || fail 'comment notify-only message attribute'
test ! -e "$injection_marker" || fail 'comment text executed as shell'
pass 'PR comment remains inert notification data'

grep -qxF 'header = "Authorization: Bearer FAKE_GITHUB_TOKEN_FOR_TEST"' "$WORK/issue-comment/curl-args.config" || fail 'PR read did not send the GitHub token'
! grep -qF 'FAKE_GITHUB_TOKEN_FOR_TEST' "$WORK/issue-comment/curl-args" || fail 'GitHub token was on the curl command line'
pass 'GitHub token is sent through curl config, not argv'

payload=$(comment_payload deleted 'deleted text must not be sent')
run_event deleted-comment issue_comment "$payload"
test "$(jq -r '.activity.body' "$WORK/deleted-comment/message.json")" = "" || fail 'deleted comment body retained'
pass 'deleted comment body is removed'

payload=$(comment_payload created 'draft comment')
run_event draft-comment issue_comment "$payload" true
test ! -s "$WORK/draft-comment/message.json" || fail 'draft PR comment was published'
test ! -e "$WORK/draft-comment/aws-args" || fail 'draft PR comment called aws'
pass 'draft PR comment is filtered using GitHub metadata'

payload=$(comment_payload created 'bot PR comment' User Bot)
run_event bot-pr-comment issue_comment "$payload"
test ! -e "$WORK/bot-pr-comment/curl-args" || fail 'bot PR comment called GitHub API'
test ! -e "$WORK/bot-pr-comment/aws-args" || fail 'bot PR comment called aws'
pass 'bot-authored PR comments are filtered'

payload=$(comment_payload created 'bot sender comment' Bot User)
run_event bot-sender issue_comment "$payload"
test ! -e "$WORK/bot-sender/curl-args" || fail 'bot sender called GitHub API'
test ! -e "$WORK/bot-sender/aws-args" || fail 'bot sender called aws'
pass 'bot comment sender is filtered'

payload=$(jq -nc '{action:"created",repository:{full_name:"aws-samples/test-repo"},sender:{login:"commenter",type:"User"},issue:{number:9,title:"Issue",html_url:"https://github.com/aws-samples/test-repo/issues/9",created_at:"2026-12-02T00:00:00Z",user:{login:"author",type:"User"}},comment:{id:8,body:"issue comment",html_url:"https://github.com/aws-samples/test-repo/issues/9#issuecomment-8",created_at:"2026-12-02T01:00:00Z",updated_at:"2026-12-02T01:00:00Z",user:{login:"commenter",type:"User"}}}')
run_event non-pr-comment issue_comment "$payload"
test ! -e "$WORK/non-pr-comment/curl-args" || fail 'regular issue comment called GitHub API'
test ! -e "$WORK/non-pr-comment/aws-args" || fail 'regular issue comment called aws'
pass 'regular issue comment is filtered'

long_body=$(jq -rn '"x" * 1500')
payload=$(comment_payload created "$long_body")
run_event long-comment issue_comment "$payload"
test "$(jq -r '.activity.body | length' "$WORK/long-comment/message.json")" -eq 1000 || fail 'comment bound'
pass 'comment text is bounded'

payload=$(jq -nc '{action:"submitted",repository:{full_name:"aws-samples/test-repo"},sender:{login:"reviewer",type:"User"},pull_request:{number:42}}')
run_event unsupported-review pull_request_review "$payload"
test ! -s "$WORK/unsupported-review/message.json" || fail 'review event was published'
test ! -e "$WORK/unsupported-review/aws-args" || fail 'review event called aws'
pass 'review events are unsupported'

echo "$pass_count tests passed"
