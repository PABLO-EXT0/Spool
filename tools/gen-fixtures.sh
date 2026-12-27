#!/usr/bin/env bash
set -euo pipefail

# Generate a disposable synthetic video library for Spool development and tests.
# Uses ffmpeg testsrc/sine generators — never touches any personal media.

OUT_DIR="/tmp/spool-fixtures"
COUNT=12

while [[ $# -gt 0 ]]; do
  case "$1" in
    --count)
      COUNT="$2"
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [OUTPUT_DIR] [--count N]"
      exit 0
      ;;
    *)
      OUT_DIR="$1"
      shift
      ;;
  esac
done

command -v ffmpeg >/dev/null 2>&1 || { echo "Error: ffmpeg is required" >&2; exit 1; }

mkdir -p "$OUT_DIR/Trips/Japan" "$OUT_DIR/Camera2025" "$OUT_DIR/ExternalSSD/Concerts"

echo "Generating synthetic base clips in $OUT_DIR..."

# 1. Standard MP4 (H.264 + AAC) — direct play compatible
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i testsrc=duration=4:size=640x360:rate=30 \
  -f lavfi -i sine=frequency=440:duration=4 \
  -c:v libx264 -pix_fmt yuv420p -preset ultrafast -crf 28 \
  -c:a aac -b:a 96k -movflags +faststart \
  "$OUT_DIR/Trips/Japan/kyoto_walk.mp4"

# 2. Second MP4 (portrait/phone-like resolution)
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i smptebars=duration=3:size=360x640:rate=30 \
  -f lavfi -i sine=frequency=523:duration=3 \
  -c:v libx264 -pix_fmt yuv420p -preset ultrafast -crf 28 \
  -c:a aac -b:a 96k -movflags +faststart \
  "$OUT_DIR/Camera2025/clip_001.mp4"

# 3. MKV (H.264 + FLAC) — exercises lightweight remux (needs_remux=true)
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i testsrc2=duration=4:size=640x360:rate=24 \
  -f lavfi -i sine=frequency=330:duration=4 \
  -c:v libx264 -pix_fmt yuv420p -preset ultrafast -crf 28 \
  -c:a flac \
  "$OUT_DIR/ExternalSSD/Concerts/live_session.mkv"

# 4. AVI (MPEG4 + MP3) — exercises container remux (needs_remux=true)
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i mptestsrc=duration=3:size=320x240:rate=25 \
  -f lavfi -i sine=frequency=262:duration=3 \
  -c:v mpeg4 -q:v 8 \
  -c:a libmp3lame -b:a 96k \
  "$OUT_DIR/ExternalSSD/Concerts/archive_tape.avi"

# 5. Optional HEVC MP4 if libx265 is compiled in
if ffmpeg -hide_banner -encoders 2>/dev/null | grep -q "libx265"; then
  ffmpeg -hide_banner -loglevel error -y \
    -f lavfi -i testsrc=duration=3:size=640x360:rate=30 \
    -f lavfi -i sine=frequency=659:duration=3 \
    -c:v libx265 -pix_fmt yuv420p -preset ultrafast -crf 30 -tag:v hvc1 \
    -c:a aac -b:a 96k -movflags +faststart \
    "$OUT_DIR/Trips/Japan/hevc_sample.mp4"
fi

# Populate additional items up to --count using lightweight hardlinks/copies
BASE_FILES=(
  "$OUT_DIR/Trips/Japan/kyoto_walk.mp4"
  "$OUT_DIR/Camera2025/clip_001.mp4"
  "$OUT_DIR/ExternalSSD/Concerts/live_session.mkv"
  "$OUT_DIR/ExternalSSD/Concerts/archive_tape.avi"
)
EXISTING=$(find "$OUT_DIR" -type f | wc -l)
IDX=1
while [[ "$EXISTING" -lt "$COUNT" ]]; do
  SRC="${BASE_FILES[$((IDX % ${#BASE_FILES[@]}))]}"
  EXT="${SRC##*.}"
  case $((IDX % 3)) in
    0) DEST="$OUT_DIR/Trips/Japan/trip_$(printf '%04d' "$IDX").$EXT" ;;
    1) DEST="$OUT_DIR/Camera2025/cam_$(printf '%04d' "$IDX").$EXT" ;;
    2) DEST="$OUT_DIR/ExternalSSD/Concerts/ext_$(printf '%04d' "$IDX").$EXT" ;;
  esac
  if [[ ! -e "$DEST" ]]; then
    ln "$SRC" "$DEST" 2>/dev/null || cp "$SRC" "$DEST"
    EXISTING=$((EXISTING + 1))
  fi
  IDX=$((IDX + 1))
done

TOTAL=$(find "$OUT_DIR" -type f | wc -l)
echo "Generated $TOTAL synthetic fixture videos in $OUT_DIR"
