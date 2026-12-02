# TOFF — Bit-Perfect Offline Music Player for Android

[English](#english) | [Español](#español)

---

## English

**TOFF** is a **Bit-Perfect** offline FLAC music player built for rooted Android devices with an external USB DAC. It bypasses Android's audio mixer and resampling (`audioserver`), routing untouched FLAC streams directly to hardware via **ALSA (`hw:1,0`)** inside a lightweight Alpine Linux chroot, paired with an OLED Black/Red TUI and interactive Android notifications.

### Key Features

- **True Bit-Perfect Output:** `mpd` + direct ALSA (`auto_resample "no"`, `auto_format "no"`) with hardware DAC gain control (`mixer_type "hardware"`).
- **OLED Black/Red TUI (`toff_ui.py`):** Embedded halfblock cover art, live `/proc/asound` hardware telemetry (bit depth & kHz), touch controls, and instant search (`/`).
- **Karaoke Synced Lyrics (`l`):** Reads local `.lrc` files or embedded FLAC lyrics offline, and auto-fetches/caches `.lrc` from LRCLIB when online.
- **Queue Management:** Random shuffle (`r`), continuous playlist loop (`A`), and upcoming tracks view (`z`).
- **Interactive Android Notifications:** Playback controls and hardware DAC volume buttons (`Vol -`, `50%`, `Vol +`) via `Termux:API`.

### Requirements & Quick Start

- **Rooted Android** (KernelSU / Magisk) + **USB DAC** on ALSA (`hw:1,0`).
- **Termux** & **Termux:API** + Alpine chroot at `/data/local/alpine-tidal` (`mpd ncmpcpp python3 py3-pillow alsa-utils netcat-openbsd` + `tiddl`).

~~~sh
git clone https://github.com/Amlouwu7/TOFF.git && cd TOFF && ./install.sh
~~~

- `tidal-dl login` — Link your TIDAL account.
- `tidal-dl "<url>"` — Download tracks, albums, or playlists in max FLAC quality to `/sdcard/Music/Tidal`.
- `TOFF` — Launch the Bit-Perfect player (`Enter`: play, `p`: pause, `l`: lyrics, `z`: up next, `r`: shuffle, `A`: loop, `/`: search, `9`/`0`: DAC vol, `q`: quit).

---

## Español

Reproductor de audio local **Bit-Perfect** para Android con root y DAC USB externo. Evita el mezclador y remuestreo del sistema (`audioserver`) enviando el flujo FLAC intacto directo al hardware vía **ALSA (`hw:1,0`)** dentro de Alpine Linux, con interfaz TUI OLED Negro/Rojo y notificaciones interactivas.

### Características e Instalación

- **Salida Bit-Perfect real:** `mpd` + ALSA directo sin remuestreo y ganancia por hardware (`mixer_type "hardware"`).
- **Interfaz OLED (`toff_ui.py`):** Carátulas en `halfblocks`, telemetría en vivo (`/proc/asound`), letras sincronizadas (`l`), cola siguiente (`z`), aleatorio (`r`), bucle (`A`) y búsqueda (`/`).
- **Notificaciones Android:** Controles y volumen hardware del DAC vía `Termux:API`.

~~~sh
git clone https://github.com/Amlouwu7/TOFF.git && cd TOFF && ./install.sh
~~~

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
