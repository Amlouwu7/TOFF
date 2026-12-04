#!/system/bin/sh
export A1="$1" A2="$2" A3="$3"
su -c 'unshare -m /system/bin/sh -c '\''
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

run() {
  chroot "$R" /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin HOME=/home/user TIDDL_AUTH="$AUTH_VAL" python3 /usr/local/bin/tidal-dl-runner.py "$@"
}

case "$A1" in
  login) run login ;;
  fav)   run download -q max -da allow -p /music fav ${A2:+-t "$A2"} ;;
  *)     run download -q max -da allow -p /music url "$A1" ${A2:+"$A2"} ${A3:+"$A3"} ;;
esac
'\'''
