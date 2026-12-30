import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


class UpdateTests(unittest.TestCase):
    def run_update(self, fail_at=""):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "deploy").mkdir()
            (root / "bin").mkdir()
            (root / ".env").touch()
            shutil.copyfile(Path(__file__).with_name("update.sh"), root / "deploy/update.sh")
            events = root / "events"
            events.touch()
            scripts = {
                "git": """#!/bin/sh
case "$*" in
    'rev-parse --git-path routiva-update.lock') echo routiva-update.lock ;;
    'diff --quiet '*deploy/update.sh) [ "$FAIL_AT" != script_changed ] ;;
    'branch --show-current') echo main ;;
    'rev-parse '* ) echo abc123 ;;
esac
""",
                "flock": "#!/bin/sh\nexit 0\n",
                "docker": """#!/bin/sh
set -eu
echo "$*" >> "$EVENTS"
case "$*" in
    'compose -f compose.yaml -f compose.prod.yaml ps -a -q postgres'|'compose -f compose.yaml -f compose.prod.yaml ps -q postgres')
        echo postgres ;;
    'compose -f compose.yaml -f compose.prod.yaml ps -a -q app')
        echo app ;;
    'compose -f compose.yaml -f compose.prod.yaml pull --policy always app collector tftp')
        [ "$TRACEONE_SHA" = abc123 ]
        [ "$FAIL_AT" != pull ] ;;
    'compose -f compose.yaml -f compose.prod.yaml stop app')
        [ "$FAIL_AT" != stop ] ;;
    *'psql -X '*)
        sql=$(cat)
        case "$sql" in
            *"indicator_service"*)
                echo postflight >> "$EVENTS"
                printf '%s' "$sql" > "$EVENTS.post.sql"
                [ "$FAIL_AT" != postflight ] ;;
            *)
                echo preflight >> "$EVENTS"
                [ "$FAIL_AT" != preflight ] ;;
        esac ;;
esac
""",
            }
            for name, script in scripts.items():
                path = root / "bin" / name
                path.write_text(script)
                path.chmod(0o755)
            result = subprocess.run(
                ["bash", str(root / "deploy/update.sh")],
                env={**os.environ, "PATH": f"{root / 'bin'}:{os.environ['PATH']}",
                     "EVENTS": str(events), "FAIL_AT": fail_at, "APP_HEALTH_TIMEOUT": "1"},
                capture_output=True, text=True, timeout=10,
            )
            post_sql = Path(str(events) + ".post.sql")
            return result, events.read_text().splitlines(), post_sql.read_text() if post_sql.exists() else ""

    def test_pull_then_stop_then_start_then_validate_then_cleanup(self):
        result, events, sql = self.run_update()
        self.assertEqual(result.returncode, 0, result.stderr)
        ordered = [
            "preflight",
            "compose -f compose.yaml -f compose.prod.yaml pull --policy always app collector tftp",
            "compose -f compose.yaml -f compose.prod.yaml up -d --no-deps --no-build --pull never --wait --wait-timeout 180 collector tftp",
            "compose -f compose.yaml -f compose.prod.yaml stop app",
            "compose -f compose.yaml -f compose.prod.yaml up -d --no-deps --no-build --pull never app",
            "postflight",
            "system prune -a -f",
        ]
        self.assertEqual([events.index(event) for event in ordered],
                         sorted(events.index(event) for event in ordered))
        self.assertFalse(any(" build " in event for event in events))
        self.assertIn("BEGIN READ ONLY", sql)
        for name in ("ping_aggregate_history", "indicator_service", "indicator_late",
                     "ping_raw_target", "ping_history_promotion", "ping_history_retention",
                     "ping_aggregation_execution_stage", "destination_minutes", "effective_batch",
                     "availability_indicator", "ping_trend", "live_revision", "batch_id"):
            self.assertIn(name, sql)
        self.assertFalse(any("--volumes" in event or " down " in event for event in events))
        self.assertFalse(any(" up " in event and " postgres" in event for event in events))

    def test_preflight_or_pull_failure_does_not_stop_app(self):
        for failure in ("preflight", "pull"):
            with self.subTest(failure=failure):
                result, events, _ = self.run_update(failure)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(any(" up " in event or " stop " in event for event in events))
                self.assertNotIn("system prune -a -f", events)

    def test_script_change_requires_new_invocation(self):
        result, events, _ = self.run_update("script_changed")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("script mudou", result.stderr)
        self.assertNotIn("preflight", events)

    def test_stop_failure_does_not_start_app(self):
        result, events, _ = self.run_update("stop")
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn("compose -f compose.yaml -f compose.prod.yaml up -d --no-deps --no-build --pull never app", events)
        self.assertNotIn("system prune -a -f", events)

    def test_invalid_schema_does_not_prune(self):
        result, events, _ = self.run_update("postflight")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("postflight", events)
        self.assertNotIn("system prune -a -f", events)


if __name__ == "__main__":
    unittest.main()
