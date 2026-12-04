#!/system/bin/sh
export PATH="/debug_ramdisk:/sbin:/product/bin:/system/bin:/system/xbin:$PATH"
SU_BIN=$(command -v su)
for p in /debug_ramdisk/su /sbin/su /system/bin/su /system/xbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su; do
  [ -z "$SU_BIN" ] && [ -x "$p" ] && SU_BIN="$p"
done

ARGS_FILE="/data/local/tmp/.toff_apk_dl.$$"
"$SU_BIN" -c "rm -f '$ARGS_FILE'"
for arg in "$@"; do
  printf '%s\0' "$arg" | "$SU_BIN" -c "cat >> '$ARGS_FILE'"
done

INNER='
mount --make-rprivate / 2>/dev/null || true
R="/data/local/alpine-tidal"
is_mnt() { grep -qs " $1 " /proc/mounts; }
mkdir -p /data/media/0/Music/Tidal "$R/proc" "$R/sys" "$R/dev" "$R/dev/pts" "$R/music" "$R/tmp"
is_mnt "$R/proc" || mount -t proc proc "$R/proc"
is_mnt "$R/sys" || mount -t sysfs sysfs "$R/sys"
if ! is_mnt "$R/dev"; then
  mount -t tmpfs -o mode=755 tmpfs "$R/dev"
  mknod -m 666 "$R/dev/null" c 1 3; mknod -m 666 "$R/dev/zero" c 1 5
  mknod -m 666 "$R/dev/full" c 1 7; mknod -m 666 "$R/dev/random" c 1 8
  mknod -m 666 "$R/dev/urandom" c 1 9; mknod -m 666 "$R/dev/tty" c 5 0
fi
mkdir -p "$R/dev/pts"
is_mnt "$R/dev/pts" || mount -o bind /dev/pts "$R/dev/pts"
is_mnt "$R/music" || mount -o bind /data/media/0/Music/Tidal "$R/music"

AUTH_VAL="km8T1xS355y7dd3H;"
[ -s "$R/home/user/.tiddl/hires_client.txt" ] && AUTH_VAL="$(tr -d "\r\n" < "$R/home/user/.tiddl/hires_client.txt")"

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user TIDDL_AUTH="$AUTH_VAL" \
  python3 /usr/local/bin/tidal-dl-runner.py --args-file /tmp/.toff_apk_dl_in
'

"$SU_BIN" -c "mkdir -p /data/local/alpine-tidal/tmp && cp '$ARGS_FILE' '/data/local/alpine-tidal/tmp/.toff_apk_dl_in' && rm -f '$ARGS_FILE'"
if "$SU_BIN" -mm -c "id" >/dev/null 2>&1; then
  "$SU_BIN" -mm -c "unshare -m /system/bin/sh -c '$INNER'"
else
  "$SU_BIN" -c "unshare -m /system/bin/sh -c '$INNER'"
fi
"$SU_BIN" -c "rm -f '/data/local/alpine-tidal/tmp/.toff_apk_dl_in'"
