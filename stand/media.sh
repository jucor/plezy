#!/bin/bash
# The film: Blender's Sintel trailer (CC BY 3.0) looped to about 10 minutes, with French and Spanish subtitle files. Usage: media.sh <dir>
set -euo pipefail
d="$1/Sintel (2010)"; mkdir -p "$d"
curl -fsSL -A 'Mozilla/5.0' -o "$1/../trailer.mp4" https://download.blender.org/durian/trailer/sintel_trailer-720p.mp4
ffmpeg -hide_banner -loglevel error -y -stream_loop 11 -i "$1/../trailer.mp4" -map 0:v -map 0:a -c copy -metadata:s:a:0 language=eng "$d/Sintel (2010).mkv"
for l in fr es; do printf '1\n00:00:01,000 --> 00:09:00,000\nSintel (%s)\n' "$l" > "$d/Sintel (2010).$l.srt"; done
