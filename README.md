# TOFF — Bit-Perfect Offline Music Player for Android

[English](#english) | [Español](#español)

---

## English

**TOFF** is a **Bit-Perfect** offline FLAC music player built for rooted Android devices with an external USB DAC. It bypasses Android's audio mixer and resampling (`audioserver`), routing untouched FLAC streams directly to hardware via **ALSA (`hw:1,0`)** inside a self-contained Alpine Linux chroot, paired with an OLED Black/Red TUI and interactive Android notifications.

### Key Features

- **True Bit-Perfect Output:** `mpd` + direct ALSA (`auto_resample "no"`, `auto_format "no"`) with hardware DAC gain control (`mixer_type "hardware"`).
- **Automated Alpine Chroot Container:** `install.sh` automatically downloads and configures the Alpine Linux rootfs at `/data/local/alpine-tidal` along with all required audio and Python dependencies.
- **OLED Black/Red TUI (`toff_ui.py`):** Embedded halfblock cover art, live `/proc/asound` hardware telemetry (bit depth & kHz), touch controls, and instant search (`/`).
- **Karaoke Synced Lyrics (`l`):** Reads local `.lrc` files or embedded FLAC lyrics offline, and auto-fetches/caches `.lrc` from LRCLIB when online.
- **Queue Management:** Random shuffle (`r`), continuous playlist loop (`A`), and upcoming tracks view (`z`).
- **Interactive Android Notifications:** Playback controls and hardware DAC volume buttons (`Vol -`, `50%`, `Vol +`) via `Termux:API`.

### Prerequisites

1. **Rooted Android device** (KernelSU, Magisk, or APatch).
2. **External USB DAC** recognized by ALSA (`hw:1,0`).
3. **Termux** (F-Droid / GitHub build) and **Termux:API** companion app installed with notification and storage permissions enabled.

### Complete Installation & Setup

1. **Grant storage access and install base tools in Termux:**
   ~~~sh
   termux-setup-storage
   pkg update -y && pkg install -y git termux-api
   ~~~
2. **Clone TOFF and run the installer** (automatically creates the `/data/local/alpine-tidal` container, installs `mpd`, `ncmpcpp`, `python3`, `py3-pillow`, `alsa-utils`, `netcat-openbsd`, and `tiddl`, and configures `TOFF`):
   ~~~sh
   git clone https://github.com/Amlouwu7/TOFF.git
   cd TOFF
   chmod +x install.sh
   ./install.sh
   ~~~
3. **Log in to TIDAL and download offline FLAC music** (saved to `/sdcard/Music/Tidal`):
   ~~~sh
   tidal-dl login
   tidal-dl "https://tidal.com/browse/album/..."
   ~~~
4. **Connect your USB DAC and launch TOFF:**
   ~~~sh
   TOFF
   ~~~
   > **Tip:** Press `u` inside `TOFF` whenever you add new FLAC files so `mpd` indexes them into the library.

---

## Español

Reproductor de audio local **Bit-Perfect** para Android con root y DAC USB externo. Evita el mezclador y remuestreo del sistema (`audioserver`) enviando el flujo FLAC intacto directo al hardware vía **ALSA (`hw:1,0`)** dentro de un contenedor Alpine Linux autocontenido, con interfaz TUI OLED Negro/Rojo y notificaciones interactivas.

### Características Principales

- **Salida Bit-Perfect real:** `mpd` + ALSA directo sin remuestreo y ganancia por hardware (`mixer_type "hardware"`).
- **Contenedor Alpine automático:** `install.sh` descarga y configura por sí solo el contenedor en `/data/local/alpine-tidal` junto con todas sus dependencias.
- **Interfaz OLED (`toff_ui.py`):** Carátulas en `halfblocks`, telemetría en vivo (`/proc/asound`), letras sincronizadas (`l`), cola siguiente (`z`), aleatorio (`r`), bucle (`A`) y búsqueda (`/`).
- **Notificaciones Android:** Controles y volumen hardware del DAC vía `Termux:API`.

### Requisitos Previos

1. **Android con Root** (KernelSU, Magisk o APatch).
2. **DAC USB externo** detectado por ALSA (`hw:1,0`).
3. **Termux** (versión de F-Droid o GitHub) y la app **Termux:API** instalada con permisos de almacenamiento y notificaciones activos.

### Instalación y Configuración Completa

1. **Concede permiso de almacenamiento e instala herramientas base en Termux:**
   ~~~sh
   termux-setup-storage
   pkg update -y && pkg install -y git termux-api
   ~~~
2. **Clona TOFF y ejecuta el instalador** (crea automáticamente el contenedor `/data/local/alpine-tidal`, instala `mpd`, `ncmpcpp`, `python3`, `py3-pillow`, `alsa-utils`, `netcat-openbsd` y `tiddl`, y deja listo el comando `TOFF`):
   ~~~sh
   git clone https://github.com/Amlouwu7/TOFF.git
   cd TOFF
   chmod +x install.sh
   ./install.sh
   ~~~
3. **Vincula tu cuenta de TIDAL y descarga tu música en FLAC** (se guarda en `/sdcard/Music/Tidal`):
   ~~~sh
   tidal-dl login
   tidal-dl "https://tidal.com/browse/album/..."
   ~~~
4. **Conecta tu DAC USB e inicia TOFF:**
   ~~~sh
   TOFF
   ~~~
   > **Nota:** Presiona `u` dentro de `TOFF` cada vez que descargues canciones nuevas para actualizar la biblioteca de `mpd`.

### Atajos de Teclado

| Tecla | Acción |
| :--- | :--- |
| `Enter` / `p` | Reproducir / Pausar |
| `n` / `b` / `9` / `0` | Siguiente / Anterior / Vol DAC -/+ |
| `l` / `z` / `r` / `A` | Letras / Siguientes / Aleatorio / Bucle |
| `/` / `u` / `q` | Buscar / Actualizar biblioteca / Salir |

## Screenshots / Capturas

| | | |
|:---:|:---:|:---:|
| ![toff 1](assets/toff_1.png) | ![toff 2](assets/toff_2.png) | ![toff 3](assets/toff_3.png) |
| ![toff 4](assets/toff_4.png) |  |  |
