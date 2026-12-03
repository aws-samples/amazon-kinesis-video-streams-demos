#!/usr/bin/env python3
"""Unit tests for the dependency-free kvs-notify publisher."""

import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("publish_event", HERE / "publish_event.py")
publisher = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(publisher)

REPO = "aws-samples/test-repo"
PR_URL = "https://github.com/{}/pull/42".format(REPO)
SHA_A = "a" * 40
SHA_B = "b" * 40
SHA_C = "c" * 40


def user(login="author", kind="User"):
    return {"login": login, "type": kind}


def pr_event(action="opened", sender=None, author=None, draft=False):
    return {
        "action": action,
        "repository": {"full_name": REPO},
        "sender": sender or user("reviewer"),
        "before": SHA_A,
        "after": SHA_B,
        "pull_request": {
            "number": 42,
            "title": "Test PR",
            "html_url": PR_URL,
            "created_at": "2026-12-02T00:00:00Z",
            "draft": draft,
            "merged": False,
            "body": "PR body",
            "user": author or user(),
            "author_association": "CONTRIBUTOR",
            "head": {"sha": SHA_B, "repo": {"fork": True}},
            "base": {"sha": SHA_C, "ref": "master"},
        },
    }


def comment_event(action="created", body="hello", sender=None, author=None, comment_author=None):
    return {
        "action": action,
        "repository": {"full_name": REPO},
        "sender": sender or user("commenter"),
        "issue": {
            "number": 42,
            "title": "Test PR",
            "html_url": PR_URL,
            "created_at": "2026-12-02T00:00:00Z",
            "user": author or user(),
            "pull_request": {"url": "https://api.github.com/repos/{}/pulls/42".format(REPO)},
        },
        "comment": {
            "id": 7,
            "body": body,
            "html_url": PR_URL + "#issuecomment-7",
            "created_at": "2026-12-02T01:00:00Z",
            "updated_at": "2026-12-02T02:00:00Z",
            "user": comment_author or user("commenter"),
        },
    }


def issue_event():
    return {
        "action": "opened",
        "repository": {"full_name": REPO},
        "sender": user("reporter"),
        "issue": {
            "number": 9,
            "title": "Test issue",
            "html_url": "https://github.com/{}/issues/9".format(REPO),
            "created_at": "2026-12-02T00:00:00Z",
            "user": user("reporter"),
        },
    }


def pr_state(draft=False, author=None):
    return {
        "number": 42,
        "draft": draft,
        "user": author or user(),
        "base": {"repo": {"full_name": REPO}},
    }


class FakeResponse:
    def __init__(self, value):
        self.value = value

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def read(self, limit):
        return json.dumps(self.value).encode("utf-8")[:limit]


class BuildMessageTests(unittest.TestCase):
    def test_pr_routes(self):
        expected = {
            "opened": ("pr", "review"),
            "ready_for_review": ("pr", "review"),
            "reopened": ("pr", "review"),
            "synchronize": ("pr_activity", "notify-only"),
        }
        for action, pair in expected.items():
            with self.subTest(action):
                message = publisher.build_message("pull_request_target", pr_event(action))
                self.assertEqual((message["kind"], message["route"]), pair)
                self.assertFalse(message["draft"])

    def test_synchronize_activity(self):
        message = publisher.build_message("pull_request_target", pr_event("synchronize"))
        self.assertEqual(message["activity"], {"type": "pull_request", "before": SHA_A, "after": SHA_B, "merged": False})
        self.assertTrue(message["is_fork"])

    def test_issue(self):
        message = publisher.build_message("issues", issue_event())
        self.assertEqual(message["kind"], "issue")
        self.assertEqual(message["url"], "https://github.com/{}/issues/9".format(REPO))

    def test_comment(self):
        with mock.patch.object(publisher, "fetch_pr_state", return_value=pr_state()):
            message = publisher.build_message("issue_comment", comment_event(), "TOKEN_FOR_TEST")
        self.assertEqual(message["kind"], "pr_activity")
        self.assertEqual(message["route"], "notify-only")
        self.assertEqual(message["activity"]["body"], "hello")
        self.assertFalse(message["draft"])

    def test_deleted_comment_drops_body(self):
        with mock.patch.object(publisher, "fetch_pr_state", return_value=pr_state()):
            message = publisher.build_message(
                "issue_comment", comment_event("deleted", "must disappear"), "TOKEN_FOR_TEST"
            )
        self.assertEqual(message["activity"]["body"], "")

    def test_comment_body_is_bounded_and_inert(self):
        body = "$(touch should-not-run)" + "x" * 1500
        with mock.patch.object(publisher, "fetch_pr_state", return_value=pr_state()):
            message = publisher.build_message("issue_comment", comment_event(body=body), "TOKEN_FOR_TEST")
        self.assertEqual(len(message["activity"]["body"]), 1000)
        self.assertTrue(message["activity"]["body"].startswith("$(touch should-not-run)"))

    def test_draft_activity_is_filtered(self):
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("pull_request_target", pr_event("synchronize", draft=True))
        with mock.patch.object(publisher, "fetch_pr_state", return_value=pr_state(draft=True)):
            with self.assertRaises(publisher.FilteredEvent):
                publisher.build_message("issue_comment", comment_event(), "TOKEN_FOR_TEST")

    def test_bot_pr_and_bot_senders_are_filtered(self):
        bot = user("dependabot[bot]", "Bot")
        for event in (pr_event(author=bot), pr_event(sender=bot)):
            with self.assertRaises(publisher.FilteredEvent):
                publisher.build_message("pull_request_target", event)
        with mock.patch.object(publisher, "fetch_pr_state", return_value=pr_state()):
            with self.assertRaises(publisher.FilteredEvent):
                publisher.build_message("issue_comment", comment_event(sender=bot), "TOKEN_FOR_TEST")
            with self.assertRaises(publisher.FilteredEvent):
                publisher.build_message("issue_comment", comment_event(comment_author=bot), "TOKEN_FOR_TEST")

    def test_regular_issue_comment_is_filtered_before_api(self):
        event = comment_event()
        del event["issue"]["pull_request"]
        with mock.patch.object(publisher, "fetch_pr_state") as fetch:
            with self.assertRaises(publisher.FilteredEvent):
                publisher.build_message("issue_comment", event, "TOKEN_FOR_TEST")
        fetch.assert_not_called()

    def test_review_events_are_unsupported(self):
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("pull_request_review", {"action": "submitted"}, "TOKEN_FOR_TEST")

    def test_invalid_pr_fields_fail_closed(self):
        cases = []
        bad = pr_event()
        bad["pull_request"]["head"]["sha"] = "not-a-sha"
        cases.append(bad)
        bad = pr_event()
        bad["pull_request"]["head"]["repo"]["fork"] = None
        cases.append(bad)
        bad = pr_event()
        bad["pull_request"]["html_url"] = "https://example.com/pr/42"
        cases.append(bad)
        for event in cases:
            with self.subTest(event=event):
                with self.assertRaises(publisher.InvalidEvent):
                    publisher.build_message("pull_request_target", event)


class GitHubLookupTests(unittest.TestCase):
    def test_token_is_header_and_url_is_fixed(self):
        seen = {}

        def opener(request, timeout):
            seen["url"] = request.full_url
            seen["headers"] = dict(request.header_items())
            seen["timeout"] = timeout
            return FakeResponse(pr_state())

        value = publisher.fetch_pr_state(REPO, 42, "TOKEN_FOR_TEST", opener=opener, sleeper=lambda _: None)
        self.assertEqual(value["number"], 42)
        self.assertEqual(seen["url"], "https://api.github.com/repos/{}/pulls/42".format(REPO))
        self.assertEqual(seen["headers"]["Authorization"], "Bearer TOKEN_FOR_TEST")
        self.assertEqual(seen["timeout"], 20)

    def test_transient_reads_retry(self):
        calls = []

        def opener(request, timeout):
            calls.append(request.full_url)
            if len(calls) < 3:
                raise urllib.error.HTTPError(request.full_url, 503, "unavailable", {}, None)
            return FakeResponse(pr_state())

        publisher.fetch_pr_state(REPO, 42, "TOKEN_FOR_TEST", opener=opener, sleeper=lambda _: None)
        self.assertEqual(len(calls), 3)

    def test_redirect_is_refused(self):
        request = urllib.request.Request("https://api.github.com/repos/x/y/pulls/1")
        handler = publisher.NoRedirect()
        with self.assertRaises(urllib.error.HTTPError):
            handler.redirect_request(request, None, 302, "redirect", {}, "https://example.com/")


class PublishTests(unittest.TestCase):
    def test_aws_uses_argv_and_private_temp_file(self):
        message = publisher.build_message("pull_request_target", pr_event("synchronize"))
        seen = {}

        class Result:
            returncode = 0

        def runner(args, **kwargs):
            seen["args"] = args
            seen["kwargs"] = kwargs
            message_arg = args[args.index("--message") + 1]
            self.assertTrue(message_arg.startswith("file://"))
            path = message_arg[len("file://"):]
            seen["mode"] = oct(os.stat(path).st_mode & 0o777)
            seen["message"] = json.loads(Path(path).read_text(encoding="utf-8"))
            return Result()

        publisher.publish("test-topic", message, runner=runner)
        self.assertIsInstance(seen["args"], list)
        self.assertNotIn("shell", seen["kwargs"])
        self.assertEqual(seen["mode"], "0o600")
        self.assertEqual(seen["message"], message)
        self.assertNotIn("TOKEN_FOR_TEST", json.dumps(seen))
        attrs = json.loads(seen["args"][seen["args"].index("--message-attributes") + 1])
        self.assertEqual(attrs["route"]["StringValue"], "notify-only")

    def test_aws_failure_is_fixed_error(self):
        class Result:
            returncode = 1

        with self.assertRaisesRegex(RuntimeError, "SNS publish failed"):
            publisher.publish("test-topic", publisher.build_message("issues", issue_event()), runner=lambda *a, **k: Result())


class FileTests(unittest.TestCase):
    def test_load_event(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "event.json"
            path.write_text(json.dumps(issue_event()), encoding="utf-8")
            self.assertEqual(publisher.load_event(str(path))["action"], "opened")

    def test_invalid_event_file(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "event.json"
            path.write_text("not json", encoding="utf-8")
            with self.assertRaises(publisher.InvalidEvent):
                publisher.load_event(str(path))


if __name__ == "__main__":
    unittest.main()
