#!/usr/bin/env bash
# screens_diff.sh [BASE] — show how the app's screens changed since BASE (a commit; default HEAD).
#
# Draws every screen with the CURRENT code (ScreensTest, Roborazzi) and compares it with the screenshots committed at
# BASE. Writes old | diff | new images for each changed screen and an HTML report, then opens the report if it can.
#
#   ./screens_diff.sh            uncommitted UI changes (before recordRoborazziDebug)
#   ./screens_diff.sh HEAD~1     what the last commit changed (after it was recorded and committed)
#   ./screens_diff.sh 21c9562    everything since that commit
#
# The screenshots in src/test/screenshots are put back exactly as they were (also on Ctrl-C), committed or not; git's
# index is never touched. To compare two older commits, check out the newer one first.
set -euo pipefail
cd "$(dirname "$0")"
BASE=${1:-HEAD}
SHOTS=app/src/test/screenshots
OUT=app/build/outputs/roborazzi
REPORT=app/build/reports/roborazzi/debug/index.html

git rev-parse --verify -q "$BASE^{commit}" >/dev/null || { echo "not a commit: $BASE" >&2; exit 1; }

BACKUP=$(mktemp -d)
cp -a "$SHOTS/." "$BACKUP/"
restore() { rm -f "$SHOTS"/*.png; cp -a "$BACKUP/." "$SHOTS/"; rm -rf "$BACKUP"; }
trap restore EXIT

# The reference images: exactly BASE's (screens added since BASE then show up as new).
rm -f "$SHOTS"/*.png
if git cat-file -e "$BASE:android/$SHOTS" 2>/dev/null; then
  git restore --source="$BASE" --worktree -- "$SHOTS"
fi

# Only the images: Roborazzi copies the report's assets/ (styles, script) once and rewrites just index.html after that.
rm -rf "$OUT"
./gradlew -q :app:compareRoborazziDebug

echo "Changed since $BASE:"
changed=$(find "$OUT" -name '*_compare.png' 2>/dev/null | sort)
if [ -z "$changed" ]; then echo "  nothing"; else echo "$changed" | sed 's|.*/|  |; s|_compare.png||'; fi
echo "Images (old | diff | new): $PWD/$OUT"
echo "Report: $PWD/$REPORT"
if [ -n "$changed" ] && [ -f "$REPORT" ]; then
  if command -v xdg-open >/dev/null; then xdg-open "$REPORT" || true
  elif command -v open >/dev/null; then open "$REPORT" || true
  fi
fi
