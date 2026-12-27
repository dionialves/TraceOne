"""Rebuild the application on source changes, including Docker Desktop bind mounts."""

import os
import shutil
import signal
import subprocess
import threading
from pathlib import Path


POLL_SECONDS = 2


def log(message):
    print(f"[dev] {message}", flush=True)


def fingerprint(source):
    """Track edits, atomic replacements, new files and deletions without relying on inotify."""
    paths = [source / "pom.xml", *sorted((source / "src/main").rglob("*"))]
    result = []
    for path in paths:
        try:
            if path.is_file() and path.name != ".DS_Store":
                stat = path.stat()
                result.append((str(path), stat.st_ino, stat.st_mtime_ns, stat.st_size))
        except FileNotFoundError:
            # The editor may be replacing a file during this scan.
            continue
    return tuple(result)


def stop_process(process, timeout=20):
    if process is None or process.poll() is not None:
        return
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        pass
    try:
        process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait()


def run(source, build, jar, stopping, poll_seconds=POLL_SECONDS):
    attempted = None
    app = None
    compiler = None
    try:
        while not stopping.is_set():
            if app is not None and app.poll() is not None:
                log(f"Aplicação encerrada (código {app.returncode}). Aguardando alterações.")
                app = None

            current = fingerprint(source)
            if current == attempted:
                stopping.wait(poll_seconds)
                continue
            # Wait for a stable snapshot so a multi-file save triggers only one build.
            if stopping.wait(poll_seconds) or fingerprint(source) != current:
                continue
            attempted = current
            log("Compilando o código atualizado...")
            try:
                # Compile inside Linux, never in the host's target directory.
                shutil.copy2(source / "pom.xml", build / "pom.xml")
                main = build / "src/main"
                if main.exists():
                    shutil.rmtree(main)
                shutil.copytree(source / "src/main", main, ignore=shutil.ignore_patterns(".DS_Store"))
            except FileNotFoundError:
                log("Arquivos alterados durante a cópia. Aguardando a próxima alteração.")
                continue

            compiler = subprocess.Popen(
                ["mvn", "-B", "-ntp", "-Dmaven.test.skip=true", "-Djacoco.skip=true", "clean", "package"],
                cwd=build,
                start_new_session=True,
            )
            while compiler.poll() is None and not stopping.wait(0.2):
                pass
            if stopping.is_set():
                break
            if compiler.returncode != 0:
                log("Falha na compilação. A versão anterior, se ativa, continua rodando.")
                compiler = None
                continue
            compiler = None
            if fingerprint(source) != current:
                log("Novas alterações durante a compilação. Compilando novamente.")
                continue

            # Keep Maven's output separate from the JAR used by the live JVM.
            next_jar = jar.with_suffix(".next")
            shutil.copy2(build / "target/scriptping-1.0.0.jar", next_jar)
            log("Compilação concluída. Iniciando/reiniciando a aplicação...")
            stop_process(app)
            app = None
            if stopping.is_set():
                break
            next_jar.replace(jar)
            app = subprocess.Popen(["java", "-jar", str(jar)], cwd=jar.parent, start_new_session=True)
    finally:
        stop_process(compiler, timeout=5)
        stop_process(app)


if __name__ == "__main__":
    stopping = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stopping.set())
    signal.signal(signal.SIGINT, lambda *_: stopping.set())
    run(Path("/workspace/source"), Path("/build"), Path("/app/app.jar"), stopping)
