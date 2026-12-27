#!/usr/bin/env python3
"""Publish the two GitHub release ZIPs as named OCI layers and tag the tested server."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile


def digest(ref):
    result = subprocess.run(["crane", "digest", ref], text=True, capture_output=True)
    if result.returncode == 0:
        return result.stdout.strip()
    if "MANIFEST_UNKNOWN:" in result.stderr or "NAME_UNKNOWN:" in result.stderr:
        return None
    raise SystemExit(result.stderr)


def publish(ref, expected, command):
    # A retry may finish a partial release, but it must never move a published version.
    existing = digest(ref)
    if existing is None:
        subprocess.run(["crane", *command], check=True)
        existing = digest(ref)
    if existing != expected:
        raise SystemExit(f"{ref} has digest {existing}, expected {expected}")
    print(f"{ref} verified at {expected}")


def layout(directory, archives, source, version, revision):
    """OCI 1.1 artifact with the original ZIP bytes, no filesystem tar or executable image."""
    blobs = directory / "blobs" / "sha256"
    blobs.mkdir(parents=True)

    def blob(data, media_type):
        checksum = hashlib.sha256(data).hexdigest()
        (blobs / checksum).write_bytes(data)
        return {"mediaType": media_type, "digest": "sha256:" + checksum, "size": len(data)}

    layers = []
    for kind in ("cli", "maven"):
        archive = archives / f"overdub-{kind}-{version}.zip"
        layer = blob(archive.read_bytes(), "application/zip")
        layer["annotations"] = {"org.opencontainers.image.title": archive.name}
        layers.append(layer)

    manifest = {
        "schemaVersion": 2,
        "mediaType": "application/vnd.oci.image.manifest.v1+json",
        "artifactType": "application/vnd.overdub.release.v1",
        "config": blob(b"{}", "application/vnd.oci.empty.v1+json"),
        "layers": layers,
        "annotations": {
            "org.opencontainers.image.source": source,
            "org.opencontainers.image.revision": revision,
            "org.opencontainers.image.version": version,
            "org.opencontainers.image.licenses": "Apache-2.0",
            "org.opencontainers.image.description": "Overdub CLI and Maven repository",
        },
    }
    entry = blob(json.dumps(manifest, sort_keys=True).encode(), manifest["mediaType"])
    (directory / "index.json").write_text(json.dumps({"schemaVersion": 2, "manifests": [entry]}))
    (directory / "oci-layout").write_text('{"imageLayoutVersion":"1.0.0"}')
    return entry["digest"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archives", type=Path)
    parser.add_argument("repository", help="GitHub owner/repository")
    parser.add_argument("tag", help="Git tag, e.g. v1.2.3-beta.1")
    parser.add_argument("revision", help="commit used by server.yml")
    parser.add_argument("--registry", default="ghcr.io")
    args = parser.parse_args()
    if not re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+(?:-[a-zA-Z0-9_.-]+)?", args.tag):
        parser.error("Expected vMAJOR.MINOR.PATCH with an optional prerelease suffix")
    if not re.fullmatch(r"[a-f0-9]{40}", args.revision):
        parser.error("Expected the full Git commit hash")

    version = args.tag[1:]
    repo = f"{args.registry}/{args.repository.lower()}"
    ref = f"{repo}:{version}"
    with tempfile.TemporaryDirectory() as work:
        expected = layout(Path(work), args.archives, f"https://github.com/{args.repository}",
                          version, args.revision)
        publish(ref, expected, ["push", work, ref])

    # The server workflow already tested the two architectures and pushed their manifest list.
    server = repo + "-server"
    tested = digest(f"{server}:sha-{args.revision}")
    if tested:
        publish(f"{server}:{version}", tested, ["tag", f"{server}@{tested}", version])
    else:
        print(f"::warning::No server image for {args.revision}. Skipping the server tag.")


if __name__ == "__main__":
    main()
