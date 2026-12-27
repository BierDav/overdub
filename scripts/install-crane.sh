#!/usr/bin/env bash
# Pin the Linux x86_64 binary used in both release tests and publication.
set -euo pipefail

mkdir -p "$RUNNER_TEMP/overdub-bin"
cd "$RUNNER_TEMP/overdub-bin"
curl --fail --silent --show-error --location --retry 3 \
    https://github.com/google/go-containerregistry/releases/download/v0.22.1/go-containerregistry_Linux_x86_64.tar.gz \
    --output crane.tar.gz
echo '0ab7a1d6932a213aed964ce97666c3077fe691c8606413674a8b3e0b9ec4cda0  crane.tar.gz' | sha256sum --check
tar -xzf crane.tar.gz crane
echo "$PWD" >> "$GITHUB_PATH"
