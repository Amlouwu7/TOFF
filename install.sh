#!/data/data/com.termux/files/usr/bin/sh
export PATH="/debug_ramdisk:/sbin:/product/bin:/apex/com.android.runtime/bin:/system/bin:/system/xbin:$PATH"
set -e

if ! su -mm -c "id" >/dev/null 2>&1; then
    echo "[ERROR] Se requiere acceso Root (KernelSU, Magisk o APatch)."
    exit 1
fi

echo "[1/3] Checking Termux dependencies..."
MISSING=""
for c in curl tar; do command -v $c >/dev/null 2>&1 || MISSING="$MISSING $c"; done
command -v termux-notification >/dev/null 2>&1 || MISSING="$MISSING termux-api"
if [ -n "$MISSING" ]; then
    DEBIAN_FRONTEND=noninteractive pkg install -y -o Dpkg::Options::="--force-confold" $MISSING
fi
[ -d "$HOME/storage" ] || termux-setup-storage || true

R="/data/local/alpine-tidal"
su -mm -c "mkdir -p /data/media/0/Music/Tidal '$R'"

if ! su -mm -c "[ -f '$R/etc/alpine-release' ]"; then
    echo "[2/3] Building Alpine Linux chroot container at $R..."
    ARCH=$(uname -m)
    case "$ARCH" in
        aarch64|arm64) ALP_ARCH="aarch64" ;;
        armv7*|armhf)  ALP_ARCH="armv7" ;;
        *)             ALP_ARCH="aarch64" ;;
    esac
    ALP_TAR="alpine-minirootfs-3.21.3-${ALP_ARCH}.tar.gz"
    curl -fL "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/${ALP_ARCH}/${ALP_TAR}" -o "$TMPDIR/$ALP_TAR"
    su -mm -c "tar -xzf '$TMPDIR/$ALP_TAR' -C '$R'"
    rm -f "$TMPDIR/$ALP_TAR"
    su -mm -c "printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > '$R/etc/resolv.conf'"
fi

echo "[2/3] Installing Alpine packages & tiddl..."
su -mm -c "
  mkdir -p '$R/dev' '$R/proc' '$R/var/lib/mpd/playlists' '$R/var/run/mpd' '$R/var/log/mpd' '$R/usr/local/bin'
  mountpoint -q '$R/proc' || mount -t proc proc '$R/proc'
  if ! mountpoint -q '$R/dev'; then
    mount -t tmpfs -o mode=755 tmpfs '$R/dev'
    mknod -m 666 '$R/dev/null' c 1 3
    mknod -m 666 '$R/dev/zero' c 1 5
    mknod -m 666 '$R/dev/full' c 1 7
    mknod -m 666 '$R/dev/random' c 1 8
    mknod -m 666 '$R/dev/urandom' c 1 9
    mknod -m 666 '$R/dev/tty' c 5 0
  fi
  chroot '$R' /usr/bin/env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin /bin/sh -c '
    id -u user >/dev/null 2>&1 || adduser -D user
    apk update &&
    apk add --no-cache ffmpeg mpd ncmpcpp python3 py3-pillow py3-pip py3-mutagen alsa-utils netcat-openbsd curl ca-certificates &&
    pip3 install --no-cache-dir --break-system-packages tiddl
  '
  for f in '$R'/usr/lib/python*/site-packages/tiddl/models/auth.py '$R'/usr/lib/python*/site-packages/tiddl/core/auth/models.py; do
    [ -f $f ] && sed -i -E 's/facebookUid: int$/facebookUid: Optional[int] = None/; s/(appleUid|googleUid): Optional\[str\]$/\1: Optional[str] = None/' $f
  done
  umount '$R/dev' 2>/dev/null || true
  umount '$R/proc' 2>/dev/null || true
"

echo "[3/3] Installing TOFF files..."
DIR="$(cd "$(dirname "$0")" && pwd)"

cp "$DIR/termux/bin/TOFF" "$DIR/termux/bin/tidal-ctl" "$DIR/termux/bin/tidal-dl" "$DIR/termux/bin/tidal-notify-watcher" "$PREFIX/bin/"
cp "$DIR/termux/etc/toff.sh" "$PREFIX/etc/"
chmod +x "$PREFIX/bin/TOFF" "$PREFIX/bin/tidal-ctl" "$PREFIX/bin/tidal-dl" "$PREFIX/bin/tidal-notify-watcher" "$PREFIX/etc/toff.sh"

su -mm -c "
  mkdir -p '$R/home/user/.config/tidal-player' '$R/home/user/.config/mpd/playlists' '$R/home/user/.config/ncmpcpp' '$R/usr/local/bin'
  cp '$DIR/alpine/toff_ui.py' '$R/home/user/.config/tidal-player/'
  cp '$DIR/alpine/mpd.conf' '$R/home/user/.config/mpd/'
  cp '$DIR/alpine/ncmpcpp/config' '$DIR/alpine/ncmpcpp/bindings' '$R/home/user/.config/ncmpcpp/'
  chmod +x '$R/home/user/.config/tidal-player/toff_ui.py'
  if [ -f '$DIR/alpine/tidal-dl-runner.py' ]; then
    cp '$DIR/alpine/tidal-dl-runner.py' '$R/usr/local/bin/tidal-dl-runner.py'
    chmod +x '$R/usr/local/bin/tidal-dl-runner.py'
  fi
"
echo "TOFF instalado. Ejecuta 'TOFF' para iniciar."
