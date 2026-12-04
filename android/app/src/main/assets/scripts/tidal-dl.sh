#!/system/bin/sh
export PATH="/debug_ramdisk:/sbin:/product/bin:/system/bin:/system/xbin:$PATH"
SU_BIN=$(command -v su 2>/dev/null)
for p in /debug_ramdisk/su /sbin/su /system/bin/su /system/xbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su; do
  [ -z "$SU_BIN" ] && [ -x "$p" ] && SU_BIN="$p"
done

ARGS_FILE="/data/local/tmp/.toff_apk_dl.$$"
"$SU_BIN" -c "rm -f '$ARGS_FILE'" 2>/dev/null || true
for arg in "$@"; do
  printf '%s\0' "$arg" | "$SU_BIN" -c "cat >> '$ARGS_FILE'"
done

INNER='
mount --make-rprivate / 2>/dev/null || true
R="/data/local/alpine-tidal"
mkdir -p /data/media/0/Music/Tidal "$R/proc" "$R/sys" "$R/dev" "$R/dev/pts" "$R/music"
mount -o bind /proc "$R/proc"
mount -o bind /sys "$R/sys"
mount -o bind /dev "$R/dev"
mount -o bind /dev/pts "$R/dev/pts"
mount -o bind /data/media/0/Music/Tidal "$R/music"

AUTH_VAL="km8T1xS355y7dd3H;"
[ -s "$R/home/user/.tiddl/hires_client.txt" ] && AUTH_VAL="$(tr -d "\r\n" < "$R/home/user/.tiddl/hires_client.txt")"

chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user TIDDL_AUTH="$AUTH_VAL" \
  python3 /usr/local/bin/tidal-dl-runner.py --args-file /tmp/.toff_apk_dl_in
'

"$SU_BIN" -c "cp '$ARGS_FILE' '/data/local/alpine-tidal/tmp/.toff_apk_dl_in' && rm -f '$ARGS_FILE'"
if "$SU_BIN" -mm -c "id" >/dev/null 2>&1; then
  "$SU_BIN" -mm -c "unshare -m /system/bin/sh -c '$INNER'"
else
  "$SU_BIN" -c "unshare -m /system/bin/sh -c '$INNER'"
fi
"$SU_BIN" -c "rm -f '/data/local/alpine-tidal/tmp/.toff_apk_dl_in'" 2>/dev/null || true
