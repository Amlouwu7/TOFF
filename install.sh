#!/data/data/com.termux/files/usr/bin/sh
set -e
DIR="$(cd "$(dirname "$0")" && pwd)"
R="/data/local/alpine-tidal"

cp "$DIR/termux/bin/TOFF" "$DIR/termux/bin/tidal-ctl" "$DIR/termux/bin/tidal-dl" "$PREFIX/bin/"
cp "$DIR/termux/etc/toff.sh" "$PREFIX/etc/"
chmod +x "$PREFIX/bin/TOFF" "$PREFIX/bin/tidal-ctl" "$PREFIX/bin/tidal-dl" "$PREFIX/etc/toff.sh"

su -mm -c "
mkdir -p '$R/home/user/.config/tidal-player' '$R/home/user/.config/mpd/playlists' '$R/home/user/.config/ncmpcpp'
cp '$DIR/alpine/toff_ui.py' '$R/home/user/.config/tidal-player/'
cp '$DIR/alpine/mpd.conf' '$R/home/user/.config/mpd/'
cp '$DIR/alpine/ncmpcpp/config' '$DIR/alpine/ncmpcpp/bindings' '$R/home/user/.config/ncmpcpp/'
chmod +x '$R/home/user/.config/tidal-player/toff_ui.py'
"
echo "TOFF instalado. Ejecuta 'TOFF' para iniciar."
