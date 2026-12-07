#!/usr/bin/env python3
"""Publish bounded KVS GitHub event metadata to the configured SNS topic."""

import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

MAX_EVENT_BYTES = 1_000_000
MAX_TITLE = 300
MAX_PR_BODY = 20_000
MAX_COMMENT_BODY = 1_000
REPO_RE = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\Z")
SHA_RE = re.compile(r"[0-9a-f]{40}\Z")
REF_RE = re.compile(r"[A-Za-z0-9._][A-Za-z0-9._/-]{0,199}\Z")
COMMENT_ACTIONS = frozenset(("created", "edited", "deleted"))
PR_ACTIONS = frozenset(("opened", "ready_for_review", "reopened", "synchronize"))
REVIEW_ACTIONS = frozenset(("opened", "ready_for_review", "reopened"))


class FilteredEvent(Exception):
    """Expected event that should not be published."""


class InvalidEvent(Exception):
    """Malformed event that must fail closed."""


def require_env(name):
    value = os.environ.get(name)
    if not value:
        raise InvalidEvent("missing required environment")
    return value


def require_dict(value):
    if not isinstance(value, dict):
        raise InvalidEvent("expected object")
    return value


def require_str(obj, key, maximum, allow_empty=False):
    value = obj.get(key)
    minimum = 0 if allow_empty else 1
    if not isinstance(value, str) or not minimum <= len(value) <= maximum:
        raise InvalidEvent("invalid string field {}".format(key))
    return value


def require_int(obj, key):
    value = obj.get(key)
    if isinstance(value, bool) or not isinstance(value, int) or not 0 < value < 2**53:
        raise InvalidEvent("invalid integer field {}".format(key))
    return value


def bounded_text(value, maximum):
    if value is None:
        return ""
    if not isinstance(value, str):
        raise InvalidEvent("invalid text field")
    return value[:maximum]


def is_bot(user):
    if not isinstance(user, dict):
        return True
    login = user.get("login")
    kind = user.get("type")
    return not isinstance(login, str) or kind == "Bot" or login.endswith("[bot]")


def load_event(path_text):
    path = Path(path_text)
    if not path.is_file() or path.stat().st_size > MAX_EVENT_BYTES:
        raise InvalidEvent("invalid event file")
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise InvalidEvent("invalid event JSON") from exc
    return require_dict(value)


def repository_name(event):
    repository = require_dict(event.get("repository"))
    repo = require_str(repository, "full_name", 200)
    if not REPO_RE.fullmatch(repo):
        raise InvalidEvent("invalid repository")
    return repo


def common_message(event, event_name, obj, kind, action, route):
    repo = repository_name(event)
    number = require_int(obj, "number")
    title = bounded_text(obj.get("title"), MAX_TITLE)
    author = require_str(require_dict(obj.get("user")), "login", 80)
    actor_obj = require_dict(event.get("sender"))
    actor = require_str(actor_obj, "login", 80)
    actor_type = require_str(actor_obj, "type", 32)
    created_at = require_str(obj, "created_at", 40)
    url = require_str(obj, "html_url", 500)
    segment = "issues" if kind == "issue" else "pull"
    expected = "https://github.com/{}/{}/{}".format(repo, segment, number)
    if url != expected:
        raise InvalidEvent("invalid GitHub URL")
    return {
        "schema_version": 2,
        "kind": kind,
        "event": event_name,
        "action": action,
        "route": route,
        "repo": repo,
        "number": number,
        "title": title,
        "url": url,
        "author": author,
        "actor": actor,
        "actor_type": actor_type,
        "created_at": created_at,
    }


def pr_fields(pr):
    head = require_dict(pr.get("head"))
    base = require_dict(pr.get("base"))
    head_repo = require_dict(head.get("repo"))
    head_sha = require_str(head, "sha", 40)
    base_sha = require_str(base, "sha", 40)
    base_ref = require_str(base, "ref", 200)
    is_fork = head_repo.get("fork")
    if not SHA_RE.fullmatch(head_sha) or not SHA_RE.fullmatch(base_sha):
        raise InvalidEvent("invalid commit SHA")
    if not REF_RE.fullmatch(base_ref) or ".." in base_ref.split("/"):
        raise InvalidEvent("invalid base ref")
    if not isinstance(is_fork, bool):
        raise InvalidEvent("invalid fork state")
    return {
        "head_sha": head_sha,
        "base_sha": base_sha,
        "base_ref": base_ref,
        "is_fork": is_fork,
        "author_association": bounded_text(pr.get("author_association"), 80),
    }


def build_issue_message(event, action):
    if action != "opened":
        raise FilteredEvent("unsupported issue action")
    issue = require_dict(event.get("issue"))
    if is_bot(event.get("sender")) or is_bot(issue.get("user")):
        raise FilteredEvent("bot issue")
    return common_message(event, "issues", issue, "issue", action, "notify-only")


def build_pr_message(event, action):
    if action not in PR_ACTIONS:
        raise FilteredEvent("unsupported pull request action")
    pr = require_dict(event.get("pull_request"))
    if is_bot(event.get("sender")) or is_bot(pr.get("user")):
        raise FilteredEvent("bot pull request")
    if pr.get("draft") is not False:
        raise FilteredEvent("draft pull request")
    route = "review" if action in REVIEW_ACTIONS else "notify-only"
    kind = "pr" if route == "review" else "pr_activity"
    message = common_message(event, "pull_request_target", pr, kind, action, route)
    message.update(pr_fields(pr))
    message.update(
        draft=False,
        body=bounded_text(pr.get("body"), MAX_PR_BODY),
        activity={
            "type": "pull_request",
            "before": bounded_text(event.get("before"), 40),
            "after": bounded_text(event.get("after") or message["head_sha"], 40),
            "merged": False,
        },
    )
    if message["activity"]["before"] and not SHA_RE.fullmatch(message["activity"]["before"]):
        raise InvalidEvent("invalid previous commit SHA")
    if not SHA_RE.fullmatch(message["activity"]["after"]):
        raise InvalidEvent("invalid new commit SHA")
    return message


def validate_comment_pr(event):
    issue = require_dict(event.get("issue"))
    if not isinstance(issue.get("pull_request"), dict):
        raise FilteredEvent("regular issue comment")
    if is_bot(event.get("sender")) or is_bot(issue.get("user")):
        raise FilteredEvent("bot pull request or comment")
    if issue.get("draft") is not False:
        raise FilteredEvent("draft pull request")
    return issue


def build_comment_message(event, action):
    if action not in COMMENT_ACTIONS:
        raise FilteredEvent("unsupported comment action")
    issue = validate_comment_pr(event)
    comment = require_dict(event.get("comment"))
    if is_bot(comment.get("user")):
        raise FilteredEvent("bot comment")
    message = common_message(event, "issue_comment", issue, "pr_activity", action, "notify-only")
    pr_url = message["url"]
    comment_url = require_str(comment, "html_url", 600)
    if not comment_url.startswith(pr_url + "#issuecomment-"):
        raise InvalidEvent("invalid comment URL")
    body = "" if action == "deleted" else bounded_text(comment.get("body"), MAX_COMMENT_BODY)
    message.update(
        draft=False,
        activity={
            "type": "issue_comment",
            "id": require_int(comment, "id"),
            "author": require_str(require_dict(comment.get("user")), "login", 80),
            "author_type": require_str(require_dict(comment.get("user")), "type", 32),
            "body": body,
            "url": comment_url,
            "path": "",
            "line": None,
            "created_at": require_str(comment, "created_at", 40),
            "updated_at": bounded_text(comment.get("updated_at"), 40),
        },
    )
    return message


def build_message(event_name, event):
    action = require_str(event, "action", 64)
    if event_name == "issues":
        return build_issue_message(event, action)
    if event_name == "pull_request_target":
        return build_pr_message(event, action)
    if event_name == "issue_comment":
        return build_comment_message(event, action)
    raise FilteredEvent("unsupported event")


def publish(topic_arn, message, runner=subprocess.run):
    attributes = {
        "route": {"DataType": "String", "StringValue": message["route"]},
        "event": {"DataType": "String", "StringValue": message["event"]},
    }
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", prefix="kvs-notify-", suffix=".json") as handle:
        json.dump(message, handle, ensure_ascii=True, separators=(",", ":"))
        handle.flush()
        child_env = os.environ.copy()
        child_env.pop("GITHUB_TOKEN", None)
        result = runner(
            [
                "aws",
                "sns",
                "publish",
                "--region",
                "us-west-2",
                "--topic-arn",
                topic_arn,
                "--message",
                "file://" + handle.name,
                "--message-attributes",
                json.dumps(attributes, separators=(",", ":")),
            ],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            env=child_env,
        )
    if result.returncode != 0:
        raise RuntimeError("SNS publish failed with exit code {}".format(result.returncode))


def main():
    try:
        event_name = require_env("GITHUB_EVENT_NAME")
        event_path = require_env("GITHUB_EVENT_PATH")
        topic_arn = require_env("TOPIC_ARN")
        event = load_event(event_path)
        message = build_message(event_name, event)
        publish(topic_arn, message)
        print("Published event.")
        return 0
    except FilteredEvent as exc:
        print("Filtered out ({}).".format(exc))
        return 0
    except (InvalidEvent, RuntimeError) as exc:
        print("Publisher failed: {}.".format(exc), file=sys.stderr)
        return 64


if __name__ == "__main__":
    sys.exit(main())
