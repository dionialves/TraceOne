import os
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from watch import fingerprint, run


class WatchTests(unittest.TestCase):
    def test_fingerprint_tracks_atomic_replacement_and_deletion(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory)
            main = source / "src/main"
            main.mkdir(parents=True)
            pom = source / "pom.xml"
            pom.write_text("first")
            original = fingerprint(source)
            temp = source / "pom.tmp"
            temp.write_text("other")
            temp.replace(pom)
            replaced = fingerprint(source)
            self.assertNotEqual(original, replaced)
            java = main / "App.java"
            java.write_text("class App {}")
            self.assertNotEqual(replaced, fingerprint(source))
            java.unlink()
            self.assertEqual(replaced, fingerprint(source))

    def test_rebuild_restart_and_preserve_running_app_on_failed_build(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source, build, runtime, tools = [root / name for name in ("source", "build", "app", "bin")]
            main = source / "src/main"
            main.mkdir(parents=True)
            for path in (build, runtime, tools):
                path.mkdir()
            (source / "pom.xml").write_text("pom")
            code = main / "App.java"
            code.write_text("v1")
            events = root / "events"
            events.touch()
            for name, script in {
                "mvn": '''#!/bin/sh
set -eu
version=$(cat src/main/App.java)
echo "build:$version" >> "$EVENTS"
if [ "$version" = bad ]; then exit 1; fi
mkdir -p target
printf '%s' "$version" > target/scriptping-1.0.0.jar
''',
                "java": '''#!/bin/sh
set -eu
version=$(cat "$2")
trap 'echo "stop:$version" >> "$EVENTS"; exit 0' TERM
echo "start:$version" >> "$EVENTS"
while true; do sleep 0.1; done
''',
            }.items():
                path = tools / name
                path.write_text(script)
                path.chmod(0o755)

            def wait_for(event):
                deadline = time.monotonic() + 10
                while time.monotonic() < deadline:
                    if event in events.read_text().splitlines():
                        return
                    time.sleep(0.05)
                self.fail(f"Missing {event}; got {events.read_text()}")

            stopping = threading.Event()
            with patch.dict(os.environ, {"EVENTS": str(events), "PATH": f"{tools}:{os.environ['PATH']}"}):
                watcher = threading.Thread(target=run, args=(source, build, runtime / "app.jar", stopping, 0.1))
                watcher.start()
                try:
                    wait_for("start:v1")
                    code.write_text("bad")
                    wait_for("build:bad")
                    time.sleep(0.4)
                    self.assertNotIn("stop:v1", events.read_text())
                    self.assertEqual(1, events.read_text().count("build:bad"))
                    code.write_text("v2")
                    wait_for("start:v2")
                    self.assertIn("stop:v1", events.read_text())
                    self.assertEqual("v2", (runtime / "app.jar").read_text())
                finally:
                    stopping.set()
                    watcher.join(timeout=10)
                self.assertFalse(watcher.is_alive())
                self.assertIn("stop:v2", events.read_text())


if __name__ == "__main__":
    unittest.main()
