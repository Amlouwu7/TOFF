# TOFF — Bit-Perfect Offline Music Player for Android

[Español](#español) | [English](#english)

---

## Español

### ¿Qué es TOFF y qué problema resuelve?

Por defecto, Android altera y remuestrea todo el audio antes de enviarlo a tus audífonos (`audioserver`), degradando la calidad original de tus archivos musicales incluso si usas un DAC USB externo.

**TOFF** es un reproductor de música local en formato **FLAC sin pérdida (Bit-Perfect)** diseñado para teléfonos Android con root y DAC USB. Ejecuta un entorno ligero de Alpine Linux aislado (`chroot`) que toma tus canciones descargadas y envía el flujo de audio intacto directo al chip de tu DAC vía **ALSA**, acompañado de una interfaz de terminal minimalista (OLED Negro/Rojo) y controles desde las notificaciones de Android.

### Características principales

- **Audio Bit-Perfect real:** Reproduce archivos FLAC locales sin remuestreo ni alteración digital, controlando directamente la ganancia por hardware del DAC USB.
- **Descarga offline integrada (`tidal-dl`):** Permite vincular tu cuenta de TIDAL para descargar canciones, álbumes o playlists completas en máxima calidad FLAC dentro de `/sdcard/Music/Tidal`.
- **Interfaz TUI OLED (`toff_ui.py`):** Muestra carátulas en la terminal, frecuencia de muestreo y profundidad de bits en tiempo real (`/proc/asound`), búsqueda instantánea (`/`), cola siguiente (`z`), modo aleatorio (`r`) y bucle (`A`).
- **Letras sincronizadas estilo karaoke (`l`):** Lee archivos `.lrc` locales o letras incrustadas en el FLAC sin internet, y descarga letras automáticamente desde LRCLIB cuando hay conexión.
- **Controles en notificaciones:** Pausa, cambia de canción o ajusta el volumen físico del DAC desde la barra de notificaciones mediante `Termux:API`.

### Requisitos previos

1. **Teléfono Android con Root** (KernelSU, Magisk o APatch).
2. **DAC USB externo** conectado al teléfono.
3. **Termux** (versión de F-Droid o GitHub) y la app **Termux:API** instalada con permisos de almacenamiento y notificaciones activos.

### Proceso de instalación (paso a paso)

1. **Abre Termux, concede acceso al almacenamiento e instala las herramientas base:**
   ~~~sh
   termux-setup-storage
   pkg update -y && pkg install -y git termux-api
   ~~~
2. **Clona este repositorio y ejecuta el instalador automático:**
   ~~~sh
   git clone https://github.com/Amlouwu7/TOFF.git
   cd TOFF
   chmod +x install.sh
   ./install.sh
   ~~~
   > *¿Qué hace `./install.sh`?* Descarga y configura automáticamente el contenedor Alpine Linux en `/data/local/alpine-tidal`, instala el motor de audio (`mpd`), las utilidades ALSA, Python y el descargador `tiddl`, y deja registrados los comandos globales en Termux.

### Proceso de ejecución y uso

1. **Inicia sesión en TIDAL (solo la primera vez):**
   ~~~sh
   tidal-dl login
   ~~~
2. **Descarga tu música en FLAC a la carpeta local (`/sdcard/Music/Tidal`):**
   ~~~sh
   tidal-dl "https://tidal.com/browse/album/..."
   ~~~
3. **Conecta tu DAC USB y ejecuta el reproductor:**
   ~~~sh
   TOFF
   ~~~
   > *¿Qué ocurre al ejecutar `TOFF`?* Pausa brevemente el mezclador de Android para darle acceso exclusivo al DAC USB, levanta el servidor `mpd`, indexa tus canciones y abre la interfaz visual. Al salir con `q`, restaura el audio normal de Android automáticamente.

### Controles dentro del reproductor

| Tecla | Acción |
| :--- | :--- |
| `Enter` / `p` | Reproducir canción / Pausar o reanudar |
| `n` / `b` | Canción siguiente / Canción anterior |
| `9` / `0` | Bajar / Subir volumen hardware del DAC |
| `l` / `z` | Ver letras sincronizadas / Ver cola siguiente |
| `r` / `A` | Activar modo aleatorio / Repetir lista |
| `/` / `u` / `q` | Buscar canción / Actualizar biblioteca / Salir |

---

## English

### What is TOFF?

By default, Android resamples and mixes all audio through `audioserver` before reaching your headphones, degrading lossless files even when using an external USB DAC.

**TOFF** is a **Bit-Perfect offline FLAC music player** for rooted Android devices with an external USB DAC. It runs a lightweight Alpine Linux chroot that routes untouched FLAC audio streams straight to your DAC hardware via **ALSA**, paired with an OLED Black/Red terminal UI and interactive Android notifications.

### Key Features

- **True Bit-Perfect Output:** Plays local FLAC files via `mpd` + direct ALSA (`auto_resample "no"`, `auto_format "no"`) with hardware DAC gain control.
- **Built-in Offline Downloader (`tidal-dl`):** Link your TIDAL account to download tracks, albums, or playlists in max FLAC quality to `/sdcard/Music/Tidal`.
- **OLED Black/Red TUI (`toff_ui.py`):** Halfblock cover art, live `/proc/asound` sample-rate/bit-depth telemetry, instant search (`/`), queue view (`z`), shuffle (`r`), and loop (`A`).
- **Karaoke Synced Lyrics (`l`):** Reads local `.lrc` or embedded FLAC lyrics offline, and auto-fetches/caches `.lrc` from LRCLIB when online.
- **Android Notification Controls:** Playback buttons and hardware DAC volume steps via `Termux:API`.

### Prerequisites

1. **Rooted Android device** (KernelSU, Magisk, or APatch).
2. **External USB DAC** connected via USB-C/OTG.
3. **Termux** (F-Droid / GitHub build) + **Termux:API** app with storage and notification permissions enabled.

### Installation

1. **Grant storage access and install base packages in Termux:**
   ~~~sh
   termux-setup-storage
   pkg update -y && pkg install -y git termux-api
   ~~~
2. **Clone the repository and run the automated installer:**
   ~~~sh
   git clone https://github.com/Amlouwu7/TOFF.git
   cd TOFF
   chmod +x install.sh
   ./install.sh
   ~~~
   > `./install.sh` automatically builds the `/data/local/alpine-tidal` chroot container, installs `mpd`, `ncmpcpp`, ALSA utilities, Python dependencies, and `tiddl`, and sets up the global `TOFF` and `tidal-dl` commands.

### Execution & Usage

1. **Link your TIDAL account (first time only):**
   ~~~sh
   tidal-dl login
   ~~~
2. **Download FLAC music to `/sdcard/Music/Tidal`:**
   ~~~sh
   tidal-dl "https://tidal.com/browse/album/..."
   ~~~
3. **Plug in your USB DAC and launch TOFF:**
   ~~~sh
   TOFF
   ~~~
   > Launching `TOFF` hands exclusive USB DAC control to ALSA, indexes your FLAC library, and opens the TUI. Pressing `q` cleanly stops the daemon and restores normal Android audio.

## Screenshots / Capturas

<p align="center">
  <img src="https://raw.githubusercontent.com/Amlouwu7/TOFF/main/assets/toff_1.png" width="31%" alt="toff_1.png" /> <img src="https://raw.githubusercontent.com/Amlouwu7/TOFF/main/assets/toff_2.png" width="31%" alt="toff_2.png" /> <img src="https://raw.githubusercontent.com/Amlouwu7/TOFF/main/assets/toff_3.png" width="31%" alt="toff_3.png" />
</p>

<p align="center">
  <img src="https://raw.githubusercontent.com/Amlouwu7/TOFF/main/assets/toff_4.png" width="31%" alt="toff_4.png" />
</p>
