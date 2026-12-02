#!/data/data/com.termux/files/usr/bin/sh

# --- 1. Termux & Alpine Linux Chroot Container Setup ---
echo "[*] Checking Termux dependencies..."
MISSING_PKGS=""
command -v curl >/dev/null 2>&1 || MISSING_PKGS="$MISSING_PKGS curl"
command -v tar >/dev/null 2>&1 || MISSING_PKGS="$MISSING_PKGS tar"
command -v termux-notification >/dev/null 2>&1 || MISSING_PKGS="$MISSING_PKGS termux-api"
if [ -n "$MISSING_PKGS" ]; then
    echo "[*] Installing missing Termux packages:$MISSING_PKGS"
    DEBIAN_FRONTEND=noninteractive pkg install -y -o Dpkg::Options::="--force-confold" $MISSING_PKGS
fi
[ -d "$HOME/storage" ] || termux-setup-storage || true

CHROOT="/data/local/alpine-tidal"
su -c "mkdir -p /sdcard/Music/Tidal"

if ! su -c "[ -f $CHROOT/etc/alpine-release ]"; then
    echo "[*] Building Alpine Linux chroot container at $CHROOT..."
    ARCH=$(uname -m)
    case "$ARCH" in
        aarch64|arm64) ALP_ARCH="aarch64" ;;
        armv7*|armhf)  ALP_ARCH="armv7" ;;
        *)             ALP_ARCH="aarch64" ;;
    esac
    ALP_VER="3.21.3"
    ALP_TAR="alpine-minirootfs-${ALP_VER}-${ALP_ARCH}.tar.gz"
    ALP_URL="https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/${ALP_ARCH}/${ALP_TAR}"

    curl -fL "$ALP_URL" -o "$TMPDIR/$ALP_TAR"
    su -c "mkdir -p $CHROOT && tar -xzf '$TMPDIR/$ALP_TAR' -C$CHROOT"
    rm -f "$TMPDIR/$ALP_TAR"
    su -c "printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > $CHROOT/etc/resolv.conf"
fi

echo "[*] Installing/verifying Alpine packages & tiddl inside chroot..."
su -c "
  mountpoint -q $CHROOT/proc \vert{}\vert{} mount -t proc proc$CHROOT/proc
  mountpoint -q $CHROOT/sys  \vert{}\vert{} mount -t sysfs sysfs$CHROOT/sys
  mountpoint -q $CHROOT/dev  \vert{}\vert{} mount --bind /dev$CHROOT/dev
  mkdir -p $CHROOT/dev/pts$CHROOT/var/lib/mpd/playlists $CHROOT/var/run/mpd$CHROOT/var/log/mpd
  mountpoint -q $CHROOT/dev/pts \vert{}\vert{} mount --bind /dev/pts$CHROOT/dev/pts
  chroot $CHROOT /bin/sh -c '
    apk update &&
    apk add --no-cache mpd ncmpcpp python3 py3-pillow py3-pip alsa-utils netcat-openbsd curl ca-certificates &&
    pip3 install --no-cache-dir --break-system-packages tiddl
  '
  umount $CHROOT/dev/pts 2>/dev/null || true
  umount $CHROOT/dev 2>/dev/null || true
  umount $CHROOT/sys 2>/dev/null || true
  umount $CHROOT/proc 2>/dev/null || true
"
# --- End Alpine Container Setup ---

set -e
DIR="$(cd "$(dirname "$0")" && pwd)"
R="/data/local/alpine-tidal"

cp "$DIR/termux/bin/TOFF" "$DIR/termux/bin/tidal-ctl" "$DIR/termux/bin/tidal-dl" "$PREFIX/bin/"
cp "$DIR/termux/etc/toff.sh" "$PREFIX/etc/"
chmod +x "$PREFIX/bin/TOFF" "$PREFIX/bin/tidal-ctl" "$PREFIX/bin/tidal-dl" "$PREFIX/etc/toff.sh"

su -mm -c "
mkdir -p '$R/home/user/.config/tidal-player' '$R/home/user/.config/mpd/playlists' '$R/home/user/.config/ncmpcpp'
cp '$DIR/alpine/toff_ui.py' '$R/home/user/.config/tidal-player/'
cp '$DIR/alpine/mpd.conf' '$R/home/user/.config/mpd/'
cp '$DIR/alpine/ncmpcpp/config' '$DIR/alpine/ncmpcpp/bindings' '$R/home/user/.config/ncmpcpp/'
chmod +x '$R/home/user/.config/tidal-player/toff_ui.py'
"
echo "TOFF instalado. Ejecuta 'TOFF' para iniciar."
