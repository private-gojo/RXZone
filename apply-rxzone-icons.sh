#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

SRC="preview/rxzone-logo-preview.png"
RES="app/src/main/res"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# Extract the original white/red mark from its black background.
magick "$SRC" -fuzz 8% -transparent black -trim +repage "$TMP/logo.png"

# Launcher density resources.
for spec in "mdpi 48 108" "hdpi 72 162" "xhdpi 96 216" \
            "xxhdpi 144 324" "xxxhdpi 192 432"; do
    read -r density legacy adaptive <<< "$spec"
    mkdir -p "$RES/mipmap-$density"

    # Legacy launcher: original colors on black.
    box=$((legacy * 82 / 100))
    magick -size "${legacy}x${legacy}" xc:black \
      \( "$TMP/logo.png" -resize "${box}x${box}" \) \
      -gravity center -composite "$RES/mipmap-$density/ic_launcher.png"

    cp "$RES/mipmap-$density/ic_launcher.png" \
       "$RES/mipmap-$density/ic_launcher_round.png"

    # Adaptive foreground: transparent canvas, safe-zone logo.
    box=$((adaptive * 60 / 100))
    magick -size "${adaptive}x${adaptive}" xc:none \
      \( "$TMP/logo.png" -resize "${box}x${box}" \) \
      -gravity center -composite \
      "$RES/mipmap-$density/ic_launcher_foreground.png"

    # Android themed-icon monochrome layer.
    magick "$TMP/logo.png" -fill white -colorize 100% \
      -resize "${box}x${box}" \
      -gravity center -background none -extent "${adaptive}x${adaptive}" \
      "$RES/mipmap-$density/ic_launcher_monochrome.png"
done

# Notification / Quick Settings monochrome mark.
for spec in "mdpi 24" "hdpi 36" "xhdpi 48" "xxhdpi 72" "xxxhdpi 96"; do
    read -r density px <<< "$spec"
    mkdir -p "$RES/drawable-$density"
    box=$((px * 90 / 100))

    magick "$TMP/logo.png" -fill white -colorize 100% \
      -resize "${box}x${box}" \
      -gravity center -background none -extent "${px}x${px}" \
      "$RES/drawable-$density/ic_stat_name.png"

    cp "$RES/drawable-$density/ic_stat_name.png" \
       "$RES/drawable-$density/ic_stat_proxy.png"
    cp "$RES/drawable-$density/ic_stat_name.png" \
       "$RES/drawable-$density/ic_stat_direct.png"
done

echo "Generated RXZone launcher and notification icon assets."
