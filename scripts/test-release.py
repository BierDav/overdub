#!/usr/bin/env python3
"""Exercise the publishers without GitHub or Maven Central credentials."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent


class ReleaseTest(unittest.TestCase):
    def test_only_stable_versions_can_reach_central(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            # Fake the published-version lookup. Never contact Central, even on a regression.
            curl = folder / "curl"
            curl.write_text("""#!/bin/sh
while [ "$#" -gt 0 ]; do
    if [ "$1" = "--output" ]; then
        echo '{"published":true}' > "$2"
        exit 0
    fi
    shift
done
exit 1
""")
            curl.chmod(0o755)
            for version in ("1.2.3", "0.1.0-beta.5", "1.2.3-rc.1", "2.0.0-SNAPSHOT"):
                with self.subTest(version=version):
                    archive = folder / f"overdub-maven-{version}.zip"
                    with ZipFile(archive, "w") as z:
                        z.writestr("a/maven-metadata.xml", b"")
                        z.writestr("a/release.pom", b"")
                    result = subprocess.run(
                        ["bash", HERE / "publish-to-central.sh", archive],
                        env={
                            "PATH": f"{work}:{os.environ['PATH']}",
                            "MAVEN_CENTRAL_USERNAME": "test",
                            "MAVEN_CENTRAL_PASSWORD": "test",
                        },
                        capture_output=True,
                        text=True,
                    )
                    if version == "1.2.3":
                        self.assertEqual(0, result.returncode, result.stderr)
                        self.assertIn("already", result.stdout)
                    else:
                        self.assertNotEqual(0, result.returncode)
                        self.assertIn("stable", result.stderr)

    def test_registry_preserves_the_release_and_refuses_a_replacement(self):
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            registry = subprocess.Popen(
                ["crane", "registry", "serve", "--address", "127.0.0.1:0"],
                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True,
            )
            self.addCleanup(registry.stderr.close)
            self.addCleanup(registry.wait, timeout=10)
            self.addCleanup(registry.terminate)
            port = int(registry.stderr.readline().split()[-1])
            host = f"127.0.0.1:{port}"
            repo = f"{host}/example/overdub"
            sha = "a" * 40
            version = "1.2.3-beta.1"
            image = f"{repo}:{version}"
            names = [f"overdub-{kind}-{version}.zip" for kind in ("cli", "maven")]
            for name in names:
                with ZipFile(folder / name, "w") as z:
                    z.writestr("example", name)
            (folder / "unrelated.zip").write_bytes(b"ignore me")
            command = ["python3", HERE / "publish-to-ghcr.py", folder, "Example/overdub",
                       f"v{version}", sha, "--registry", host]
            result = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            manifest = json.loads(subprocess.check_output(["crane", "manifest", image]))
            self.assertEqual(sha, manifest["annotations"]["org.opencontainers.image.revision"])
            self.assertEqual(names, [layer["annotations"]["org.opencontainers.image.title"]
                                     for layer in manifest["layers"]])
            for name, layer in zip(names, manifest["layers"]):
                payload = subprocess.check_output(["crane", "blob", repo + "@" + layer["digest"]])
                self.assertEqual((folder / name).read_bytes(), payload)
            # A rerun after the server CI has completed can add the server tag.
            server = repo + "-server"
            subprocess.run(["crane", "copy", image, f"{server}:sha-{sha}"], check=True)
            subprocess.run(command, check=True)
            before = subprocess.check_output(["crane", "digest", image])
            self.assertEqual(before, subprocess.check_output(["crane", "digest", f"{server}:{version}"]))
            with ZipFile(folder / names[0], "w") as z:
                z.writestr("example", b"replacement")
            self.assertNotEqual(0, subprocess.run(command, capture_output=True).returncode)
            self.assertEqual(before, subprocess.check_output(["crane", "digest", image]))


if __name__ == "__main__":
    unittest.main()
