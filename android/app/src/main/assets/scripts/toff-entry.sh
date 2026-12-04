#!/system/bin/sh
export PATH="/system/bin:/system/xbin:$PATH"
APP_DIR="$TOFF_APP_DIR"
R="/data/local/alpine-tidal"

printf "\033[1;31m=== TOFF Bit-Perfect Audio Engine ===\033[0m\n"

if ! su -c "id" >/dev/null 2>&1; then
  printf "\033[1;31m[ERROR]\033[0m Se requiere acceso Root (KernelSU / Magisk / APatch).\n"
  printf "Concede permisos de superusuario a TOFF y reinicia la app.\n"
  read -r _
  exit 1
fi

if ! su -c "[ -f '$R/etc/alpine-release' ]"; then
  printf "[*] Primer inicio: descargando e instalando entorno Alpine Hi-Res...\n"
  ARCH=$(uname -m)
  case "$ARCH" in
    aarch64|arm64) ALP_ARCH="aarch64" ;;
    *)             ALP_ARCH="armv7" ;;
  esac
  ALP_TAR="alpine-minirootfs-3.21.3-${ALP_ARCH}.tar.gz"
  su -c "
    mkdir -p /data/media/0/Music/Tidal '$R'
    /system/bin/curl -fL 'https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/${ALP_ARCH}/${ALP_TAR}' -o '$APP_DIR/${ALP_TAR}' || exit 1
    tar -xzf '$APP_DIR/${ALP_TAR}' -C '$R'
    rm -f '$APP_DIR/${ALP_TAR}'
    printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > '$R/etc/resolv.conf'
  " || {
    printf "\033[1;31m[ERROR]\033[0m No se pudo descargar Alpine. Revisa tu conexion a internet.\n"
    read -r _
    exit 1
  }

  su -c "unshare -m /system/bin/sh -c '
    mount --make-rprivate / 2>/dev/null || true
    mkdir -p \"$R/dev\" \"$R/proc\" \"$R/var/lib/mpd/playlists\" \"$R/var/run/mpd\" \"$R/var/log/mpd\" \"$R/usr/local/bin\"
    mount -t proc proc \"$R/proc\"
    mount -t tmpfs -o mode=755 tmpfs \"$R/dev\"
    mknod -m 666 \"$R/dev/null\" c 1 3
    mknod -m 666 \"$R/dev/zero\" c 1 5
    mknod -m 666 \"$R/dev/full\" c 1 7
    mknod -m 666 \"$R/dev/random\" c 1 8
    mknod -m 666 \"$R/dev/urandom\" c 1 9
    mknod -m 666 \"$R/dev/tty\" c 5 0
    chroot \"$R\" /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin /bin/sh -c \"
      id -u user >/dev/null 2>&1 || adduser -D user
      apk update &&
      apk add --no-cache ffmpeg mpd ncmpcpp python3 py3-pillow py3-pip py3-mutagen alsa-utils netcat-openbsd curl ca-certificates &&
      pip3 install --no-cache-dir --break-system-packages tiddl
    \"
  '"
fi

# Sincronizar scripts de TOFF dentro del contenedor
su -c "
  mkdir -p '$R/home/user/.config/tidal-player' '$R/home/user/.config/mpd/playlists' '$R/home/user/.config/ncmpcpp' '$R/usr/local/bin' '$APP_DIR/media'
  cp -f '$APP_DIR/alpine/toff_ui.py' '$R/home/user/.config/tidal-player/toff_ui.py'
  cp -f '$APP_DIR/alpine/mpd.conf' '$R/home/user/.config/mpd/mpd.conf'
  cp -f '$APP_DIR/alpine/ncmpcpp/config' '$R/home/user/.config/ncmpcpp/config'
  cp -f '$APP_DIR/alpine/ncmpcpp/bindings' '$R/home/user/.config/ncmpcpp/bindings'
  cp -f '$APP_DIR/alpine/tidal-dl-runner.py' '$R/usr/local/bin/tidal-dl-runner.py'
  chmod 755 '$R/home/user/.config/tidal-player/toff_ui.py' '$R/usr/local/bin/tidal-dl-runner.py'
"

while true; do
  su -c "unshare -m /system/bin/sh '$APP_DIR/bin/toff-daemon.sh' '$APP_DIR'"
  printf "\n\033[1;33m[TOFF detenido]\033[0m Presiona Enter para reiniciar el reproductor o escribe 'dl' para tidal-dl...\n"
  read -r ANS
  if [ "$ANS" = "dl" ]; then
    printf "Enlace TIDAL (o 'login' / 'fav'): "
    read -r DL_ARG
    [ -n "$DL_ARG" ] && /system/bin/sh "$APP_DIR/bin/tidal-dl.sh" "$DL_ARG"
  fi
done
