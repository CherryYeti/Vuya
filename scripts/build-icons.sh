#!/usr/bin/env bash
# Rasterizes the KDE Breeze icons the VR menu uses into app/src/main/assets/icons/*.png.
# Monochrome action icons are recolored for a dark background, like Breeze Dark.
# Requires git and rsvg-convert.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/build/breeze-icons"
OUT="$ROOT/app/src/main/assets/icons"

# name:directory:pixels
ICONS="
go-previous:actions/22:96
go-next:actions/22:96
view-refresh:actions/22:96
view-sort-ascending:actions/22:96
view-sort-descending:actions/22:96
media-playback-start:actions/22:96
media-playback-pause:actions/22:96
media-seek-backward:actions/22:96
media-seek-forward:actions/22:96
media-playback-stop:actions/22:96
media-skip-backward:actions/22:96
media-skip-forward:actions/22:96
add-subtitle:actions/22:96
languages:actions/22:96
audio-volume-high:status/22:96
audio-volume-medium:status/22:96
audio-volume-low:status/22:96
audio-volume-muted:status/22:96
view-split-left-right:actions/22:96
view-split-top-bottom:actions/22:96
view-fullscreen:actions/22:96
globe:actions/22:96
crosshairs:actions/22:96
checkmark:actions/22:96
transform-move-vertical:actions/22:96
view-history:actions/22:96
edit-find:actions/22:96
configure:actions/22:96
list-add:actions/22:96
document-edit:actions/22:96
edit-delete:actions/22:96
format-text-uppercase:actions/22:96
transform-scale:actions/22:96
measure:actions/22:96
draw-bezier-curves:actions/22:96
speedometer:actions/22:96
player-time:actions/22:96
media-playlist-repeat:actions/22:96
view-list-icons:actions/22:96
dialog-warning:status/22:96
smartphone:devices/22:96
media-flash-sd-mmc:devices/22:96
folder:places/64:256
network-workgroup:places/64:256
video-x-generic:mimetypes/64:256
"

if [ ! -d "$SRC" ]; then
    git clone --depth 1 --filter=blob:none --sparse https://github.com/KDE/breeze-icons.git "$SRC"
fi
git -C "$SRC" sparse-checkout set icons/actions/22 icons/status/22 icons/devices/22 icons/places/64 icons/mimetypes/64

mkdir -p "$OUT"
for spec in $ICONS; do
    IFS=: read -r name dir size <<< "$spec"
    # Breeze's text color (#232629) becomes Breeze Dark's (#fcfcfc).
    sed 's/#232629/#fcfcfc/g' "$(readlink -f "$SRC/icons/$dir/$name.svg")" |
        rsvg-convert -w "$size" -h "$size" -o "$OUT/$name.png"
done
cp "$SRC/COPYING-ICONS" "$OUT/COPYING-ICONS"
echo "Wrote $(ls "$OUT"/*.png | wc -l) icons to $OUT"
