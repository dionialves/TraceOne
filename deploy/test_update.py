import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


OLD = "a" * 40
LATEST = "b" * 40
SPECIFIC = "c" * 40


class UpdateTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        for name in ("deploy", "bin", "git-state"):
            (self.root / name).mkdir()
        (self.root / ".env").touch()
        (self.root / "compose.yaml").touch()
        shutil.copyfile(Path(__file__).with_name("update.sh"), self.root / "deploy/update.sh")
        self.events = self.root / "events"
        self.state = self.root / "git-state/traceone-deploy.state"
        self.events.touch()
        scripts = {
            "git": """#!/bin/sh
echo "git $*" >> "$EVENTS"
case "$*" in
    'rev-parse --absolute-git-dir') echo "$ROOT/git-state" ;;
    'rev-parse --verify --end-of-options origin/main^{commit}') echo "$LATEST" ;;
    'rev-parse --verify --end-of-options v1^{commit}') echo "$SPECIFIC" ;;
    'rev-parse --verify --end-of-options '*)
        ref=${4%\^\{commit\}}
        case "$ref" in "$OLD"|"$LATEST"|"$SPECIFIC") echo "$ref" ;; *) exit 1 ;; esac ;;
    'show '*) echo "# $2" ;;
esac
""",
            "flock": "#!/bin/sh\n[ \"$FAIL_AT\" != lock ]\n",
            "sleep": "#!/bin/sh\nexit 0\n",
            "docker": """#!/bin/sh
set -eu
echo "docker $*" >> "$EVENTS"
case "$*" in
    'inspect --format {{.Config.Image}} app-id') echo "ghcr.io/dionialves/traceone-app:$OLD" ;;
    'inspect --format '*)
        if [ "$FAIL_AT" = health ]; then echo 'running unhealthy'; else echo 'running healthy'; fi ;;
    *'ps -a -q postgres'|*'ps -q postgres')
        if [ "$FAIL_AT" != missing_db ]; then echo postgres-id; fi ;;
    *'ps -a -q app') echo app-id ;;
    *'ps -a -q collector') echo collector-id ;;
    *'ps -a -q tftp') echo tftp-id ;;
    *'pull --policy missing app collector tftp')
        echo "pull SHA=$TRACEONE_SHA" >> "$EVENTS"
        [ "$FAIL_AT" != pull ] ;;
    *'stop app') [ "$FAIL_AT" != stop ] ;;
    *'up -d --no-deps --no-build --pull never app') [ "$FAIL_AT" != app_start ] ;;
esac
""",
        }
        for name, script in scripts.items():
            path = self.root / "bin" / name
            path.write_text(script)
            path.chmod(0o755)

    def run_update(self, *args, fail_at=""):
        self.events.write_text("")
        result = subprocess.run(
            ["bash", str(self.root / "deploy/update.sh"), *args],
            env={**os.environ, "PATH": f"{self.root / 'bin'}:{os.environ['PATH']}",
                 "EVENTS": str(self.events), "FAIL_AT": fail_at, "APP_HEALTH_TIMEOUT": "1",
                 "ROOT": str(self.root), "OLD": OLD, "LATEST": LATEST, "SPECIFIC": SPECIFIC},
            capture_output=True, text=True, timeout=10,
        )
        return result, self.events.read_text().splitlines()

    def assert_state(self, current, previous="-", pending="-"):
        self.assertEqual(self.state.read_text().splitlines(), [current, previous, pending])

    def assert_safe(self, events):
        forbidden = ("psql", "prune", "--volumes", " down ", "git checkout", "git reset", "git pull")
        self.assertFalse(any(term in event for event in events for term in forbidden))
        self.assertFalse(any(" up " in event and " postgres" in event for event in events))

    def test_latest_uses_published_images_and_target_manifests(self):
        result, events = self.run_update()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("git fetch origin main", events)
        for filename in ("compose.yaml", "compose.prod.yaml"):
            self.assertIn(f"git show {LATEST}:{filename}", events)
        ordered = [
            "pull --policy missing app collector tftp",
            "stop app",
            "up -d --no-deps --no-build --pull never --wait --wait-timeout 180 collector tftp",
            "up -d --no-deps --no-build --pull never app",
            "inspect --format {{.State.Status}}",
        ]
        indices = [next(i for i, event in enumerate(events) if term in event) for term in ordered]
        self.assertEqual(indices, sorted(indices))
        self.assertIn(f"pull SHA={LATEST}", events)
        self.assert_state(LATEST, OLD)
        self.assert_safe(events)

    def test_specific_version_and_rollback(self):
        result, events = self.run_update("v1")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"pull SHA={SPECIFIC}", events)
        self.assert_state(SPECIFIC, OLD)
        result, events = self.run_update("rollback")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"pull SHA={OLD}", events)
        self.assert_state(OLD, SPECIFIC)
        self.assert_safe(events)

    def test_reinstall_does_not_lose_previous(self):
        for _ in range(2):
            result, _ = self.run_update()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assert_state(LATEST, OLD)

    def test_pull_missing_db_and_lock_fail_before_stopping_app(self):
        for failure in ("pull", "missing_db", "lock"):
            with self.subTest(failure=failure):
                result, events = self.run_update(fail_at=failure)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(any(" up " in event or " stop " in event for event in events))
                self.assertFalse(self.state.exists())
                self.assert_safe(events)

    def test_failed_deploy_rolls_back_to_last_installed_version(self):
        result, _ = self.run_update()
        self.assertEqual(result.returncode, 0, result.stderr)
        result, events = self.run_update("v1", fail_at="app_start")
        self.assertNotEqual(result.returncode, 0)
        self.assert_state(LATEST, OLD, SPECIFIC)
        result, events = self.run_update("rollback")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"pull SHA={LATEST}", events)
        self.assert_state(LATEST, OLD)
        self.assert_safe(events)

    def test_unhealthy_deploy_preserves_rollback_target(self):
        result, events = self.run_update(fail_at="health")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("não ficaram saudáveis", result.stderr)
        self.assert_state(OLD, "-", LATEST)
        self.assert_safe(events)

    def test_stop_failure_does_not_start_services(self):
        result, events = self.run_update(fail_at="stop")
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any(" up " in event for event in events))
        self.assert_state(OLD, "-", LATEST)

    def test_rollback_without_history_and_unknown_version(self):
        for args in (("rollback",), ("unknown",)):
            with self.subTest(args=args):
                result, events = self.run_update(*args)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(any(" stop " in event or " up " in event for event in events))

    def test_help_does_not_access_docker(self):
        result, events = self.run_update("--help")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(events, [])


if __name__ == "__main__":
    unittest.main()
