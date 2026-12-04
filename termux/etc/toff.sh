#!/system/bin/sh
export PATH="/debug_ramdisk:/sbin:/product/bin:/system/bin:/system/xbin:$PATH"
echo toff_alsa_lock > /sys/power/wake_lock 2>/dev/null || true
R="/data/local/alpine-tidal"
DAC=""; for u in /proc/asound/card*/usbid; do [ -e "$u" ] && c="${u%/usbid}" && DAC="${c##*card}" && break; done; [ -z "$DAC" ] && DAC=1
TP="/data/data/com.termux/files/usr"
TT="$TP/tmp"
TUID=$(stat -c %u /data/data/com.termux/files)

kill_mpd() {
  pkill -9 -x mpd 2>/dev/null || killall -9 mpd 2>/dev/null || true
  rm -f "$R/home/user/.config/mpd/pid" 2>/dev/null || true
}

kill_mpd

mkdir -p /data/media/0/Music/Tidal "$R/proc" "$R/sys" "$R/dev" "$R/dev/pts" "$R/tmp/termux_tmp" "$R/music" "$TT/tidal_media" "$R/run/dbus"
chown -R "$TUID:$TUID" "$TT/tidal_media"
chmod 777 "$TT" "$TT/tidal_media"

mountpoint -q "$R/proc" || mount -t proc proc "$R/proc"
mountpoint -q "$R/sys" || mount -t sysfs sysfs "$R/sys"
if ! mountpoint -q "$R/dev"; then
  mount -t tmpfs -o mode=755 tmpfs "$R/dev"
  mknod -m 666 "$R/dev/null" c 1 3
  mknod -m 666 "$R/dev/zero" c 1 5
  mknod -m 666 "$R/dev/full" c 1 7
  mknod -m 666 "$R/dev/random" c 1 8
  mknod -m 666 "$R/dev/urandom" c 1 9
  mknod -m 666 "$R/dev/tty" c 5 0
  ln -sf /proc/self/fd "$R/dev/fd"
  ln -sf /proc/self/fd/0 "$R/dev/stdin"
  ln -sf /proc/self/fd/1 "$R/dev/stdout"
  ln -sf /proc/self/fd/2 "$R/dev/stderr"
fi
mkdir -p "$R/dev/pts" "$R/dev/snd"
mountpoint -q "$R/dev/pts" || { mount -o bind /dev/pts "$R/dev/pts" && mount --make-private "$R/dev/pts" 2>/dev/null || true; }
[ -e "$R/dev/ptmx" ] || ln -sf pts/ptmx "$R/dev/ptmx"
mountpoint -q "$R/dev/snd" || { mount -o bind /dev/snd "$R/dev/snd" && mount --make-private "$R/dev/snd" 2>/dev/null || true; }
mountpoint -q "$R/tmp/termux_tmp" || mount -o bind "$TT" "$R/tmp/termux_tmp"
umount -l "$R/music" 2>/dev/null || true
mount -o bind /data/media/0/Music/Tidal "$R/music"

sed -i -E "s/device \"hw:[0-9]+,0\"/device \"hw:${DAC},0\"/; s/mixer_device \"hw:[0-9]+\"/mixer_device \"hw:${DAC}\"/" "$R/home/user/.config/mpd/mpd.conf" 2>/dev/null

stop audioserver 2>/dev/null || true
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/mpd /home/user/.config/mpd/mpd.conf
(sleep 0.4; start audioserver 2>/dev/null; chroot "$R" /usr/bin/amixer -c "$DAC" sset Headset 148,148 unmute >/dev/null 2>&1) &

pkill -f tidal-notify-watcher 2>/dev/null || true
su "$TUID" -c "$TP/bin/tidal-notify-watcher" >/dev/null 2>&1 &
WPID=$!

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/python3 - << 'PY'
import sys, socket, time

def mpd(*cmds):
    with socket.create_connection(("127.0.0.1", 6600), 3.0) as s:
        s.recv(256)
        s.sendall(("\n".join(cmds) + "\n").encode())
        buf = bytearray()
        while True:
            chunk = s.recv(16384)
            if not chunk:
                break
            buf.extend(chunk)
            if buf.endswith(b"OK\n") or b"\nOK\n" in buf or b"\nACK " in buf or buf.startswith(b"ACK "):
                break
        return buf.decode("utf-8", errors="ignore")

for _ in range(40):
    try:
        mpd("ping")
        break
    except Exception:
        time.sleep(0.03)

mpd("update")
time.sleep(0.05)
printed = False
for _ in range(600):
    raw = mpd("status", "stats")
    st = dict(line.split(": ", 1) for line in raw.splitlines() if ": " in line)
    if "updating_db" not in st:
        break
    cnt = st.get("songs", "0")
    sys.stdout.write(f"\rIndexando biblioteca: {cnt} pistas...")
    sys.stdout.flush()
    printed = True
    time.sleep(0.1)

if printed:
    sys.stdout.write("\r\033[K")
    sys.stdout.flush()

st = dict(line.split(": ", 1) for line in mpd("status", "stats").splitlines() if ": " in line)
qlen = int(st.get("playlistlength", 0))
songs = int(st.get("songs", 0))
if songs > 0 and qlen != songs:
    mpd("clear", 'add ""')
PY

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/python3 /home/user/.config/tidal-player/lastfm.py >/dev/null 2>&1 &
LPID=$!
(sleep 1.5; "$TP/bin/tidal-ctl" volshow) >/dev/null 2>&1 &

cleanup() {
  pkill -TERM -x mpd 2>/dev/null || killall -TERM mpd 2>/dev/null || true
  w=0
  while pidof mpd >/dev/null 2>&1 && [ "$w" -lt 15 ]; do
    sleep 0.05
    w=$((w + 1))
  done
  kill_mpd
  start audioserver 2>/dev/null || true
  kill "$LPID" "$WPID" 2>/dev/null || true
  pkill -f "lastfm.py|tidal-notify-watcher" 2>/dev/null || true
  su "$TUID" -c "env PREFIX=$TP PATH=$TP/bin:/system/bin LD_LIBRARY_PATH=$TP/lib $TP/bin/termux-notification-remove tidal_player tidal_vol" >/dev/null 2>&1 &
  for U in "$R/music" "$R/tmp/termux_tmp" "$R/dev/snd" "$R/dev/pts" "$R/dev" "$R/sys" "$R/proc"; do
    umount "$U" 2>/dev/null || umount -l "$U" 2>/dev/null || true
  done
  echo "Audio de Android restaurado."
}
trap cleanup EXIT INT TERM

renice -n -10 $$ >/dev/null 2>&1
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin TERM="${TERM:-xterm-256color}" HOME=/home/user /usr/bin/python3 /home/user/.config/tidal-player/toff_ui.py

echo toff_alsa_lock > /sys/power/wake_unlock 2>/dev/null || true
