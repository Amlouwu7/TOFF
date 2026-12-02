# TOFF — Bit-Perfect Offline Music Player for Android (Termux + Alpine)

Reproductor de audio local **Bit-Perfect** para Android con root y DAC USB externo. Evita el mezclador y remuestreo del sistema (`audioserver`) enviando el flujo FLAC intacto directo al hardware vía **ALSA (`hw:1,0`)** dentro de un contenedor Alpine Linux, con interfaz OLED Negro/Rojo y controles en notificaciones.

## Características

- **Salida Bit-Perfect real:** `mpd` + ALSA directo (`auto_resample "no"`, `auto_format "no"`) y ganancia por hardware (`mixer_type "hardware"`).
- **Interfaz TUI OLED (`toff_ui.py`):** Carátulas incrustadas en `halfblocks`, telemetría en vivo desde `/proc/asound` (bits y kHz), controles táctiles y búsqueda rápida (`/`).
- **Letras sincronizadas (`l`):** Lee `.lrc` locales o etiquetas FLAC sin datos y descarga/guarda `.lrc` desde LRCLIB cuando hay red.
- **Cola avanzada:** Aleatorio (`r`), bucle continuo (`A`) y vista de siguientes pistas (`z`).
- **Notificaciones interactivas:** Control de reproducción y volumen hardware (`Vol -`, `50%`, `Vol +`) vía `Termux:API`.

## Requisitos

1. **Android con Root** (KernelSU / Magisk) y **DAC USB** en ALSA (`hw:1,0`).
2. **Termux** y **Termux:API**.
3. Contenedor **Alpine Linux** en `/data/local/alpine-tidal`:
   ```sh
   apk add mpd ncmpcpp python3 py3-pillow alsa-utils netcat-openbsd
   pip install tiddl

cat << 'EOF' >> ~/TOFF/README.md

## Requisitos

1. **Android con Root** (KernelSU / Magisk) y **DAC USB** en ALSA (`hw:1,0`).
2. **Termux** y **Termux:API**.
3. Contenedor **Alpine Linux** en `/data/local/alpine-tidal`:

~~~sh
apk add mpd ncmpcpp python3 py3-pillow alsa-utils netcat-openbsd
pip install tiddl
~~~

## Instalación y Uso

~~~sh
git clone https://github.com/Amlouwu7/TOFF.git && cd TOFF && ./install.sh
~~~

- `tidal-dl login` — Vincula tu cuenta de TIDAL.
- `tidal-dl "<url>"` — Descarga pistas, álbumes o playlists en FLAC a `/sdcard/Music/Tidal`.
- `TOFF` — Inicia el reproductor Bit-Perfect.

| Tecla | Acción |
| :--- | :--- |
| `Enter` / Doble toque | Reproducir pista seleccionada |
| `p` / `Espacio` | Pausar / Reanudar |
| `n` / `b` | Siguiente / Anterior |
| `9` / `0` | Bajar / Subir volumen hardware del DAC |
| `l` / `z` | Letras sincronizadas / Siguientes en cola |
| `r` / `A` | Aleatorio / Bucle continuo de playlist |
| `/` / `u` | Buscar (Borrar vacío sale) / Actualizar biblioteca |
| `q` | Salir y restaurar audio de Android |
