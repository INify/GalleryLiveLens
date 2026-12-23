#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERSION="${1:-v1.0.0}"
APK_PATH="$ROOT_DIR/app/build/outputs/apk/release/app-release.apk"
DIST_DIR="$ROOT_DIR/dist"
STAGE_DIR="$DIST_DIR/ksu_stage"
OUT_ZIP="$DIST_DIR/GalleryLiveLens-${VERSION}-ksu.zip"

if [ ! -f "$APK_PATH" ]; then
    echo "Release APK not found at $APK_PATH"
    echo "Run './gradlew assembleRelease' first."
    exit 1
fi

rm -rf "$STAGE_DIR" "$OUT_ZIP"
mkdir -p "$STAGE_DIR"

cp "$ROOT_DIR/ksu-module/"* "$STAGE_DIR/"
cp "$APK_PATH" "$STAGE_DIR/GalleryLiveLens.apk"

chmod 755 "$STAGE_DIR/customize.sh" \
          "$STAGE_DIR/service.sh" \
          "$STAGE_DIR/gallery_livelens_on_event.sh" \
          "$STAGE_DIR/action.sh" \
          "$STAGE_DIR/uninstall.sh"

(cd "$STAGE_DIR" && zip -r -9 "$OUT_ZIP" .) >/dev/null
rm -rf "$STAGE_DIR"

echo "Built all-in-one KSU module: $OUT_ZIP ($(du -h "$OUT_ZIP" | awk '{print $1}'))"
