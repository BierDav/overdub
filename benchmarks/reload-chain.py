#!/usr/bin/env python3
"""Measure save to update.ovd in a continuous JVM build. Run from a clean checkout."""
import argparse
import os
import subprocess
import tempfile
import time
from pathlib import Path

from run import ROOT, shop

MODULES = {"ds": 389, "ui": 278, "app": 111}


def generate(root):
    build = ROOT.parent.as_posix()
    settings = (ROOT / "settings.gradle.kts").read_text().replace('".."', f'"{build}"')
    (root / "settings.gradle.kts").write_text(settings + '\ninclude(":ds", ":ui", ":app")\n')
    (root / "gradle.properties").write_text(
        "org.gradle.jvmargs=-Xmx4g\nkotlin.daemon.jvmargs=-Xmx5g\n"
        "org.gradle.workers.max=2\norg.gradle.configuration-cache=true\n"
        "kotlin.jvm.enableIncrementalCompilationOfCommonSources=true\n"
    )
    previous = None
    files = []
    for module, count in MODULES.items():
        src = root / module / "src/commonMain/kotlin"
        src.mkdir(parents=True)
        dependency = f'api(project(":{previous}"))' if previous else ""
        app = 'overdub { release = "chain" }' if module == "app" else ""
        (root / module / "build.gradle.kts").write_text(f"""
plugins {{
    kotlin("multiplatform") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
    id("at.quickme.overdub")
}}
{app}
kotlin {{
    jvm()
    sourceSets.commonMain.dependencies {{
        api("org.jetbrains.compose.material3:material3:1.13.0")
        api("org.jetbrains.compose.foundation:foundation:1.13.0")
        {dependency}
    }}
}}
""")
        for i in range(count):
            (src / f"Shop{i}.kt").write_text(shop(f"Shop{i}").replace("package app", f"package {module}"))
        call = f"{previous}.Screen()" if previous else ""
        (src / "Screen.kt").write_text(f"package {module}\n@androidx.compose.runtime.Composable fun Screen() {{ Shop0(); {call} }}\n")
        previous = module
        files.append(src / "Shop0.kt")
    return files


def measure(root, full):
    sources = generate(root)
    gradle = [str(ROOT / "gradlew"), "--console=plain"]
    subprocess.run(gradle + [":app:compileKotlinJvm"], cwd=root, check=True)
    update = root / "app/build/overdub/dev/jvm/update.ovd"
    cmd = gradle + ["--continuous", "-Dorg.gradle.continuous.quietperiod=30",
                    "-Poverdub.mode=dev", ":app:overdubUpdateJvm"]
    if full:
        cmd.append("-Poverdub.incremental=false")
    process = subprocess.Popen(cmd, cwd=root, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True)
    try:
        def wait():
            for line in process.stdout:
                print(line, end="", flush=True)
                if "Waiting for changes" in line:
                    return
                if "BUILD FAILED" in line:
                    raise RuntimeError("build failed")
            raise RuntimeError("continuous build stopped")

        wait()
        for module, source in zip(MODULES, sources):
            original = source.read_text()
            for n in range(5):
                load = os.getloadavg()[0]
                start = time.time_ns()
                source.write_text(original.replace("Our products", f"Our products {n}"))
                wait()
                seconds = (update.stat().st_mtime_ns - start) / 1e9
                assert seconds > 0
                print(f"SAVE {module} {seconds:.3f}s load {load:.2f}", flush=True)
    finally:
        process.terminate()
        process.wait()
        # The daemon finishes closing its file watcher after the client exits.
        time.sleep(1)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--full", action="store_true", help="use the original full comparison")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="overdub-chain-") as directory:
        measure(Path(directory), args.full)
