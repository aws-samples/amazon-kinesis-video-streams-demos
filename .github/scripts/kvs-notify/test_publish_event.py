#!/usr/bin/env python3
"""Unit tests for the dependency-free kvs-notify publisher."""

import importlib.util
import json
import os
import random
import subprocess
import tempfile
import unittest
from pathlib import Path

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


def comment_event(action="created", body="hello", sender=None, author=None, comment_author=None, draft=False):
    return {
        "action": action,
        "repository": {"full_name": REPO},
        "sender": sender or user("commenter"),
        "issue": {
            "number": 42,
            "title": "Test PR",
            "html_url": PR_URL,
            "created_at": "2026-12-02T00:00:00Z",
            "draft": draft,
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
        message = publisher.build_message("issue_comment", comment_event())
        self.assertEqual(message["kind"], "pr_activity")
        self.assertEqual(message["route"], "notify-only")
        self.assertEqual(message["activity"]["body"], "hello")
        self.assertEqual(message["activity"]["path"], "")
        self.assertIsNone(message["activity"]["line"])
        self.assertFalse(message["draft"])

    def test_deleted_comment_drops_body(self):
        message = publisher.build_message("issue_comment", comment_event("deleted", "must disappear"))
        self.assertEqual(message["activity"]["body"], "")

    def test_comment_body_is_bounded_and_inert(self):
        body = "$(touch should-not-run)" + "x" * 1500
        message = publisher.build_message("issue_comment", comment_event(body=body))
        self.assertEqual(len(message["activity"]["body"]), 1000)
        self.assertTrue(message["activity"]["body"].startswith("$(touch should-not-run)"))

    def test_draft_activity_is_filtered(self):
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("pull_request_target", pr_event("synchronize", draft=True))
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("issue_comment", comment_event(draft=True))
        missing = comment_event()
        del missing["issue"]["draft"]
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("issue_comment", missing)

    def test_bot_pr_and_bot_senders_are_filtered(self):
        bot = user("dependabot[bot]", "Bot")
        for event in (pr_event(author=bot), pr_event(sender=bot)):
            with self.assertRaises(publisher.FilteredEvent):
                publisher.build_message("pull_request_target", event)
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("issue_comment", comment_event(sender=bot))
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("issue_comment", comment_event(author=bot))
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("issue_comment", comment_event(comment_author=bot))

    def test_regular_issue_comment_is_filtered(self):
        event = comment_event()
        del event["issue"]["pull_request"]
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("issue_comment", event)

    def test_review_events_are_unsupported(self):
        with self.assertRaises(publisher.FilteredEvent):
            publisher.build_message("pull_request_review", {"action": "submitted"})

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
        bad = pr_event()
        bad["before"] = "not-a-sha"
        cases.append(bad)
        bad = pr_event()
        bad["pull_request"]["base"]["ref"] = "../escape"
        cases.append(bad)
        bad = pr_event()
        bad["repository"]["full_name"] = "bad repo"
        cases.append(bad)
        bad = comment_event()
        bad["comment"]["html_url"] = "https://example.com/comment/7"
        cases.append(bad)
        for event in cases:
            with self.subTest(event=event):
                name = "issue_comment" if "comment" in event else "pull_request_target"
                with self.assertRaises(publisher.InvalidEvent):
                    publisher.build_message(name, event)

    def test_malformed_payload_fuzz_fails_closed(self):
        rng = random.Random(20261204)
        keys = ["action", "repository", "sender", "issue", "pull_request", "comment"]
        values = [None, True, False, 0, 1, "", "x", [], {}, {"login": "x"}]
        for event_name in ("issues", "pull_request_target", "issue_comment", "unknown"):
            for _ in range(200):
                payload = {}
                for _ in range(rng.randint(0, len(keys))):
                    payload[rng.choice(keys)] = rng.choice(values)
                try:
                    result = publisher.build_message(event_name, payload)
                except (publisher.FilteredEvent, publisher.InvalidEvent):
                    continue
                self.assertIsInstance(result, dict)


class PublishTests(unittest.TestCase):
    def test_route_attributes_for_each_pr_action(self):
        expected = {
            "opened": "review",
            "ready_for_review": "review",
            "reopened": "review",
            "synchronize": "notify-only",
        }

        class Result:
            returncode = 0

        for action, route in expected.items():
            with self.subTest(action):
                seen = {}

                def runner(args, **kwargs):
                    seen["attrs"] = json.loads(args[args.index("--message-attributes") + 1])
                    return Result()

                message = publisher.build_message("pull_request_target", pr_event(action))
                publisher.publish("test-topic", message, runner=runner)
                self.assertEqual(
                    seen["attrs"],
                    {
                        "route": {"DataType": "String", "StringValue": route},
                        "event": {"DataType": "String", "StringValue": "pull_request_target"},
                    },
                )

    def test_aws_uses_argv_private_temp_file_and_clean_env(self):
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
            seen["path"] = path
            seen["mode"] = oct(os.stat(path).st_mode & 0o777)
            seen["message"] = json.loads(Path(path).read_text(encoding="utf-8"))
            return Result()

        with mock_env(GITHUB_TOKEN="TOKEN_FOR_TEST"):
            publisher.publish("test-topic", message, runner=runner)
        self.assertIsInstance(seen["args"], list)
        self.assertNotIn("shell", seen["kwargs"])
        self.assertEqual(seen["mode"], "0o600")
        self.assertEqual(seen["message"], message)
        child_env = seen["kwargs"].pop("env")
        self.assertFalse("GITHUB_TOKEN" in child_env, "GITHUB_TOKEN reached the aws environment")
        self.assertNotIn("TOKEN_FOR_TEST", json.dumps(seen))
        self.assertFalse(Path(seen["path"]).exists())

    def test_maximum_message_stays_under_sns_limit(self):
        event = pr_event("opened")
        event["pull_request"]["title"] = "😀" * publisher.MAX_TITLE
        event["pull_request"]["body"] = "😀" * publisher.MAX_PR_BODY
        message = publisher.build_message("pull_request_target", event)
        encoded = json.dumps(message, ensure_ascii=True, separators=(",", ":")).encode("ascii")
        self.assertLess(len(encoded), 262_144)
        self.assertGreater(len(encoded), 240_000)

    def test_aws_failure_includes_exit_code(self):
        class Result:
            returncode = 255

        with self.assertRaisesRegex(RuntimeError, "SNS publish failed with exit code 255"):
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
            path.write_bytes(b"x" * (publisher.MAX_EVENT_BYTES + 1))
            with self.assertRaises(publisher.InvalidEvent):
                publisher.load_event(str(path))

    def test_compatibility_wrapper(self):
        wrapper = HERE / "publish-event.sh"
        text = wrapper.read_text(encoding="utf-8")
        self.assertIn('exec python3 "$(dirname "$0")/publish_event.py" "$@"', text)
        subprocess.run(["bash", "-n", str(wrapper)], check=True)

    def test_compatibility_wrapper_end_to_end(self):
        wrapper = HERE / "publish-event.sh"
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            event_path = root / "event.json"
            args_path = root / "aws-args"
            env_path = root / "aws-env"
            event_path.write_text(json.dumps(issue_event()), encoding="utf-8")
            aws = root / "aws"
            aws.write_text(
                "#!/usr/bin/env bash\n"
                "printf '%s\\n' \"$@\" > \"$AWS_ARGS_FILE\"\n"
                "printf '%s' \"${GITHUB_TOKEN-unset}\" > \"$AWS_ENV_FILE\"\n",
                encoding="utf-8",
            )
            aws.chmod(0o700)
            env = os.environ.copy()
            env.update(
                PATH=str(root) + os.pathsep + env["PATH"],
                AWS_ARGS_FILE=str(args_path),
                AWS_ENV_FILE=str(env_path),
                GITHUB_EVENT_NAME="issues",
                GITHUB_EVENT_PATH=str(event_path),
                GITHUB_TOKEN="TOKEN_FOR_TEST",
                TOPIC_ARN="test-topic",
            )
            result = subprocess.run(
                ["bash", str(wrapper)],
                check=False,
                capture_output=True,
                text=True,
                env=env,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), "Published event.")
            self.assertEqual(env_path.read_text(encoding="utf-8"), "unset")
            args = args_path.read_text(encoding="utf-8").splitlines()
            message_path = args[args.index("--message") + 1][len("file://"):]
            self.assertFalse(Path(message_path).exists())


class mock_env:
    def __init__(self, **updates):
        self.updates = updates
        self.original = None

    def __enter__(self):
        self.original = os.environ.copy()
        os.environ.update(self.updates)
        return self

    def __exit__(self, *args):
        os.environ.clear()
        os.environ.update(self.original)


if __name__ == "__main__":
    unittest.main()
