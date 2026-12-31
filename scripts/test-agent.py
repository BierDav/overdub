#!/usr/bin/env python3
"""Exercise the installed CLI, the counter app and two independent JVM scenes. Requires Java 21."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import time

ROOT = Path(__file__).resolve().parents[1]
DIST = ROOT / "modules/cli/build/install/overdub"
# The Windows .bat launcher leaves the host JVM running if the parent terminates cmd.exe.
CLI = (["java", "-cp", str(DIST / "lib/*"), "at.quickme.overdub.cli.MainKt"]
       if os.name == "nt" else [DIST / "bin/overdub"])
WORK = ROOT / "build/agent-tests"
WORK.mkdir(parents=True, exist_ok=True)


def check(folder):
    app = folder / "counter"
    shutil.copytree(ROOT / "samples/counter", app, ignore=shutil.ignore_patterns(
        ".gradle", ".kotlin", "build", "overdub", "local.properties"))
    source = app / "src/commonMain/kotlin/App.kt"
    source.write_text(source.read_text() + "\nval welcome = greeting(1)\nval port = \"1\".toInt()\n"
                      "var place by androidx.compose.runtime.mutableStateOf(\"first place\")\n")
    fixtures = app / "src/agent/kotlin/Fixtures.kt"
    shutil.copy(ROOT / "scripts/AgentFixtures.kt", fixtures.parent)
    fixtures.write_text(fixtures.read_text().replace("args, OverdubApp,",
                                                      "args, OverdubApp, *testFixtures(),"))
    settings = app / "settings.gradle.kts"
    settings.write_text(settings.read_text().replace('includeBuild("../..")',
                                                      f'includeBuild("{ROOT.as_posix()}")'))
    env = dict(os.environ, ORG_GRADLE_PROJECT_agentTools="true", ANDROID_SERIAL="none")
    wrapper = app / ("gradlew.bat" if os.name == "nt" else "gradlew")
    subprocess.run([wrapper, "overdubSceneDesktop"], cwd=app, env=env, check=True)
    # Leave a matching artifact from a previous build before starting the host.
    subprocess.run([wrapper, "overdubUpdateDesktop", "-Poverdub.mode=dev"], cwd=app, env=env, check=True)
    host = subprocess.Popen([*CLI, "dev", "--target", "desktop", "--tools"], cwd=app, env=env,
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)
    ready = threading.Event()

    def log():
        for line in host.stdout:
            print(line.rstrip(), flush=True)
            if "waiting for changes" in line:
                ready.set()
        ready.set()

    threading.Thread(target=log, daemon=True).start()

    def agent(*args, error=None):
        p = subprocess.run([*CLI, "agent", "--project", app, *args, "--json"],
                           text=True, capture_output=True, timeout=85)
        assert p.stdout, (args, p.stderr)
        result = json.loads(p.stdout)
        assert result.get("error") == error and (p.returncode == 0) == (error is None), (args, result)
        return result

    peer = None
    try:
        assert ready.wait(45) and host.poll() is None
        assert agent("list")["sessions"] == []
        base = next(r["id"] for r in agent("revisions")["revisions"] if r["base"])
        print("Base revision", base)
        events = agent("events")["events"]
        assert events[0]["type"] == "cached" and events[0]["attempt"] == 0, events
        assert events[1]["type"] == "building" and events[1]["attempt"] == 1, events

        def start(fixture, lease, error=None, revision=base):
            return agent("scene", "start", "--fixture", fixture, "--control", lease,
                         "--revision", revision, error=error).get("session")

        def labels(snapshot):
            return [n["label"] for n in snapshot["nodes"]]

        def session(sid, op, *args, error=None):
            return agent(*op.split(), "--session", sid, *args, error=error)

        one, two, three = (folder / f"writer-{n}" for n in range(3))
        a, b = start("counter", one), start("counter", two)
        assert a != b
        session(a, "scene stop", error="missing_lease")
        assert len(agent("list")["sessions"]) == 2
        session(a, "claim", "--control", three, error="session_busy")
        assert not three.exists()
        before = session(a, "snapshot", "--png", folder / "initial.png")
        assert before["revision"] == base and before["frame"] > 0
        assert (folder / "initial.png").read_bytes().startswith(b"\x89PNG")
        button = next(n for n in before["nodes"] if n["label"] == "Tap me")
        target = ["--snapshot", str(before["snapshot"]), "--node", str(button["node"])]
        session(a, "press", *target, "--control", two, error="invalid_lease")
        session(b, "press", *target, "--control", two, error="stale_snapshot")
        assert session(a, "snapshot")["snapshot"] == before["snapshot"]
        press = [*target, "--control", one, "--request-id", "one", "--settle"]
        after = session(a, "press", *press)
        assert after["settled"] and after["changed"] and "One tap" in labels(after)
        assert after == session(a, "press", *press)
        session(a, "press", *target, "--control", one, error="stale_snapshot")
        session(a, "press", "--tag", "absent", "--control", one, "--request-id", "one",
                error="request_conflict")
        assert "One tap" in labels(session(a, "wait", "--text", "One tap"))
        assert "Not a single tap" in labels(session(b, "snapshot"))
        session(a, "release", "--control", one)
        session(a, "claim", "--control", three)
        session(a, "renew", "--control", three)
        session(a, "scene stop", "--control", one, error="invalid_lease")

        form = start("form", folder / "form")
        start("form", folder / "clash", error="resource_busy")
        session(form, "set-text", "--tag", "name", "--text", "hello", "--settle",
                "--control", folder / "form")
        assert session(form, "query length")["value"] == 5
        session(form, "scroll", "--tag", "list", "--dy", "200", "--settle",
                "--control", folder / "form")
        failed = session(form, "invoke fail", "--control", folder / "form", "--settle")
        assert "Request failed" in labels(failed)
        session(form, "scene stop", "--control", folder / "form")
        sensitive = start("sensitive", folder / "sensitive")
        session(sensitive, "snapshot", "--png", folder / "secret.png", error="sensitive")
        assert not (folder / "secret.png").exists()
        session(sensitive, "scene stop", "--control", folder / "sensitive")
        slow = start("slow", folder / "slow")
        session(slow, "wait", "--text", "Ready", "--timeout", "50ms", error="timeout")
        assert "Ready" in labels(session(slow, "snapshot"))
        session(slow, "scene stop", "--control", folder / "slow")
        print("Controls, snapshots and fixture actions passed", flush=True)

        def until(read, seconds=60):
            deadline = time.monotonic() + seconds
            while time.monotonic() < deadline:
                result = read()
                if result:
                    return result
                assert host.poll() is None
                if peer:
                    assert peer.poll() is None, "observer stopped"
            raise AssertionError("Condition not observed")

        descriptor = app / "build/overdub/installed/desktop.scene"
        cp = os.pathsep.join(descriptor.read_text().splitlines()[2:])
        code = agent("pair")["code"]

        def observer():
            return subprocess.Popen(["java", "-Djava.awt.headless=true", "-cp", cp, "observer.ObserverKt"],
                                    cwd=app, text=True, stdin=subprocess.PIPE, env=env)

        peer = observer()

        def send(value):
            peer.stdin.write(value + "\n")
            peer.stdin.flush()

        send(code)
        phone = until(lambda: next((s["session"] for s in agent("list")["sessions"]
                                   if s["kind"] == "app" and s.get("rendered")), None))
        assert session(phone, "query active")["value"] is True
        events = session(phone, "events")["events"]
        assert any("IllegalStateException" in e.get("trace", "") for e in events), events
        assert "redact-this-message" not in str(events)
        session(phone, "query missing", error="unsupported")
        session(phone, "press", "--tag", "absent", error="unsupported")
        send("pause")
        until(lambda: session(phone, "status")["lifecycle"] == "hidden")
        assert session(phone, "query active")["value"] is False
        original = source.read_text()
        source.write_text(original + "\nfun invalidSyntax( {\n")
        until(lambda: any(e["type"] == "compile_error" for e in agent("events")["events"]))
        previous = {r["id"] for r in agent("revisions")["revisions"]}
        source.write_text(original.replace("One tap", "Tapped once").replace("0xFFFFF1DD", "0xFFE0F8E8"))
        revision = until(lambda: next((r["id"] for r in agent("revisions")["revisions"]
                                       if r["id"] not in previous), None))
        until(lambda: session(phone, "status").get("installed") == revision)
        state = session(phone, "wait", "--revision", revision, "--phase", "rendered",
                        "--timeout", "100ms", error="timeout")
        assert state.get("rendered") != revision
        assert session(phone, "query active")["value"] is False
        send("resume")
        session(phone, "wait", "--revision", revision, "--phase", "rendered", "--timeout", "10s")
        fresh = start("startup", folder / "fresh", revision=revision)
        startup = labels(session(fresh, "snapshot"))
        assert "Tapped once" in startup
        assert "Welcome: Tapped once" in startup, startup
        assert session(fresh, "query paper")["value"] & 0xFFFFFFFF == 0xFFE0F8E8
        session(fresh, "scene apply", "--revision", base, "--control", folder / "fresh")
        restored = session(fresh, "query paper")["value"] & 0xFFFFFFFF
        assert restored == 0xFFFFF1DD, hex(restored)
        session(fresh, "scene stop", "--control", folder / "fresh")
        session(a, "scene apply", "--revision", revision, "--control", three)
        image = session(a, "snapshot", "--png", folder / "updated.png")
        assert image["revision"] == revision and "Tapped once" in labels(image)
        assert session(b, "status")["rendered"] == base
        assert "Not a single tap" in labels(session(b, "snapshot"))
        assert session(a, "events")["cursor"] >= 3
        assert session(phone, "events")["cursor"] >= 3
        session(a, "scene stop", "--control", three)
        session(b, "scene stop", "--control", two)

        def save(text):
            known = {r["id"] for r in agent("revisions")["revisions"]}
            source.write_text(text)
            return until(lambda: next((r["id"] for r in agent("revisions")["revisions"]
                                       if r["id"] not in known), None))

        good = source.read_text()
        broken = save(good.replace('"1".toInt()', '"x".toInt()'))
        until(lambda: session(phone, "status").get("refused") == broken)
        assert session(phone, "status")["installed"] == revision, "the version before it goes on"
        events = session(phone, "events")["events"]
        assert any("NumberFormatException" in e.get("trace", "") for e in events), events
        repaired = save(good.replace("Tapped once", "Tapped one time"))
        until(lambda: session(phone, "status").get("rendered") == repaired)
        assert session(phone, "status").get("refused") is None
        session(phone, "revoke")
        session(phone, "status", error="no_session")
        assert not agent("list")["sessions"]
        peer.kill()
        peer.wait()

        # Without pairing, the history of the host still says what became of each update.
        cursor = agent("events")["cursor"]
        peer = observer()
        send("")

        def outcome(of):
            return until(lambda: next((e for e in agent("events", "--after", str(cursor))["events"]
                                       if e.get("revision") == of
                                       and e["type"] in ("shown", "refused", "crashed")), None))

        assert outcome(repaired)["type"] == "shown"
        # An exception and an error, which hot reload treats in different ways.
        for throws in ("error", "TODO"):
            crash = outcome(save(good.replace('"Not a single tap"', f'{throws}("redact-this-message")')))
            assert crash["type"] == "crashed" and crash["restored"] is True, crash
            assert "in /greeting" in crash["reason"], crash
            assert "redact-this-message" not in crash["reason"], crash
        moved = good.replace("first place", "second place")
        told = outcome(save(moved))
        assert told["type"] == "shown" and "already used place," in told["notes"], told
        told = outcome(save(moved.replace("Tapped once", "Tapped again")))
        assert told["type"] == "shown" and "notes" not in told, told
        assert not agent("list")["sessions"]
        if os.environ.get("OVERDUB_AGENT_EVIDENCE"):
            for name in ("initial.png", "updated.png"):
                shutil.copyfile(folder / name, Path(os.environ["OVERDUB_AGENT_EVIDENCE"]) / name)
        print("Paired peer, paused frames, independent revisions and teardown passed", flush=True)
    finally:
        if peer:
            peer.kill()
            peer.wait()
        if os.name == "nt" and host.poll() is None:
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(host.pid)], check=False)
        else:
            host.terminate()
        host.wait(timeout=20)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=WORK) as tmp:
        check(Path(tmp))
