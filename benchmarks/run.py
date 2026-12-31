#!/usr/bin/env python3
"""Measures Overdub on this computer. Needs a JDK, and a Mac for everything native.

    python3 run.py speed            how fast interpreted code is, and what the check costs
    python3 run.py updates          size of typical updates, and time to build and open them
    python3 run.py start            what Updates adds to the start of the app
    python3 run.py reload           from saving a file to the new picture
    python3 run.py builds           what Overdub adds to the time and the size of a build
    python3 run.py iphone --phone <UDID> --identity <name> --profile <file>
                                    speed and updates on a connected iPhone, which has to be
                                    unlocked. Run it in a terminal of the Mac itself: over SSH the
                                    keychain is locked.

--screens sets the size of the app, 185 lines each. --native uses a release build for macOS instead
of the JVM. Every result comes with the load of the computer: with more than one process per core
the times say little.
"""

import argparse
import functools
import http.server
import os
import plistlib
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parent
APP = ROOT / "app"
BUILD = ROOT / "build"
CLI = ROOT.parent / "modules/cli/build/install/overdub/bin/overdub"
IPHONE_APP = "at.quickme.overdub.benchmarks"
ROUNDS = 3
NATIVE = BUILD / "bin/macosArm64/releaseExecutable/benchmarks.kexe"

# One change to the first screen each. "logic" changes a function without a UI, "field" a class.
EDITS = {
    "text": [('"Our products"', '"Our newest products"')],
    "logic": [("(!onlyFavorites || product.isFavorite) &&", "product.cents < 4000 && (!onlyFavorites || product.isFavorite) &&")],
    "field": [
        ("    val isFavorite: Boolean = false,\n", "    val isFavorite: Boolean = false,\n    val stock: Int = 3,\n"),
        ("(listOf(shop1Price(product.cents)) + product.tags)", '(listOf(shop1Price(product.cents), "${product.stock} left") + product.tags)'),
    ],
}


def public_key(file):
    """Makes the keys and returns the public one that signs updates."""
    return output([str(CLI)], "keygen", file).split('listOf("')[1].split('"')[0]


def shop(name: str) -> str:
    text = (ROOT / "src/template/Shop.kt").read_text(encoding="utf-8")
    return re.sub(r"\bshop", name.lower(), text.replace("Shop", name))


def write_app(screens: int, new_screen: bool = False) -> None:
    """Writes only what changes, so that Gradle and the hot reload see single edits."""
    files = {f"Shop{i}.kt": shop(f"Shop{i}") for i in range(1, screens + 1)}
    if new_screen:
        files["News.kt"] = shop("News")
    cases = [f"        {i} -> {name[:-3]}()" for i, name in enumerate(files)]
    files["App.kt"] = "\n".join(
        ["package app", "", "import androidx.compose.runtime.Composable", "", "@Composable",
         "fun App(screen: Int = 0) {", "    when (screen) {", *cases, "    }", "}", ""]
    )
    APP.mkdir(exist_ok=True)
    for old in APP.iterdir():
        if old.name not in files:
            old.unlink()
    for name, text in files.items():
        file = APP / name
        if not file.exists() or file.read_text(encoding="utf-8") != text:
            file.write_text(text, encoding="utf-8")


def edit(name: str) -> None:
    file = APP / "Shop1.kt"
    text = file.read_text(encoding="utf-8")
    for old, new in EDITS[name]:
        assert old in text, old
        text = text.replace(old, new)
    file.write_text(text, encoding="utf-8")


def gradle(*arguments: str) -> float:
    start = time.monotonic()
    done = subprocess.run(["./gradlew", "-q", "--console=plain", *arguments], cwd=ROOT, capture_output=True, text=True)
    if done.returncode:
        sys.exit(done.stdout[-3000:] + done.stderr[-3000:])
    return time.monotonic() - start


def load() -> str:
    return f"load {os.getloadavg()[0]:.1f} on {os.cpu_count()} cores"


def middle(times: list[float]) -> str:
    return f"{statistics.median(times):.2f} ({min(times):.2f} to {max(times):.2f})"


class Target:
    """Where the app runs."""

    def __init__(self, native: bool):
        self.name = "macosArm64" if native else "desktop"
        self.native = native

    @property
    def suffix(self) -> str:
        return self.name[0].upper() + self.name[1:]

    def build(self, *arguments: str) -> float:
        """A store build that later updates belong to."""
        shutil.rmtree(ROOT / "overdub/benchmark", ignore_errors=True)
        link = [f"linkReleaseExecutable{self.suffix}"] if self.native else ["classpath"]
        return gradle(f"compileKotlin{self.suffix}", f"overdubRelease{self.suffix}", *link, *arguments)

    def keep(self, name: str) -> list[str]:
        """Copies the app away from later builds, and returns how to start it."""
        copy = BUILD / "apps" / name
        shutil.rmtree(copy, ignore_errors=True)
        copy.parent.mkdir(parents=True, exist_ok=True)
        if self.native:
            shutil.copy(NATIVE, copy) if not copy.exists() else None
            return [str(copy)]
        shutil.copytree(BUILD / "classes/kotlin/desktop/main", copy)
        classpath = (BUILD / "classpath.txt").read_text()
        return ["java", "-Djava.awt.headless=true", "-cp", f"{copy}{os.pathsep}{classpath}", "MainKt"]

    def update(self, *arguments: str) -> tuple[Path, float]:
        seconds = gradle(f"overdubUpdate{self.suffix}", "-Poverdub.mode=patch", *arguments)
        return BUILD / f"overdub/patch/{self.name}/update.ovd", seconds


def output(command: list[str], *arguments: object) -> str:
    return subprocess.run([*command, *map(str, arguments)], capture_output=True, text=True, check=True).stdout


def speed(target: Target, _: int) -> None:
    write_app(1)
    link = ["linkReleaseExecutableMacosArm64"] if target.native else [f"compileKotlin{target.suffix}", "classpath"]
    seconds = gradle(*link, "-Poverdub.mode=off")
    plain = target.keep("plain")
    print(f"built without Overdub in {seconds:.0f} s, {load()}", flush=True)
    seconds = target.build()
    store = target.keep("store")
    print(f"built with Overdub in {seconds:.0f} s, {load()}", flush=True)
    if target.native:
        for name, command in (("without", plain), ("with", store)):
            stripped = BUILD / "apps/stripped"
            subprocess.run(["strip", "-x", "-o", stripped, command[0]], check=True, capture_output=True)
            print(f"program {name} Overdub: {stripped.stat().st_size / 1e6:.1f} MB, "
                  f"{len(zlib.compress(stripped.read_bytes(), 6)) / 1e6:.1f} MB zipped")
    update, _ = target.update("-Pinterpret=^(work|app)[./]")
    everything = shutil.copy(update, BUILD / "apps/everything.ovd")
    commands = [[*plain, "speed"], [*store, "speed"], [*store, "speed", everything]]
    best: dict[str, list[float]] = {}
    # in turns, so that a busy moment does not hit only one of them
    for _ in range(ROUNDS):
        for i, command in enumerate(commands):
            for line in output(command).splitlines()[1:]:
                name, time_, _ = line.split()
                times = best.setdefault(name, [float("inf")] * len(commands))
                times[i] = min(times[i], float(time_))
    print(f"best time in microseconds, {target.name}, {load()}")
    print(f"{'':14}{'plain':>12}{'store build':>12}{'interpreted':>12}{'factor':>8}")
    for name, (a, b, c) in best.items():
        print(f"{name:14}{a:>12.0f}{b:>12.0f}{c:>12.0f}{c / b:>8.1f}")


def updates(target: Target, screens: int) -> None:
    write_app(screens)
    target.build()
    app = target.keep("store")
    with tempfile.TemporaryDirectory() as folder:
        key = Path(folder, "overdub.key")
        public = public_key(key)
        print(f"{target.name}, {screens} screens; build in s, the others in ms, each start in a new process")
        for name in [*EDITS, "new screen", "whole app"]:
            write_app(screens, new_screen=name == "new screen")
            if name in EDITS:
                edit(name)
            update, seconds = target.update(*["-Pinterpret=^app[./]"] if name == "whole app" else [])
            data = update.read_bytes()
            site = Path(folder, name.replace(" ", "-"))
            published = output([str(CLI)], "publish", update, "--key", key, "--to", site).split()[0]
            opened = [re.findall(r"(?:verify|parse|install) ([\d.]+)", output(app, "open", published, public)) for _ in range(9)]
            verify, parse, install = ([float(x[i]) for x in opened] for i in range(3))
            functions = re.search(r"functions in patch (\d+)", (update.parent / "report.txt").read_text())
            print(f"{name:11} {len(data):7} bytes, {len(zlib.compress(data, 9)):6} zipped, {functions[1]:>5} functions, "
                  f"build {seconds:5.1f}, verify {middle(verify)}, parse {middle(parse)}, install {middle(install)}, {load()}", flush=True)
    write_app(screens)


class QuietServer(http.server.SimpleHTTPRequestHandler):
    def log_message(self, *_: object) -> None:
        pass


def start(target: Target, screens: int) -> None:
    write_app(screens)
    target.build()
    app = target.keep("store")
    edit("text")
    update, _ = target.update()
    write_app(screens)
    files = BUILD / "files"

    def measure(what: str, *arguments: object, times: int = 9, fresh: bool = False) -> None:
        found = []
        for _ in range(times):
            if fresh:
                shutil.rmtree(files, ignore_errors=True)
            line = subprocess.run([*app, *map(str, arguments)], cwd=ROOT, capture_output=True, text=True, check=True).stdout
            found.append(float(re.search(r"([\d.]+) ms", line)[1]))
        print(f"  {what:36}{middle(found)}", flush=True)

    with tempfile.TemporaryDirectory() as folder:
        key, site = Path(folder, "overdub.key"), Path(folder, "site")
        public = public_key(key)
        output([str(CLI)], "publish", update, "--key", key, "--to", site)
        handler = functools.partial(QuietServer, directory=site)
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        address = f"http://127.0.0.1:{server.server_port}"
        print(f"{target.name}, {screens} screens, {update.stat().st_size} bytes; ms, each start in a new process, {load()}")
        measure("Updates.start without an update", "start", public, fresh=True)
        measure("Updates.download from this computer", "download", public, address, fresh=True)
        measure("Updates.start with the update", "start", public)
        server.shutdown()
    shutil.rmtree(files, ignore_errors=True)


def reload(target: Target, screens: int) -> None:
    write_app(screens)
    target.build()
    lines: list[tuple[float, str]] = []
    news = threading.Condition()

    def listen(process: subprocess.Popen) -> None:
        for line in process.stdout:
            with news:
                lines.append((time.time(), line.strip()))
                news.notify_all()

    def wait(text: str, since: int, seconds: float = 180) -> tuple[float, str]:
        end = time.time() + seconds
        with news:
            while time.time() < end:
                for found in lines[since:]:
                    if text in found[1]:
                        return found
                news.wait(1)
        sys.exit(f"no '{text}' in:\n" + "\n".join(x[1] for x in lines[-30:]))

    app = target.keep("store")
    processes = []
    for command in ([*app, "watch"], [str(CLI), "dev", "--verbose", "--target", target.name]):
        processes.append(subprocess.Popen(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True))
        threading.Thread(target=listen, args=(processes[-1],), daemon=True).start()
    try:
        wait("Waiting for changes to input files", 0)
        wait("frame", 0)
        time.sleep(2)
        file = APP / "Shop1.kt"
        all_times: list[list[float]] = []
        for i in range(9):
            since, saved = len(lines), time.time()
            file.write_text(shop("Shop1").replace('"Our products"', f'"Products {i}"'), encoding="utf-8")
            frame = float(wait("frame", since)[1].split()[1]) / 1000
            noticed, written = wait("Change detected", since)[0], wait(f"{target.name}: ", since)[0]
            ready = wait("Waiting for changes to input files", since)[0]
            all_times.append([frame - saved, noticed - saved, written - noticed, frame - written, ready - frame])
            time.sleep(0.5)
        print(f"{target.name}, {screens} screens, {load()}; seconds, the first change was {all_times[0][0]:.2f}")
        for name, times in zip(("save to picture", "- noticed", "- update written", "- on the screen", "then busy for"), zip(*all_times[1:])):
            print(f"  {name:18}{middle(list(times))}")
    finally:
        for process in processes:
            process.terminate()
        write_app(screens)


def builds(target: Target, screens: int) -> None:
    write_app(screens)
    task = f"compileKotlin{target.suffix}"
    print(f"{target.name}, {screens} screens; seconds to compile everything")
    for mode in ("off", "host"):
        gradle(task, f"-Poverdub.mode={mode}")
        times = [gradle(task, "--rerun", f"-Poverdub.mode={mode}") for _ in range(4)]
        size = ""
        if not target.native:
            files = [x for x in (BUILD / "classes/kotlin/desktop/main").rglob("*") if x.is_file()]
            size = f", {sum(len(zlib.compress(x.read_bytes(), 9)) for x in files) // 1024} KB of zipped classes"
        print(f"  {mode:5}{middle(times)}{size}, {load()}")


def iphone(arguments: argparse.Namespace) -> None:
    target = Target(native=True)
    target.name = "iosArm64"
    write_app(1)
    target.build()
    app = BUILD / "Benchmarks.app"
    shutil.rmtree(app, ignore_errors=True)
    app.mkdir(parents=True)
    shutil.copy(ROOT / "src/iosMain/app/Info.plist", app)
    shutil.copy(BUILD / "bin/iosArm64/releaseExecutable/benchmarks.kexe", app / "Benchmarks")
    shutil.copy(arguments.profile, app / "embedded.mobileprovision")
    names = [*EDITS, "everything"]
    with tempfile.TemporaryDirectory() as folder:
        key = Path(folder, "overdub.key")
        public = public_key(key)
        for name in names:
            write_app(1)
            if name in EDITS:
                edit(name)
            update, _ = target.update(*["-Pinterpret=^(work|app)[./]"] if name == "everything" else [])
            shutil.copy(update, app / f"{name}.ovd")
            site = Path(folder, name)
            published = output([str(CLI)], "publish", update, "--key", key, "--to", site).split()[0]
            shutil.copy(published, app / f"{name}.signed.ovd")
    write_app(1)

    plist = plistlib.loads(subprocess.run(["security", "cms", "-D", "-i", arguments.profile], capture_output=True, check=True).stdout)
    entitlements = plist["Entitlements"]
    entitlements["application-identifier"] = f"{entitlements['com.apple.developer.team-identifier']}.{IPHONE_APP}"
    file = BUILD / "entitlements.plist"
    file.write_bytes(plistlib.dumps(entitlements))
    subprocess.run(["codesign", "--force", "--sign", arguments.identity, "--entitlements", file, app], check=True)

    device = ["xcrun", "devicectl", "device"]
    subprocess.run([*device, "install", "app", "--device", arguments.phone, app], check=True)

    def launch(*command: str) -> list[str]:
        """The app says "done" but does not end, so this stops it."""
        process = subprocess.Popen(
            [*device, "process", "launch", "--console", "--terminate-existing", "--device", arguments.phone, IPHONE_APP, *command],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        lines = []
        for line in process.stdout:
            if line.strip() == "done":
                break
            lines.append(line.rstrip())
        process.terminate()
        return lines

    print("\n".join([*launch("speed"), *launch("speed", "everything.ovd")]))
    for name in names:
        for _ in range(5):
            print(name, *[x for x in launch("open", f"{name}.signed.ovd", public) if x.startswith("open")])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("what", choices=["speed", "updates", "start", "reload", "builds", "iphone"])
    parser.add_argument("--screens", type=int, default=1)
    parser.add_argument("--native", action="store_true")
    for name in ("phone", "identity", "profile"):
        parser.add_argument(f"--{name}")
    arguments = parser.parse_args()
    subprocess.run(["./gradlew", "-q", ":overdub-cli:installDist"], cwd=ROOT.parent, check=True)
    if arguments.what == "iphone":
        return iphone(arguments)
    globals()[arguments.what](Target(arguments.native), arguments.screens)


if __name__ == "__main__":
    main()
