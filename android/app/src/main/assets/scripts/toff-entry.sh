#!/system/bin/sh
export PATH="$TOFF_APP_DIR/bin:/debug_ramdisk:/sbin:/product/bin:/apex/com.android.runtime/bin:/system/bin:/system/xbin:$PATH"
APP_DIR="$TOFF_APP_DIR"
R="/data/local/alpine-tidal"

SU_BIN=$(command -v su)
for p in /debug_ramdisk/su /sbin/su /system/bin/su /system/xbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su; do
  [ -z "$SU_BIN" ] && [ -x "$p" ] && SU_BIN="$p"
done

run_su() {
  if [ -n "$SU_BIN" ] && "$SU_BIN" -mm -c "id" >/dev/null 2>&1; then
    "$SU_BIN" -mm -c "$1"
  else
    "${SU_BIN:-su}" -c "$1"
  fi
}

trim_upper() {
  v="$1"
  v="${v#"${v%%[![:space:]]*}"}"
  v="${v%"${v##*[![:space:]]}"}"
  printf '%s' "$v" | tr '[:lower:]' '[:upper:]'
}

printf "\033[1;31m=== TOFF Bit-Perfect Audio Engine ===\033[0m\n"

if [ -z "$SU_BIN" ] || ! run_su "id" >/dev/null 2>&1; then
  printf "\033[1;31m[ERROR]\033[0m Se requiere acceso Root (KernelSU / Magisk / APatch).\n"
  read -r _
  exit 1
fi

if ! run_su "[ -f '$R/etc/alpine-release' ]"; then
  printf "[*] Primer inicio: descargando e instalando entorno Alpine Hi-Res...\n"
  ARCH=$(uname -m)
  case "$ARCH" in
    aarch64|arm64) ALP_ARCH="aarch64" ;;
    *)             ALP_ARCH="armv7" ;;
  esac
  ALP_TAR="alpine-minirootfs-3.21.3-${ALP_ARCH}.tar.gz"
  run_su "
    mkdir -p /data/media/0/Music/Tidal '$R'
    /system/bin/curl -fL 'https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/${ALP_ARCH}/${ALP_TAR}' -o '$APP_DIR/${ALP_TAR}' || exit 1
    tar -xzf '$APP_DIR/${ALP_TAR}' -C '$R'
    rm -f '$APP_DIR/${ALP_TAR}'
    printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > '$R/etc/resolv.conf'
  " || {
    printf "\033[1;31m[ERROR]\033[0m No se pudo descargar Alpine.\n"
    read -r _
    exit 1
  }
  run_su "unshare -m /system/bin/sh -c '
    mount --make-rprivate / 2>/dev/null || true
    mkdir -p \"$R/dev\" \"$R/proc\" \"$R/var/lib/mpd/playlists\" \"$R/var/run/mpd\" \"$R/var/log/mpd\" \"$R/usr/local/bin\"
    mount -t proc proc \"$R/proc\"
    mount -t tmpfs -o mode=755 tmpfs \"$R/dev\"
    mknod -m 666 \"$R/dev/null\" c 1 3; mknod -m 666 \"$R/dev/zero\" c 1 5
    mknod -m 666 \"$R/dev/full\" c 1 7; mknod -m 666 \"$R/dev/random\" c 1 8
    mknod -m 666 \"$R/dev/urandom\" c 1 9; mknod -m 666 \"$R/dev/tty\" c 5 0
    chroot \"$R\" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin /bin/sh -c \"
      id -u user >/dev/null 2>&1 || adduser -D user
      apk update && apk add --no-cache ffmpeg mpd ncmpcpp python3 py3-pillow py3-pip py3-mutagen alsa-utils netcat-openbsd curl ca-certificates &&
      pip3 install --no-cache-dir --break-system-packages tiddl
    \"
  '"
fi

run_su "
  mkdir -p '$R/home/user/.config/tidal-player' '$R/home/user/.config/mpd/playlists' '$R/home/user/.config/ncmpcpp' '$R/home/user/.config/tiddl' '$R/home/user/.tiddl' '$R/usr/local/bin' '$APP_DIR/media'
  cp -f '$APP_DIR/alpine/toff_ui.py' '$R/home/user/.config/tidal-player/toff_ui.py'
  cp -f '$APP_DIR/alpine/mpd.conf' '$R/home/user/.config/mpd/mpd.conf'
  cp -f '$APP_DIR/alpine/ncmpcpp/config' '$R/home/user/.config/ncmpcpp/config'
  cp -f '$APP_DIR/alpine/ncmpcpp/bindings' '$R/home/user/.config/ncmpcpp/bindings'
  cp -f '$APP_DIR/alpine/tidal-dl-runner.py' '$R/usr/local/bin/tidal-dl-runner.py'
  printf '[download]\natmos_filter = \"allow\"\n' > '$R/home/user/.config/tiddl/config.toml'
  printf '[download]\natmos_filter = \"allow\"\n' > '$R/home/user/.tiddl/config.toml'
  chmod 755 '$R/home/user/.config/tidal-player/toff_ui.py' '$R/usr/local/bin/tidal-dl-runner.py'
  chmod -R 777 '$APP_DIR/media'
"

REQ_FILE="$APP_DIR/media/dl_req"
while true; do
  if [ -f "$REQ_FILE" ]; then
    DL_ARG=$(cat "$REQ_FILE")
    rm -f "$REQ_FILE"
    [ -n "$DL_ARG" ] && /system/bin/sh "$APP_DIR/bin/tidal-dl.sh" "$DL_ARG"
    continue
  fi

  run_su "unshare -m /system/bin/sh '$APP_DIR/bin/toff-daemon.sh' '$APP_DIR'"

  if [ -f "$REQ_FILE" ]; then
    DL_ARG=$(cat "$REQ_FILE")
    rm -f "$REQ_FILE"
    [ -n "$DL_ARG" ] && /system/bin/sh "$APP_DIR/bin/tidal-dl.sh" "$DL_ARG"
    continue
  fi

  printf "\n\033[1;33m[TOFF detenido]\033[0m Enter: reiniciar | 'dl': descargar | 'recap': ver minutos | 'exit': salir\n> "
  read -r ANS
  if [ -f "$REQ_FILE" ]; then
    DL_ARG=$(cat "$REQ_FILE")
    rm -f "$REQ_FILE"
    [ -n "$DL_ARG" ] && /system/bin/sh "$APP_DIR/bin/tidal-dl.sh" "$DL_ARG"
    continue
  fi

  NORM=$(trim_upper "$ANS")
  if [ "$NORM" = "DL" ]; then
    printf "Enlace TIDAL (o 'login' / 'fav'): "
    read -r DL_ARG
    DL_ARG="${DL_ARG#"${DL_ARG%%[![:space:]]*}"}"
    DL_ARG="${DL_ARG%"${DL_ARG##*[![:space:]]}"}"
    [ -n "$DL_ARG" ] && /system/bin/sh "$APP_DIR/bin/tidal-dl.sh" "$DL_ARG"
  elif [ "$NORM" = "RECAP" ] || [ "$NORM" = "TOFF RECAP" ]; then
    /system/bin/sh "$APP_DIR/bin/toff-recap.sh"
    printf "\nPresiona Enter para volver al reproductor..."
    read -r _
  elif [ "$NORM" = "EXIT" ] || [ "$NORM" = "SALIR" ]; then
    exit 0
  fi
done
