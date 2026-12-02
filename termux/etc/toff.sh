#!/system/bin/sh
R="/data/local/alpine-tidal"
DAC=""; for u in /proc/asound/card*/usbid; do [ -e "$u" ] && c="${u%/usbid}" && DAC="${c##*card}" && break; done; [ -z "$DAC" ] && DAC=1
TP="/data/data/com.termux/files/usr"
TT="$TP/tmp"
TUID=$(stat -c %u /data/data/com.termux/files)

pkill -9 mpd 2>/dev/null || true
rm -f "$R/home/user/.config/mpd/pid" 2>/dev/null

mkdir -p /data/media/0/Music/Tidal "$R/proc" "$R/sys" "$R/dev" "$R/dev/pts" "$R/tmp/termux_tmp" "$R/music" "$TT/tidal_media" "$R/run/dbus"
chown -R "$TUID:$TUID" "$TT/tidal_media"
chmod 777 "$TT" "$TT/tidal_media"

for M in proc sys dev dev/pts; do
  mountpoint -q "$R/$M" || { mount -o bind "/$M" "$R/$M" && (mount --make-rslave "$R/$M" 2>/dev/null || mount --make-private "$R/$M" 2>/dev/null || true); }
done
mountpoint -q "$R/tmp/termux_tmp" || mount -o bind "$TT" "$R/tmp/termux_tmp"
umount -l "$R/music" 2>/dev/null || true
mount -o bind /data/media/0/Music/Tidal "$R/music"

stop audioserver 2>/dev/null; (sleep 3; start audioserver 2>/dev/null; sleep 1; chroot "$R" /usr/bin/amixer -c "$DAC" sset Headset 148,148 unmute >/dev/null 2>&1) &
pkill -f tidal-notify-watcher 2>/dev/null
su "$TUID" -c "$TP/bin/tidal-notify-watcher" >/dev/null 2>&1 &
WPID=$!

sed -i -E "s/device \"hw:[0-9]+,0\"/device \"hw:${DAC},0\"/; s/mixer_device \"hw:[0-9]+\"/mixer_device \"hw:${DAC}\"/" "$R/home/user/.config/mpd/mpd.conf" 2>/dev/null
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/mpd /home/user/.config/mpd/mpd.conf

chroot "$R" /bin/sh -c '
  printf "update\nclose\n" | nc 127.0.0.1 6600 >/dev/null 2>&1
  i=0
  while [ "$i" -lt 40 ]; do
    sleep 0.5
    printf "status\nclose\n" | nc 127.0.0.1 6600 2>/dev/null | grep -q "^updating_db:" || break
    i=$((i + 1))
  done
  QLEN=$(printf "status\nclose\n" | nc 127.0.0.1 6600 2>/dev/null | awk -F": " "/^playlistlength:/{print \$2}")
  SONGS=$(printf "stats\nclose\n" | nc 127.0.0.1 6600 2>/dev/null | awk -F": " "/^songs:/{print \$2}")
  if [ "${QLEN:-0}" -eq 0 ] || [ "${QLEN:-0}" -lt "${SONGS:-0}" ]; then
    printf "clear\nadd \"\"\nclose\n" | nc 127.0.0.1 6600 >/dev/null 2>&1
  fi
' >/dev/null 2>&1

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/python3 /home/user/.config/tidal-player/lastfm.py >/dev/null 2>&1 &
LPID=$!
"$TP/bin/tidal-ctl" volshow >/dev/null 2>&1 &

cleanup() {
  chroot "$R" /usr/bin/mpd --kill /home/user/.config/mpd/mpd.conf 2>/dev/null || pkill -9 mpd 2>/dev/null
  kill "$LPID" "$WPID" 2>/dev/null
  pkill -f "lastfm.py|tidal-notify-watcher" 2>/dev/null
  su "$TUID" -c "env PREFIX=$TP PATH=$TP/bin:/system/bin LD_LIBRARY_PATH=$TP/lib $TP/bin/termux-notification-remove tidal_player tidal_vol" >/dev/null 2>&1
  umount -l "$R/music" "$R/tmp/termux_tmp" "$R/dev/pts" "$R/dev" "$R/sys" "$R/proc" 2>/dev/null
  start audioserver 2>/dev/null
  echo "Audio de Android restaurado."
}
trap cleanup EXIT INT TERM

renice -n -10 $$ >/dev/null 2>&1
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin TERM="${TERM:-xterm-256color}" HOME=/home/user /usr/bin/python3 /home/user/.config/tidal-player/toff_ui.py
