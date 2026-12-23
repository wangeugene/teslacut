#!/usr/bin/env bash
# Build a tiny TeslaCam tree for a local dry run. Requires ffmpeg.
set -euo pipefail

root="${1:-sample-teslacam}"
rm -rf "$root"
mkdir -p "$root/SavedClips/2026-03-25_14-20-38" \
  "$root/SavedClips/2026-03-25_14-21-00" \
  "$root/SentryClips/2026-03-25_16-02-11" \
  "$root/RecentClips"

make_clip() {
  local output="$1"
  local color="$2"
  ffmpeg -hide_banner -loglevel error -y \
    -f lavfi -i "color=c=${color}:s=640x480:d=40:r=15" \
    -c:v libx264 -pix_fmt yuv420p "$output"
}

event="$root/SavedClips/2026-03-25_14-20-38"
cat > "$event/event.json" <<'EOF'
{"timestamp":"2026-03-25T14:19:52","city":"Sample City","reason":"user_interaction_honk","camera":"0"}
EOF
make_clip "$event/2026-03-25_14-19-26-front.mp4" red
make_clip "$event/2026-03-25_14-19-26-back.mp4" blue

# Event sits on a one-minute boundary so the 10-second window joins two front clips.
event="$root/SavedClips/2026-03-25_14-21-00"
cat > "$event/event.json" <<'EOF'
{"timestamp":"2026-03-25T14:20:24","city":"Sample City","reason":"user_interaction_honk","camera":"0"}
EOF
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i "color=c=red:s=640x480:d=60:r=15" \
  -c:v libx264 -pix_fmt yuv420p "$event/2026-03-25_14-19-26-front.mp4"
ffmpeg -hide_banner -loglevel error -y \
  -f lavfi -i "color=c=green:s=640x480:d=60:r=15" \
  -c:v libx264 -pix_fmt yuv420p "$event/2026-03-25_14-20-26-front.mp4"

event="$root/SentryClips/2026-03-25_16-02-11"
cat > "$event/event.json" <<'EOF'
{"timestamp":"2026-03-25T16:01:40","city":"Sample City","reason":"sentry_aware_object_detection","camera":"0"}
EOF
make_clip "$event/2026-03-25_16-01-26-front.mp4" green
make_clip "$event/2026-03-25_16-01-46-front.mp4" yellow

make_clip "$root/RecentClips/2026-03-25_18-00-00-front.mp4" black

echo "Sample TeslaCam folder written to $root"
