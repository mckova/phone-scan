#!/bin/sh
# Refresh the vendored copy of space-scan's shared Kotlin core (bundle format, uploader, audio writer).
# Usage: tools/sync-core.sh /path/to/space-scan
set -e
SRC="${1:?path to the space-scan checkout}/android/core/src/main"
DST="$(dirname "$0")/../android/spacescan-core/src/main"
rm -rf "$DST" && mkdir -p "$DST" && cp -r "$SRC/." "$DST/"
( cd "$1" && git rev-parse --short HEAD 2>/dev/null ) > "$(dirname "$0")/../android/spacescan-core/UPSTREAM_COMMIT" || true
echo "synced from $SRC"
