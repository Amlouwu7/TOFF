#!/system/bin/sh
R="/data/local/alpine-tidal"
DAC=""; for u in /proc/asound/card*/usbid; do [ -e "$u" ] && c="${u%/usbid}" && DAC="${c##*card}" && break; done; [ -z "$DAC" ] && DAC=1
TP="/data/data/com.termux/files/usr"
TT="$TP/tmp"
TUID=$(stat -c %u /data/data/com.termux/files)

kill_mpd() {
  for p in /proc/[0-9]*; do
    [ -r "$p/comm" ] || continue
    case "$(cat "$p/comm" 2>/dev/null)" in
      mpd) kill -9 "${p##*/}" 2>/dev/null || true ;;
    esac
  done
  rm -f "$R/home/user/.config/mpd/pid" 2>/dev/null || true
}

kill_mpd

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
pkill -f tidal-notify-watcher 2>/dev/null || true
su "$TUID" -c "$TP/bin/tidal-notify-watcher" >/dev/null 2>&1 &
WPID=$!

sed -i -E "s/device \"hw:[0-9]+,0\"/device \"hw:${DAC},0\"/; s/mixer_device \"hw:[0-9]+\"/mixer_device \"hw:${DAC}\"/" "$R/home/user/.config/mpd/mpd.conf" 2>/dev/null
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/mpd /home/user/.config/mpd/mpd.conf

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/python3 -c '
import socket, time

def mpd(*cmds):
    with socket.create_connection(("127.0.0.1", 6600), 2.0) as s:
        s.recv(256)
        s.sendall(("\n".join(cmds) + "\nclose\n").encode())
        out = b""
        while True:
            chunk = s.recv(4096)
            if not chunk:
                break
            out += chunk
        return out.decode("utf-8", errors="ignore")

for _ in range(20):
    try:
        mpd("ping")
        break
    except Exception:
        time.sleep(0.15)

mpd("update")
for _ in range(80):
    time.sleep(0.25)
    if "updating_db:" not in mpd("status"):
        break

st = dict(line.split(": ", 1) for line in mpd("status", "stats").splitlines() if ": " in line)
qlen = int(st.get("playlistlength", 0))
songs = int(st.get("songs", 0))
if songs > 0 and (qlen == 0 or qlen < songs):
    mpd("clear", "add \"\"")
' >/dev/null 2>&1

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/python3 /home/user/.config/tidal-player/lastfm.py >/dev/null 2>&1 &
LPID=$!
"$TP/bin/tidal-ctl" volshow >/dev/null 2>&1 &

cleanup() {
  chroot "$R" /usr/bin/mpd --kill /home/user/.config/mpd/mpd.conf 2>/dev/null || true
  kill_mpd
  kill "$LPID" "$WPID" 2>/dev/null || true
  pkill -f "lastfm.py|tidal-notify-watcher" 2>/dev/null || true
  su "$TUID" -c "env PREFIX=$TP PATH=$TP/bin:/system/bin LD_LIBRARY_PATH=$TP/lib $TP/bin/termux-notification-remove tidal_player tidal_vol" >/dev/null 2>&1 || true
  umount -l "$R/music" "$R/tmp/termux_tmp" "$R/dev/pts" "$R/dev" "$R/sys" "$R/proc" 2>/dev/null || true
  start audioserver 2>/dev/null || true
  echo "Audio de Android restaurado."
}
trap cleanup EXIT INT TERM

renice -n -10 $$ >/dev/null 2>&1
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin TERM="${TERM:-xterm-256color}" HOME=/home/user /usr/bin/python3 /home/user/.config/tidal-player/toff_ui.py
