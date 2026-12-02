#!/bin/sh
set -eu

cd "$(dirname "$0")"
output="${1:-dsh-droidspacesd-arm64}"
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o "$output" .
