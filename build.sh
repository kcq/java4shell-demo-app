#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
IMAGE=${IMAGE:-java4shell-demo}
docker build -t "$IMAGE" "$ROOT"
docker tag "$IMAGE" mintoolkit/java4shell-demo-app:latest
