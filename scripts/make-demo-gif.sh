#!/usr/bin/env bash
# Turn a phone screen recording into a compact README GIF.
# Usage: ./scripts/make-demo-gif.sh <input.mp4> [output.gif] [max_seconds] [width] [fps]
set -euo pipefail

IN="${1:?usage: make-demo-gif.sh <input.mp4> [output.gif] [max_seconds] [width] [fps]}"
OUT="${2:-docs/assets/demo.gif}"
MAX_SECONDS="${3:-15}"
WIDTH="${4:-600}"
FPS="${5:-12}"

if ! command -v ffmpeg >/dev/null 2>&1; then
  echo "ffmpeg is required. Install it (brew install ffmpeg / winget install ffmpeg / apt install ffmpeg) and retry." >&2
  exit 1
fi

mkdir -p "$(dirname "$OUT")"
PALETTE="${TMPDIR:-/tmp}/skyagent-pal-$$.png"
trap 'rm -f "$PALETTE"' EXIT

# 1) build an optimal 128-colour palette from the trimmed clip
ffmpeg -hide_banner -loglevel error -y -t "$MAX_SECONDS" -i "$IN" \
  -vf "fps=${FPS},scale=${WIDTH}:-2:flags=lanczos,palettegen=max_colors=128:stats_mode=diff" \
  "$PALETTE"

# 2) encode the GIF using that palette
ffmpeg -hide_banner -loglevel error -y -t "$MAX_SECONDS" -i "$IN" -i "$PALETTE" \
  -lavfi "fps=${FPS},scale=${WIDTH}:-2:flags=lanczos[x];[x][1:v]paletteuse=dither=bayer:bayer_scale=4:diff_mode=rectangle" \
  -loop 0 "$OUT"

SIZE=$(wc -c < "$OUT")
echo "Wrote $OUT ($SIZE bytes)"
if [ "$SIZE" -gt 5000000 ]; then
  echo "Warning: over 5 MB — retry with a smaller width/fps or a shorter clip, e.g. './scripts/make-demo-gif.sh \"$IN\" \"$OUT\" 10 480 10'." >&2
fi
