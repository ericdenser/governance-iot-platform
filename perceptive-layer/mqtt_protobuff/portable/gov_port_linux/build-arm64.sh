#!/bin/sh
# Builds gov-linux for Linux ARM64 inside a Debian container; the host only needs Docker.
# Output: build_arm64/gov-linux (the file registered on the platform as provisioning firmware).
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)

docker run --rm -v "$ROOT":/src -w /src/portable/gov_port_linux debian:bookworm sh -c "
    set -e
    dpkg --add-architecture arm64
    apt-get update -qq
    apt-get install -y -qq --no-install-recommends make g++-aarch64-linux-gnu \
        libmosquitto-dev:arm64 libcurl4-openssl-dev:arm64 libcjson-dev:arm64 >/dev/null
    make CC=aarch64-linux-gnu-gcc CXX=aarch64-linux-gnu-g++ OUT=build_arm64
    aarch64-linux-gnu-strip build_arm64/gov-linux
    chown -R $(id -u):$(id -g) build_arm64
"
ls -l "$HERE/build_arm64/gov-linux"
