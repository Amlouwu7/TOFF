#!/system/bin/sh
export PATH="/debug_ramdisk:/sbin:/product/bin:/system/bin:/system/xbin:$PATH"
echo toff_alsa_lock > /sys/power/wake_lock 2>/dev/null || true
mount --make-rprivate / 2>/dev/null || true

APP_DIR="$1"
R="/data/local/alpine-tidal"
MEDIA_HOST="$APP_DIR/media"
is_mnt() { grep -qs " $1 " /proc/mounts; }

DAC=""; for u in /proc/asound/card*/usbid; do [ -e "$u" ] && c="${u%/usbid}" && DAC="${c##*card}" && break; done; [ -z "$DAC" ] && DAC=1

pkill -TERM -x mpd 2>/dev/null || killall -TERM mpd 2>/dev/null || true
sleep 0.15
pkill -9 -x mpd 2>/dev/null || killall -9 mpd 2>/dev/null || true
rm -f "$R/home/user/.config/mpd/pid" 2>/dev/null || true

mkdir -p /data/media/0/Music/Tidal "$R/proc" "$R/sys" "$R/dev" "$R/dev/pts" "$R/dev/snd" "$R/tmp/termux_tmp/tidal_media" "$R/music" "$R/run/dbus" "$MEDIA_HOST"
chmod -R 777 "$MEDIA_HOST"

is_mnt "$R/proc" || mount -t proc proc "$R/proc"
is_mnt "$R/sys" || mount -t sysfs sysfs "$R/sys"
if ! is_mnt "$R/dev"; then
  mount -t tmpfs -o mode=755 tmpfs "$R/dev"
  mknod -m 666 "$R/dev/null" c 1 3; mknod -m 666 "$R/dev/zero" c 1 5
  mknod -m 666 "$R/dev/full" c 1 7; mknod -m 666 "$R/dev/random" c 1 8
  mknod -m 666 "$R/dev/urandom" c 1 9; mknod -m 666 "$R/dev/tty" c 5 0
  ln -sf /proc/self/fd "$R/dev/fd"; ln -sf /proc/self/fd/0 "$R/dev/stdin"
  ln -sf /proc/self/fd/1 "$R/dev/stdout"; ln -sf /proc/self/fd/2 "$R/dev/stderr"
fi

mkdir -p "$R/dev/pts" "$R/dev/snd"
is_mnt "$R/dev/pts" || mount -o bind /dev/pts "$R/dev/pts"
[ -e "$R/dev/ptmx" ] || ln -sf pts/ptmx "$R/dev/ptmx"
is_mnt "$R/dev/snd" || mount -o bind /dev/snd "$R/dev/snd"
umount -l "$R/tmp/termux_tmp/tidal_media" 2>/dev/null || true
mount -o bind "$MEDIA_HOST" "$R/tmp/termux_tmp/tidal_media"
is_mnt "$R/music" || mount -o bind /data/media/0/Music/Tidal "$R/music"

sed -i -E "s/device \"hw:[0-9]+,0\"/device \"hw:${DAC},0\"/; s/mixer_device \"hw:[0-9]+\"/mixer_device \"hw:${DAC}\"/" "$R/home/user/.config/mpd/mpd.conf" 2>/dev/null

stop audioserver 2>/dev/null || true
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/mpd --no-daemon /home/user/.config/mpd/mpd.conf >/dev/null 2>&1 &
MPD_PID=$!
(sleep 0.4; start audioserver 2>/dev/null; chroot "$R" /usr/bin/amixer -c "$DAC" sset Headset 148,148 unmute >/dev/null 2>&1) &

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user /usr/bin/python3 - << 'PY'
import socket, time
def mpd(*cmds):
    with socket.create_connection(("127.0.0.1", 6600), 3.0) as s:
        s.recv(256)
        s.sendall(("\n".join(cmds) + "\n").encode())
        buf = bytearray()
        while True:
            ch = s.recv(16384)
            if not ch: break
            buf.extend(ch)
            if buf.endswith(b"OK\n") or b"\nOK\n" in buf or b"\nACK " in buf: break
        return buf.decode("utf-8", errors="ignore")
for _ in range(40):
    try: mpd("ping"); break
    except Exception: time.sleep(0.03)
mpd("update")
time.sleep(0.05)
for _ in range(600):
    st = dict(l.split(": ", 1) for l in mpd("status", "stats").splitlines() if ": " in l)
    if "updating_db" not in st: break
    time.sleep(0.1)
import urllib.parse
def _mpd_uri(rel):
    if rel.lower().endswith(".m4a"):
        return "http://127.0.0.1:6605/stream.wav?f=" + urllib.parse.quote(rel, safe="")
    return rel

all_files = [l[6:] for l in mpd("listall").splitlines() if l.startswith("file: ")]
cur_files = [l[6:] for l in mpd("playlistinfo").splitlines() if l.startswith("file: ")]
expected_files = [_mpd_uri(f) for f in all_files]
if expected_files and cur_files != expected_files:
    cmds = ["command_list_begin", "clear"]
    for u in expected_files:
        cmds.append('add "' + u.replace('\\', '\\\\').replace('"', '\\"') + '"')
    cmds.append("command_list_end")
    mpd(*cmds)
PY

cleanup() {
  kill -TERM "$MPD_PID" 2>/dev/null || true
  pkill -TERM -x mpd 2>/dev/null || killall -TERM mpd 2>/dev/null || true
  sleep 0.25
  kill -9 "$MPD_PID" 2>/dev/null || true
  pkill -9 -x mpd 2>/dev/null || true
  start audioserver 2>/dev/null || true
  echo toff_alsa_lock > /sys/power/wake_unlock 2>/dev/null || true
  printf "Stopped\n" > "$MEDIA_HOST/status"
  touch "$MEDIA_HOST/upd"
}
trap cleanup EXIT INT TERM HUP

renice -n -10 $$ >/dev/null 2>&1
chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin TERM=xterm-256color HOME=/home/user /usr/bin/python3 /home/user/.config/tidal-player/toff_ui.py
