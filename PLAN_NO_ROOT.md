# PLAN_NO_ROOT.md — Análisis y plan de migración a APK 100% sin root

> Documento de análisis (solo lectura del repositorio). Rama analizada: `no-root`
> (punta 6d95957, idéntica a `origin/dev-apk` en el momento del análisis).
> Fecha del análisis: 2026-12-18.

---

## 0. Estado de la rama

- `no-root` == `origin/dev-apk` (commit `6d95957` "Fix AC-4 Dolby output-level and
  AudioSystem device bitmasks"); sin cambios propios todavía, working tree limpio.
- Hereda todo el stack root/Termux de `dev-apk`/`main`. La rama `main` no tiene
  `android/` (versión Termux pura: `termux/bin/*` + `termux/etc/toff.sh` + `alpine/`);
  el APK standalone apareció en `dev-apk` (commit `2ed3a1f`).
- Existe además `origin/fix/atmos-seekbar` con arquitectura distinta
  (`Ac4Converter.kt` convierte m4a→FLAC **vía su**, `Ac4StreamServer` reducido,
  `ToffPlaybackService` más grande con "queue bridge"). No mezclado en esta rama.
- Contiene el commit `5a843fe` ("ci: pin gradle 8.7 in setup-gradle action"),
  verificado como ancestro de HEAD con `git merge-base --is-ancestor`.

---

## 1. Inventario de dependencias de root / su / Alpine / MPD / FIFO / tiddl / APIs internas

### 1.1 Kotlin (`android/app/src/main/java/com/amlouwu7/toff/`)

| Archivo | Dependencia | Detalle (líneas) |
|---|---|---|
| **ToffPlaybackService.kt** | **MPD** (TCP 127.0.0.1:6600) | `sendMpdCmd()` L108‑120; callbacks MediaSession → `pause 0/1`, `next`, `previous`, `stop`, `seekcur` L50‑61; `queryMpdInfo()` (status/currentsong) L144‑166; `fetchMpdArtBytes()` (readpicture/albumart) L168‑213; `pollLoop()` L291‑403 parsea estado MPD y la URL AC‑4 `http://127.0.0.1:6605/…?f=…` L299‑304 |
| | **su + ALSA/audioserver** | `cleanupAlsaEngine()` L557‑566: busca `su` en `/debug_ramdisk`, `/sbin`, `/system/bin`, `/system/xbin`, `/data/adb/ksu/bin`, `/data/adb/ap/bin` y ejecuta `pkill mpd; start audioserver; echo … > /sys/power/wake_unlock`. WakeLock `"TOFF::AlsaPlaybackLock"` L43; texto "Iniciando motor ALSA" L98 |
| | Rutas privilegiadas | `musicRootPath=/storage/emulated/0/Music/Tidal` L28 y fallback `/data/media/0/Music/Tidal` L409 (leer `/data/media/0` exige root) |
| **Ac4StreamServer.kt** | **su** | `findSu()` L864‑874 + `resolveReadableFile()` L147‑175: copia con `su -c "cp '/data/media/0/Music/Tidal/…' cacheDir"` para poder leer los .m4a |
| | **MPD (consumidor)** | `start()/handleClient()` L70‑99, L645‑842: servidor HTTP en 127.0.0.1:**6605** que sirve WAV decodificado (con `Range`, `icy-name`) — el único cliente es MPD |
| | **APIs vendor/internas (no root, pero frágiles)** | Claves Dolby/AudioSystem crudas: `dolby.output-level`, `dolby.dax-state`, `dolby.profile-index`, `dolby.active-device` (bitmasks numéricos `8`/`1024` — bits de dispositivo de `AudioSystem`, introducidos en `6d95957`), `audio-presentation-id`, `audio-presentation-presentation-id`, `audio-presentation-program-id`, `algo.audio-presentation-id`, `audio-presentation-info`, `csd-0`, `getAudioPresentations()` (API 29+), codec `c2.dolby.ac4.decoder` (en Ac4PcmDecoder) |
| **ToffActionReceiver.kt** | **MPD** | Botones de notificación → sockets MPD :6600 L14‑31 (`previous`/`pause`/`next`) |
| **MainActivity.kt** | **sh/Termux + tiddl** | `extractBundledAssets()` L66‑100 extrae los 4 scripts y `toff_ui.py`, `tidal-dl-runner.py`, `mpd.conf`, `ncmpcpp/config+bindings`; `startTerminalSession()` L102‑121 lanza `/system/bin/sh -c toff-entry.sh` con `PATH` incluyendo `/debug_ramdisk`; `openLastLoginUrl()` L171‑180 **raspa el enlace `login.tidal.com/authorize` del transcript del terminal** (flujo PKCE de tiddl); `triggerDownloadRequest()` escribe `media/dl_req` que consume el script |
| **Ac4PcmDecoder.kt** | *(código muerto)* | Nunca se instancia; bucle MediaCodec simple hacia `OutputStream`, intenta `createByCodecName("c2.dolby.ac4.decoder")`. Herencia del enfoque FIFO (`7c16126`) |

### 1.2 Scripts/assets (100 % root)

| Archivo | Dependencia |
|---|---|
| `android/app/src/main/assets/scripts/toff-entry.sh` | Detección de `su` (6 rutas), descarga **Alpine minirootfs 3.21.3**, `unshare -m` + **chroot**, `apk add ffmpeg mpd ncmpcpp python3 alsa-utils…`, `pip install tiddl` |
| `android/app/src/main/assets/scripts/toff-daemon.sh` | Mounts proc/sysfs/dev/snd bind, `stop audioserver`, **mpd en chroot** con `hw:$DAC,0`, `amixer sset Headset 148,148`, Python que reconstruye la cola MPD mapeando `.m4a` → `http://127.0.0.1:6605/stream.wav?f=…`, renice, lanza `toff_ui.py` |
| `android/app/src/main/assets/scripts/tidal-dl.sh` | `su` + chroot + `TIDDL_AUTH` (token en `hires_client.txt`) → `tidal-dl-runner.py` |
| `android/app/src/main/assets/scripts/toff-recap.sh` | `su` + chroot + Python leyendo `/music/.toff_stats.json` |
| `android/app/src/main/assets/alpine/tidal-dl-runner.py` | **tiddl** como subprocess (`/usr/bin/tiddl`, modos v2/v3, `-q master/max`, `atmos_filter=allow`), login **PKCE S256** propio (`pkce_login()` L301+), tokens en `auth.json`/`tiddl.json` |
| `alpine/` del repo (lo copia CI a assets) | `toff_ui.py` (TUI Python sobre MPD, `/proc/asound`, carátulas, letras LRCLIB), `mpd.conf` (salida **ALSA** `hw:1,0` "FreeDSP", `auto_resample "no"`), `ncmpcpp/config+bindings` (**instalados pero no usados en runtime**: el TUI real es `toff_ui.py`) |
| Legado Termux de `main` | `install.sh`, `install.txt`, `termux/bin/{TOFF,tidal-ctl,tidal-dl,tidal-notify-watcher}`, `termux/etc/toff.sh` — todos con `su -mm`, chroot, mpd |

### 1.3 Notas

- **FIFO: ya no existe en HEAD.** El approach FIFO (commits `7c16126`/`00e7793`) fue
  reemplazado por el servidor HTTP de `Ac4StreamServer` (commit `156b637`). Hoy el
  enlace MPD↔AC‑4 es HTTP :6605, no una FIFO.
- Basura commiteada: `android/app/src/main/assets/alpine/__pycache__/*.pyc`.
- **Caveat de build:** `assets/alpine/` del repo solo contiene `tidal-dl-runner.py`;
  `toff_ui.py`, `mpd.conf` y `ncmpcpp/*` los copia el paso CI "Bundle alpine scripts".
  Sin ese paso, `assets.open("alpine/toff_ui.py")` falla en runtime.

---

## 2. Qué se reutiliza directamente

### 2.1 Casi intacto (solo cambia el transporte de comandos)

- **ToffPlaybackService**: esqueleto de foreground service (canal `toff_playback`,
  WakeLock, `ServiceCompat.startForeground` con tipo `mediaPlayback`),
  `createChannel()`, dedupe de notificación por `lastKey`, **interpolación de posición
  con corrección de drift** (`lastSyncElapsedMs`/`lastSyncWallMs`, L368‑385),
  `updateMediaSession()` L453‑505, `buildNotification()` con `MediaStyle` + acciones
  compactas + `setLargeIcon` L515‑555, `actionIntent()` L507‑513.
- **MediaSession con seekbar**: `onSeekTo()` L55‑87 +
  `PlaybackStateCompat.ACTION_SEEK_TO` — el seek pasa de `seekcur` MPD a
  `engine.seekTo()`.
- **Notificaciones**: todo el bloque de UI de notificación es agnóstico del backend.

### 2.2 Lógica de decodificación AC‑4/M4A reutilizable como biblioteca

- `extractDac4Payload()` + `findBox()` (navegación de cajas MP4 hasta `dac4`),
  Ac4StreamServer.kt L177‑217.
- `buildConfiguredFormat()` / `openAc4Decoder()` (csd‑0, presentation/program ids,
  parámetros DAX), L335‑444.
- `queueSample()` con soporte de frames crudos **y** sync‑framed `0xAC 0x40`,
  L446‑491.
- Sistema de **recipes + probing** `testRecipe()`/`resolveWorkingRecipe()`/
  `buildCandidateRecipes()` (la "brujería" que hace que AC‑4 decodifique en
  dispositivos distintos), L219‑252, L493‑594.
- `normalizeTo16BitPcm()` (pcm‑encoding 4/22/21) y `toStereo16Pcm()` (downmix),
  L265‑333.
- `getMetadata()`/`extractEmbeddedArt()` vía `MediaMetadataRetriever` (solo hay que
  quitar el `resolveReadableFile` con su).
- `buildWavHeader()` solo si se conserva un pipeline WAV; para AudioTrack/USB no hace
  falta.
- `Ac4PcmDecoder`: código muerto, pero su callback `onFormatReady(Ac4OutputInfo)` es
  exactamente el patrón necesario para mostrar "24‑bit • 96 kHz" en la UI nativa.

### 2.3 UI minimalista

- `activity_main.xml` (fondo negro, barra de atajos horizontal) y `themes.xml`
  (OLED negro + acento rojo `#E50914`) reutilizables como identidad visual.
- Reutilizables de `MainActivity`: solicitud de `POST_NOTIFICATIONS`, builder de
  shortcut bar, diálogo TIDAL‑DL, `decodeScaledBitmap()`/`resolveCoverArt()`.
- **A eliminar**: `TerminalView`/`TerminalSession` y la dependencia
  `com.github.termux.termux-app:terminal-view` (jitpack) — no hay shell que ejecutar
  sin root.

### 2.4 Build/CI

- `android/app/build.gradle.kts` (AGP 8.5.2, Kotlin 1.9.24, compileSdk 34, minSdk 26,
  Java 17) y el workflow con Gradle 8.7 sirven tal cual.

---

## 3. Gradle 8.7 en GitHub Actions — ✅ ya está fijado

En `.github/workflows/build-apk-private.yml` de esta rama:

- L25‑28: `gradle/actions/setup-gradle@v4` con `gradle-version: '8.7'`
- L42: `gradle wrapper --gradle-version 8.7`

El commit **5a843fe** ("ci: pin gradle 8.7 in setup-gradle action") **es ancestro de
`no-root`** (verificado con `git merge-base --is-ancestor`; llegó vía `dev-apk`, y
`no-root..origin/dev-apk` está vacío → mismas puntas).

Matices:

1. **El workflow solo se dispara en push a `dev-apk` y `workflow_dispatch`** — hay que
   añadir `no-root` al filtro de branches cuando se empiece a trabajar.
2. No hay wrapper de Gradle commiteado en `android/` (CI lo genera); conviene
   commitear `gradle/wrapper` 8.7 para builds locales y CI reproducibles.
3. Coherencia de versiones: AGP 8.5.2 requiere Gradle ≥ 8.7, así que el pin es
   correcto (no hace falta subir nada).

---

## 4. Plan de migración por fases (APK 100 % sin root)

### Fase 0 — Preparación y CI (sin cambios funcionales)

- Añadir `no-root` al trigger del workflow; commitear el wrapper Gradle 8.7; borrar
  `android/app/src/main/assets/alpine/__pycache__/`.
- Definir estrategia de almacenamiento (hoy se asume `/data/media/0` vía su):
  **MediaStore/SAF** para leer/escribir `Music/Tidal`, o `MANAGE_EXTERNAL_STORAGE` si
  se quiere acceso irrestricto tipo reproductor local.
- Introducir interfaces para aislar el backend actual: `PlaybackEngine`,
  `AudioOutputBackend`, `AudioDecoder`, `TidalClient`, `LibraryRepository`. Así
  `ToffPlaybackService`/notificaciones no se tocan hasta la Fase 1.

### Fase 1 — Motor de reproducción nativo (adiós MPD, ALSA, su, chroot)

Archivos que tocará (propuestos):

- **Nuevos**:
  - `android/app/src/main/java/com/amlouwu7/toff/engine/PlaybackEngine.kt`
    (cola, shuffle/repeat, posición, seek — sustituye a MPD + al Python de
    `toff-daemon.sh`).
  - `android/app/src/main/java/com/amlouwu7/toff/engine/AudioDecoder.kt` (interfaz) +
    `FlacDecoder.kt` (MediaExtractor + MediaCodec `audio/flac` o libFLAC JNI;
    preservar 24/32‑bit con `ENCODING_PCM_24BIT_PACKED`/`FLOAT`),
    `Ac4Decoder.kt` (reutiliza el núcleo de `Ac4StreamServer`: recipes, dac4,
    sync‑wrap, normalización; se elimina solo la envoltura HTTP),
    `Mp4AacDecoder.kt` (`audio/mp4a-latm` para .m4a no‑Atmos).
  - `android/app/src/main/java/com/amlouwu7/toff/audio/AudioOutputBackend.kt`
    (interfaz) + `UsbDirectBackend.kt` (UAC1/UAC2 vía UsbManager + JNI, bulk OUT
    directo al DAC; Moondrop FreeDSP: negociación alt‑setting, 24/32‑bit, hasta
    384 kHz; UAC2 con feedback endpoint),
    `AudioTrackBackend.kt` (Android 14+/API 34: `AudioManager.getSupportedMixerAttributes()`
    → `setPreferredMixerAttributes(AudioMixerAttributes(..., MIXER_BEHAVIOR_BIT_PERFECT))`
    + `AudioTrack.setPreferredDevice(usbDevice)`; fallback AudioTrack al rate/bit depth
    de origen sin remuestrear).
  - `android/app/src/main/java/com/amlouwu7/toff/library/LibraryRepository.kt`
    (MediaStore/SAF sobre `Music/Tidal`).
- **Modificados**:
  - `ToffPlaybackService.kt`: fuera `sendMpdCmd`/`queryMpdInfo`/`fetchMpdArtBytes`/
    `pollLoop` MPD/`cleanupAlsaEngine`/`findSu`; dentro callbacks del engine. Se
    conservan notificación, MediaSession, seekbar y drift‑correction.
  - `ToffActionReceiver.kt`: enrutar PREV/TOGGLE/NEXT al engine en vez del socket
    :6600.
  - `Ac4StreamServer.kt`: extraer el núcleo de decodificación a `Ac4Decoder`; eliminar
    ServerSocket/handleClient/WAV‑streaming/`resolveReadableFile` con su.
  - `AndroidManifest.xml`: fuera `READ_EXTERNAL_STORAGE`; según estrategia, añadir
    `<uses-feature android:name="android.hardware.usb.host" required="false">` +
    `device_filter` para el DAC.
  - `.github/workflows/build-apk-private.yml`: añadir `no-root` al trigger; eliminar
    el paso "Bundle alpine scripts into APK assets".
  - `MainActivity.kt` (parcial): fuera arranque de TerminalSession y extracción de
    scripts/alpine; se conserva el andamiaje visual hasta la Fase 3.
- **Eliminados (al final de la fase o Fase 3/4)**: `assets/scripts/*.sh`,
  `assets/alpine/*`, `Ac4PcmDecoder.kt` (o su reciclado como base de decodificador).

### Fase 2 — Cliente TIDAL nativo (adiós tiddl/Python)

- ⚠️ **Punto crítico verificado sobre "OAuth Device Code"**: TIDAL sí tiene device
  flow (`link.tidal.com`, código de 4 dígitos), pero desde finales de 2025 los
  **tokens del device flow llegan degradados: nunca devuelven la entitulación
  Hi‑Res/master** (403 en streams HiRes). El flujo que sí da Hi‑Res/Atmos es
  **authorization code + PKCE (S256) vía navegador** — que es exactamente lo que ya
  usa `tidal-dl-runner.py` (`pkce_login()`) y lo que `MainActivity` espera
  (`login.tidal.com/authorize`).
  - **Recomendación**: PKCE con **Custom Tabs** (`androidx.browser`) o AppAuth
    (redirect por deep link/loopback), registrando la app en el developer portal de
    TIDAL. Ofrecer device code solo como alternativa de catálogo (sin Hi‑Res).
- **Tokens**: access/refresh token cifrados con **Android Keystore** (clave AES‑GCM no
  extraíble) + **DataStore/EncryptedFile**; rotación de refresh token; importación
  opcional del `auth.json`/`tiddl.json` existente.
- **API**: `openapi.tidal.com/v2` / `api.tidal.com/v1` — sesiones, items
  (tracks/álbumes/playlists/favoritos), listings, streams con calidad
  `HI_RES_LOSSLESS`/master. La descarga de **.m4a AC‑4 Atmos** requiere replicar los
  endpoints de download‑manifest que usa tiddl (la parte más frágil de
  reverse‑enginear; aislarla en `TidalDownloadApi` y mantener el filtro
  `atmos_filter=allow`).
- **DownloadManager**: `WorkManager` con progreso/notificación, escritura vía MediaStore
  en `Music/Tidal` con metadatos (resuelve además el acceso sin root de la Fase 1).
- Nuevos (propuestos): `tidal/TidalClient.kt`, `tidal/TidalAuth.kt` (PKCE),
  `tidal/TokenStore.kt` (Keystore+DataStore), `tidal/TidalDownloadApi.kt`,
  `tidal/DownloadManager.kt`.

### Fase 3 — UI nativa (adiós TerminalView/TUI)

- Pantalla *Now Playing*: carátula, título/artista/álbum, **seekbar** (ya soportado
  por MediaSession), badge de formato/procedencia ("FLAC 24‑bit • 96 kHz • USB
  bit‑perfect" / "AC‑4 Atmos" / "AudioTrack fallback") alimentado por el patrón
  `onFormatReady` de `Ac4PcmDecoder`.
- Biblioteca (tracks/álbumes/playlists/favoritos + búsqueda), gestor de descargas,
  login con Custom Tabs.
- Conservar identidad visual (negro `#000` / rojo `#E50914`), centro de control de
  notificaciones y la idea de barra rápida → botones Material.
- Eliminar: dependencia `terminal-view`, los 4 scripts, `assets/alpine/*`, todo rastro
  de `su`.
- Toca: `MainActivity.kt` (reescritura), `activity_main.xml`, nuevasActivities/fragments,
  `android/app/build.gradle.kts` (fuera jitpack/terminal-view).

### Fase 4 — Limpieza, pruebas y endurecimiento

- Sacar de la rama `install.sh`, `install.txt`, `termux/`, `alpine/` (o archivarlos en
  una rama `legacy-termux`).
- Manifest: fuera `READ_EXTERNAL_STORAGE` (usar MediaStore/SAF); fuera permisos que
  solo existían para el flujo root.
- Matriz de pruebas: FLAC 16/24‑bit, 44.1↔96/192 kHz, AC‑4 Atmos (probar las recipes
  en ≥2 OEMs), hot‑plug del DAC, bit‑perfect API 34 vs fallback, Doze/servicio en
  segundo plano, seek con drift.
- Bump de `versionCode/versionName` y changelog.

### Riesgos principales

1. **Claves vendor Dolby** (`dolby.*`, bitmasks `active-device` 8/1024): pueden variar
   por dispositivo/OEM → conservar el sistema de recipes/probing de `Ac4StreamServer`
   como red de seguridad.
2. **Endpoints de descarga TIDAL no oficiales** → aislarlos y prever fallback
   (streaming de calidad máxima).
3. **UAC2 por JNI** es lo más complejo (feedback sync, negociación de formatos): la
   Fase 1 puede arrancar con UAC1 + AudioTrack bit‑perfect y añadir UAC2 después.
4. **Bit‑perfect Android 14 es opt‑in del OEM** → detectar con
   `getSupportedMixerAttributes()` y comunicarlo en la UI.

---

## Apéndice — Referencias rápidas

- Puertos: MPD `6600` (chroot), Ac4StreamServer HTTP `6605` (WAV→MPD).
- Rutas root: `/data/local/alpine-tidal` (chroot), `/data/media/0/Music/Tidal`,
  `hires_client.txt` (token Hi‑Res de tiddl).
- Flujo actual de reproducción: MainActivity (TerminalView) → toff-entry.sh (su,
  Alpine) → toff-daemon.sh (chroot, mpd ALSA hw:DAC) → toff_ui.py (TUI/MPD) →
  notificación/MediaSession (ToffPlaybackService) → .m4a AC‑4 vía HTTP :6605.
- Verificación Gradle: `git merge-base --is-ancestor 5a843fe HEAD` → OK.
