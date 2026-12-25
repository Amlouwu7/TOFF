# TOFF — Bit-Perfect FLAC & TIDAL Player para Android (no-root)

[Español](#español) | [English](#english)

---

## Español

### ¿Qué es TOFF?

Por defecto, Android remuestrea y mezcla todo el audio en el `audioserver` antes de
enviarlo a tus audífonos o DAC, degradando los archivos sin pérdida incluso con un
DAC USB externo.

**TOFF v1.1-preview** es un reproductor de música **100 % nativo y sin root** (Kotlin +
C++/JNI) para Android con salida **Bit-Perfect real**: decodifica FLAC de forma
bit-exacta y vuelca el PCM intacto directamente al DAC USB vía **usbdevfs isócrono**
(UAC1/UAC2), sin chroot, sin Alpine, sin Python, sin Termux y sin privilegios de
root. Incluye cliente **TIDAL** integrado para descargar tu música en Hi-Res FLAC
y una interfaz OLED Negro/Rojo estilo terminal con **paleta de acento dinámica**
extraída de la carátula.

### Arquitectura

| Capa | Implementación |
| :--- | :--- |
| UI y servicio | Kotlin (`MainActivity`, `ToffPlaybackService` con MediaSession y notificaciones MediaStyle) |
| Motor de reproducción | `PlaybackEngine` nativo: decodificación y escritura en hilos separados unidos por una cola PCM acotada (anti-cortes/anti-underrun) |
| Decodificador FLAC | C++/JNI con **dr_flac** (PCM int32 left-aligned, bit-exacto) + MediaCodec para el resto de formatos |
| Salida USB bit-perfect | C++/JNI con **usbdevfs isócrono** (UAC1/UAC2), exclusión real del DAC, volumen hardware por pasos del 5 % (100 % = 0 dB) |
| Salida Android 14+ | `AudioMixerAttributes` + `MIXER_BEHAVIOR_BIT_PERFECT` |
| Fallback | `AudioTrack` estándar (enrutado al DAC USB si existe) |

Orden de salida en tiempo de ejecución (por pista): **USB Direct** (FLAC + DAC con
permiso) → **Bit-Perfect Android 14** → **AudioTrack**.

### El botón [BP] (Bit-Perfect)

La pantalla principal incluye un botón centrado **`[BP]`** que activa/desactiva las
rutas bit-perfect (USB Direct y Android 14):

- **ON (por defecto):** usa USB Direct UAC1/UAC2 o `MIXER_BEHAVIOR_BIT_PERFECT`
  cuando estén disponibles.
- **OFF:** reproduce siempre por `AudioTrack` estándar (útil si prefieres mezclar
  del sistema o depurar).
- El estado se persiste (`bit_perfect_enabled`) y, si hay una pista en reproducción
  o pausa, la sesión se **reabre limpiamente conservando la posición** para que el
  cambio sea inmediato. Un Toast confirma `Bit-Perfect: ON/OFF`.

### Características

- **Audio Bit-Perfect real:** FLAC sin remuestreo ni alteración; la ganancia se
  controla por hardware en el DAC (notificación secundaria de volumen con Vol −/50 %/Vol +).
- **Descarga TIDAL integrada (nativa, sin tiddl/Python):** login **PKCE** (pegas la
  URL con `?code=…`), descarga de pistas/álbumes/playlists en **Hi-Res FLAC**
  (HI_RES_LOSSLESS) a `Music/Tidal` mediante MediaStore/SAF, con servicio en
  segundo plano (foreground dataSync) y barra de progreso.
- **Letras sincronizadas:** `.lrc` local, etiquetas incrustadas en FLAC o descarga
  automática desde LRCLIB, con caché local.
- **Carátulas:** incrustadas, o descarga de Deezer/iTunes con validación de
  coincidencia artista/álbum/título (mejor sin carátula que una equivocada).
- **UI OLED Negro/Rojo:** botones monoespaciados `[⏮] [⏯] [⏭] [V-] [V+] [Rnd] [Lop]
  [Let] [Sig] [/]` + `[BP]` centrado, seekbar fina, biblioteca, letras y cola
  siguiente; **paleta de acento dinámica** derivada de la carátula actual (con
  animación de barrido opcional) pensada para pantallas OLED.
- **Menú ≡ de Utilidades:** USB Direct, Info USB, diagnóstico de audio, ↻
  reescanear biblioteca, carpeta SAF, TIDAL, **↓ Letras (lote)**, **↓ Carátulas
  (lote)**, animación de color y crossfade.
- **Controles del sistema:** MediaSession, teclas multimedia y notificación con
  play/pausa, anterior/siguiente, aleatorio y cierre.

### Requisitos

- Android 8.0+ (minSdk 26), arquitectura **arm64-v8a**.
- DAC USB externo (opcional): sin DAC, TOFF reproduce por la salida del sistema.
- Permiso USB del sistema para el DAC (diálogo estándar de Android) y permisos de
  audio/notificaciones según la versión.

### Instalación del APK

1. Descarga el APK de la última versión desde
   [Releases](https://github.com/PonyoHams/TOFF/releases) (p. ej. `TOFF-v1.1-preview.apk`).
2. Transfiérelo al teléfono y ábrelo (habilita «Instalar apps desconocidas» si se
   te pide).
3. Conecta el DAC USB, concede el permiso de audio y escanea tu biblioteca desde
   el menú ≡ (📁 Carpeta SAF o ↻ reescanear).

### Compilación (GitHub Actions)

El repositorio **no** necesita Android Studio ni NDK local: el workflow
`.github/workflows/build-apk-private.yml` compila el APK en cada push a `main`
o `test/v1.1-preview` (y en tags `v*`, donde además publica un GitHub Release con
el APK). En la rama `test/v1.1-preview` el APK se sube solo como
**Artifact** privado (no hay Release público).

- JDK 17 (Temurin), Gradle 8.7, NDK 26.1.10909125, CMake 3.22.1.
- Artefacto `TOFF-v1.1-preview` disponible 14 días en cada ejecución del workflow.
- Tag `v*` → Release `TOFF <tag>` con `TOFF-<tag>.apk` adjunto.

Para compilar manualmente: `cd android && gradle wrapper --gradle-version 8.7 &&
./gradlew assembleDebug`.

---

## English

### What is TOFF?

By default Android resamples and mixes all audio through `audioserver`, degrading
lossless files even with an external USB DAC.

**TOFF v1.1-preview** is a **fully native, root-free** music player (Kotlin + C++/JNI) for
Android with **true Bit-Perfect output**: it decodes FLAC bit-exactly and streams
untouched PCM straight to your USB DAC over **isochronous usbdevfs** (UAC1/UAC2) —
no chroot, no Alpine, no Python, no Termux, no root. It ships a built-in **TIDAL
client** to download your library as Hi-Res FLAC and an OLED black/red terminal-style
UI with a **dynamic accent palette** extracted from the current cover art.

### Architecture

| Layer | Implementation |
| :--- | :--- |
| UI & service | Kotlin (`MainActivity`, `ToffPlaybackService` with MediaSession and MediaStyle notification) |
| Playback engine | Native `PlaybackEngine`: decoding and hardware writes on separate threads joined by a bounded PCM queue (anti-underrun) |
| FLAC decoder | C++/JNI with **dr_flac** (left-aligned int32 PCM, bit-exact) + MediaCodec for other formats |
| USB bit-perfect output | C++/JNI **isochronous usbdevfs** engine (UAC1/UAC2), real DAC exclusion, hardware volume in 5 % steps (100 % = 0 dB) |
| Android 14+ output | `AudioMixerAttributes` + `MIXER_BEHAVIOR_BIT_PERFECT` |
| Fallback | Standard `AudioTrack` (routed to the USB DAC when present) |

Runtime output order (per track): **USB Direct** (FLAC + permitted DAC) →
**Android 14 Bit-Perfect** → **AudioTrack**.

### The [BP] button

The main screen has a centered **`[BP]`** button that toggles the bit-perfect paths
(USB Direct and Android 14):

- **ON (default):** uses USB Direct UAC1/UAC2 or `MIXER_BEHAVIOR_BIT_PERFECT` when available.
- **OFF:** always plays through standard `AudioTrack`.
- The state is persisted (`bit_perfect_enabled`) and, if a track is playing or
  paused, the session is **reopened cleanly preserving the position** so the change
  applies immediately. A Toast confirms `Bit-Perfect: ON/OFF`.

### Features

- **True bit-perfect audio:** FLAC without resampling or alteration; gain is handled
  by the DAC hardware (secondary volume notification with Vol −/50 %/Vol +).
- **Built-in TIDAL downloads (native, no tiddl/Python):** **PKCE** login (paste the
  `?code=…` URL), track/album/playlist downloads in **Hi-Res FLAC**
  (HI_RES_LOSSLESS) to `Music/Tidal` via MediaStore/SAF, background foreground
  service with progress bar.
- **Synced lyrics:** local `.lrc`, FLAC embedded tags or automatic LRCLIB fetch, with local cache.
- **Cover art:** embedded, or Deezer/iTunes download with artist/album/title match
  validation (no cover beats a wrong one).
- **OLED black/red UI:** monospace bracket buttons `[⏮] [⏯] [⏭] [V-] [V+] [Rnd] [Lop]
  [Let] [Sig] [/]` + centered `[BP]`, thin seekbar, library, lyrics and upcoming
  queue; **dynamic accent palette** derived from the current cover (optional sweep
  animation), designed for OLED screens.
- **≡ Utilities menu:** USB Direct, USB info, audio diagnostics, ↻ rescan library,
  SAF folder, TIDAL, **↓ batch lyrics**, **↓ batch covers**, color animation and crossfade.
- **System controls:** MediaSession, hardware media keys and a notification with
  play/pause, previous/next, shuffle and close.

### Requirements

- Android 8.0+ (minSdk 26), **arm64-v8a**.
- External USB DAC (optional): without one, TOFF plays through the system output.
- Android USB permission dialog for the DAC, plus audio/notification permissions per version.

### Installing the APK

1. Download the APK from [Releases](https://github.com/PonyoHams/TOFF/releases)
   (e.g. `TOFF-v1.1-preview.apk`).
2. Transfer it to your phone and open it (allow «Install unknown apps» if prompted).
3. Plug in the DAC, grant the audio permission and scan your library from the ≡
   menu (📁 SAF folder or ↻ rescan).

### Building (GitHub Actions)

No local Android Studio/NDK needed: `.github/workflows/build-apk-private.yml`
builds the APK on every push to `main` or `test/v1.1-preview` (and on `v*` tags,
where it also publishes a GitHub Release with the APK). On the
`test/v1.1-preview` branch the APK is uploaded only as a private
**Artifact** (no public Release).

- JDK 17 (Temurin), Gradle 8.7, NDK 26.1.10909125, CMake 3.22.1.
- `TOFF-v1.1-preview` artifact kept for 14 days per workflow run.
- `v*` tag → `TOFF <tag>` release with `TOFF-<tag>.apk` attached.

Manual build: `cd android && gradle wrapper --gradle-version 8.7 &&
./gradlew assembleDebug`.
