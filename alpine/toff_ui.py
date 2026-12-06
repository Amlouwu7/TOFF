#!/usr/bin/env python3
import os, sys, tty, termios, select, socket, shutil, subprocess, time, re, glob
import json, threading, textwrap, urllib.request, urllib.parse

BG, BG_SEL = "\033[48;2;0;0;0m", "\033[48;2;32;8;12m"
RED, RED_DIM = "\033[38;2;235;35;55m", "\033[38;2;140;22;35m"
WHITE, GRAY = "\033[38;2;245;245;245m", "\033[38;2;135;135;140m"
BOLD, RST = "\033[1m", "\033[0m"
HLN, HBAR = "\u2500", "\u2501"
MDIR = "/tmp/termux_tmp/tidal_media"
COVER = f"{MDIR}/cover.jpg"
STATS_FILE = "/music/.toff_stats.json"
AC4_PREFIX = "http://127.0.0.1:6605/stream.wav?f="
_m4a_meta_cache = {}

def _ac4_stream_url(rel_path):
    if rel_path.lower().endswith(".m4a") and not rel_path.startswith("http://"):
        return AC4_PREFIX + urllib.parse.quote(rel_path, safe="")
    return rel_path

def _rel_from_mpd_file(raw_file):
    if raw_file.startswith(AC4_PREFIX):
        return urllib.parse.unquote(raw_file[len(AC4_PREFIX):].split("&", 1)[0])
    return raw_file

def _get_m4a_meta(rel_path):
    if rel_path in _m4a_meta_cache:
        return _m4a_meta_cache[rel_path]
    full = "/music/" + rel_path.lstrip("/")
    parts = rel_path.split("/")
    fallback_title = os.path.splitext(os.path.basename(rel_path))[0]
    fallback_album = parts[-2] if len(parts) >= 2 else ""
    fallback_artist = parts[-3] if len(parts) >= 3 else "Dolby Atmos"
    meta = {"Title": fallback_title, "Artist": fallback_artist, "Album": fallback_album, "Time": 0}
    try:
        from mutagen.mp4 import MP4
        audio = MP4(full)
        tags = audio.tags or {}
        if "\xa9nam" in tags and tags["\xa9nam"]:
            meta["Title"] = str(tags["\xa9nam"][0])
        if "\xa9ART" in tags and tags["\xa9ART"]:
            meta["Artist"] = str(tags["\xa9ART"][0])
        if "\xa9alb" in tags and tags["\xa9alb"]:
            meta["Album"] = str(tags["\xa9alb"][0])
        if getattr(audio, "info", None) and getattr(audio.info, "length", 0):
            meta["Time"] = int(round(audio.info.length))
    except Exception:
        pass
    _m4a_meta_cache[rel_path] = meta
    return meta
lyrics_cache = {}
batch_state = {"running": False, "cancel": False, "done": 0, "total": 0, "ok": 0, "skip": 0, "msg": "", "msg_until": 0.0}
cov_state = {"running": False, "cancel": False, "done": 0, "total": 0, "ok": 0, "skip": 0, "msg": "", "msg_until": 0.0}
cover_jobs = set()
cover_ready_for = ""

def mpd_cmd(*cmds):
    try:
        with socket.create_connection(("127.0.0.1", 6600), 5.0) as s:
            s.recv(256)
            body = ("command_list_begin\n" + "\n".join(cmds) + "\ncommand_list_end\n") if len(cmds) > 1 else (cmds[0] + "\n")
            s.sendall(body.encode())
            buf = bytearray()
            while True:
                chunk = s.recv(16384)
                if not chunk:
                    break
                buf.extend(chunk)
                if buf.endswith(b"OK\n") or b"\nOK\n" in buf or b"\nACK " in buf or buf.startswith(b"ACK "):
                    break
            out = []
            for ln in buf.decode("utf-8", errors="ignore").splitlines():
                if ln.startswith(("OK", "ACK")):
                    break
                out.append(ln)
            return out
    except Exception:
        return []

def read_flac_lyrics(path):
    try:
        with open(path, "rb") as f:
            if f.read(4) != b"fLaC": return ""
            while True:
                hdr = f.read(4)
                if len(hdr) < 4: break
                last, btype = (hdr[0] & 0x80) != 0, hdr[0] & 0x7F
                blen = int.from_bytes(hdr[1:4], "big")
                if btype == 4:
                    data = f.read(blen)
                    pos = 4 + int.from_bytes(data[:4], "little")
                    cnt = int.from_bytes(data[pos:pos+4], "little"); pos += 4
                    for _ in range(cnt):
                        clen = int.from_bytes(data[pos:pos+4], "little"); pos += 4
                        c = data[pos:pos+clen].decode("utf-8", "ignore"); pos += clen
                        if "=" in c:
                            k, v = c.split("=", 1)
                            if k.upper() in ("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS") and v.strip():
                                return v.strip()
                else:
                    f.seek(blen, 1)
                if last: break
    except Exception:
        pass
    return ""

def parse_lrc(raw):
    synced = []
    for ln in raw.splitlines():
        ts = list(re.finditer(r"\[(\d+):(\d+(?:\.\d+)?)\]", ln))
        if ts:
            txt = re.sub(r"\[[^\]]+\]", "", ln).strip()
            for m in ts:
                synced.append((int(m.group(1)) * 60.0 + float(m.group(2)), txt or "♪"))
    if synced:
        synced.sort(key=lambda x: x[0])
        return "synced", synced
    plain = [(0.0, ln.strip()) for ln in raw.splitlines()]
    return "plain", plain

def _fetch_lrclib_raw(title, artist, album, dur):
    if not title or not artist:
        return ""
    params = {"artist_name": artist, "track_name": title}
    if album:
        params["album_name"] = album
    if dur and int(dur) > 0:
        params["duration"] = int(dur)
    try:
        q = urllib.parse.urlencode(params)
        req = urllib.request.Request(f"https://lrclib.net/api/get?{q}", headers={"User-Agent": "TOFF/1.0"})
        with urllib.request.urlopen(req, timeout=5) as resp:
            data = json.loads(resp.read().decode("utf-8", "ignore"))
        raw = (data.get("syncedLyrics") or data.get("plainLyrics") or "").strip()
        if raw:
            return raw
    except Exception:
        pass
    try:
        q2 = urllib.parse.urlencode({"artist_name": artist, "track_name": title})
        req2 = urllib.request.Request(f"https://lrclib.net/api/search?{q2}", headers={"User-Agent": "TOFF/1.0"})
        with urllib.request.urlopen(req2, timeout=5) as resp2:
            arr = json.loads(resp2.read().decode("utf-8", "ignore"))
        if isinstance(arr, list):
            for item in arr:
                raw = (item.get("syncedLyrics") or item.get("plainLyrics") or "").strip()
                if raw:
                    return raw
    except Exception:
        pass
    return ""

def _fetch_worker(rel, title, artist, album, dur):
    raw = _fetch_lrclib_raw(title, artist, album, dur)
    if raw:
        lrc_p = os.path.splitext("/music/" + rel)[0] + ".lrc"
        try: open(lrc_p, "w", encoding="utf-8").write(raw)
        except Exception: pass
        mode, lines = parse_lrc(raw)
        lyrics_cache[rel] = {"status": "ready", "mode": mode, "lines": lines}
        return
    lyrics_cache[rel] = {"status": "none"}

def _cover_target_path(rel_file):
    full = "/music/" + rel_file
    folder = os.path.dirname(full)
    if os.path.abspath(folder) == "/music":
        return os.path.splitext(full)[0] + ".jpg"
    return os.path.join(folder, "cover.jpg")

def _find_local_cover(rel_file):
    full = "/music/" + rel_file
    base_jpg = os.path.splitext(full)[0] + ".jpg"
    if os.path.isfile(base_jpg):
        return base_jpg
    folder = os.path.dirname(full)
    if os.path.isdir(folder) and os.path.abspath(folder) != "/music":
        for name in ("cover.jpg", "cover.png", "folder.jpg", "folder.png", "front.jpg", "front.png", "album.jpg"):
            cand = os.path.join(folder, name)
            if os.path.isfile(cand):
                return cand
        for fn in sorted(os.listdir(folder)):
            if fn.lower().endswith((".jpg", ".jpeg", ".png")):
                return os.path.join(folder, fn)
    return ""

def _download_img_bytes(url):
    req = urllib.request.Request(url, headers={"User-Agent": "TOFF/1.2"})
    with urllib.request.urlopen(req, timeout=6) as resp:
        raw = resp.read()
    if raw[:3] == b"\xff\xd8\xff" or raw[:4] == b"\x89PNG":
        return raw
    return b""

def _fetch_cover_bytes(artist, album, title):
    queries = []
    if artist and album:
        queries.append(("album", f"{artist} {album}".strip()))
    if artist and title:
        queries.append(("track", f"{artist} {title}".strip()))
    elif title:
        queries.append(("track", title.strip()))
    if not queries:
        return b""
    # 1. Deezer API (álbum y luego canción)
    for ep, q_term in queries:
        try:
            q = urllib.parse.urlencode({"q": q_term, "limit": 3})
            req = urllib.request.Request(f"https://api.deezer.com/search/{ep}?{q}", headers={"User-Agent": "TOFF/1.2"})
            with urllib.request.urlopen(req, timeout=5) as resp:
                data = json.loads(resp.read().decode("utf-8", "ignore"))
            for item in data.get("data", []):
                src_obj = item if ep == "album" else (item.get("album") or {})
                img_url = src_obj.get("cover_big") or src_obj.get("cover_xl") or src_obj.get("cover_medium") or ""
                if img_url:
                    raw = _download_img_bytes(img_url)
                    if raw:
                        return raw
        except Exception:
            pass
    # 2. iTunes Search API (respaldo álbum y canción)
    for ep, q_term in queries:
        try:
            ent = "album" if ep == "album" else "song"
            q2 = urllib.parse.urlencode({"term": q_term, "entity": ent, "limit": 3})
            req2 = urllib.request.Request(f"https://itunes.apple.com/search?{q2}", headers={"User-Agent": "TOFF/1.2"})
            with urllib.request.urlopen(req2, timeout=5) as resp2:
                data2 = json.loads(resp2.read().decode("utf-8", "ignore"))
            for item in data2.get("results", []):
                art100 = item.get("artworkUrl100", "")
                if art100:
                    raw = _download_img_bytes(art100.replace("100x100bb", "600x600bb"))
                    if raw:
                        return raw
        except Exception:
            pass
    return b""

def _ensure_album_cover_file(rel_file, artist, album, title):
    existing = _find_local_cover(rel_file)
    if existing:
        return existing, False
    target = _cover_target_path(rel_file)
    raw = _fetch_cover_bytes(artist, album, title)
    if raw:
        try:
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(target, "wb") as f:
                f.write(raw)
            return target, True
        except Exception:
            pass
    return "", False

def _cover_bg_worker(rel_file, artist, album, title):
    global cover_ready_for
    try:
        path, _ = _ensure_album_cover_file(rel_file, artist, album, title)
        if path and os.path.isfile(path):
            os.makedirs(MDIR, exist_ok=True)
            shutil.copyfile(path, COVER)
            os.chmod(COVER, 0o644)
            cover_ready_for = rel_file
    except Exception:
        pass
    finally:
        cover_jobs.discard(rel_file)

def _batch_covers_worker(tracks):
    global cover_ready_for
    unique_albums = []
    seen = set()
    for tr in tracks:
        rel = tr.get("file", "")
        if not rel:
            continue
        tgt = _cover_target_path(rel)
        if tgt not in seen:
            seen.add(tgt)
            unique_albums.append((tgt, tr))
    total = len(unique_albums)
    cov_state.update({"running": True, "cancel": False, "done": 0, "total": total, "ok": 0, "skip": 0, "msg": "", "msg_until": 0.0})
    for idx, (tgt, tr) in enumerate(unique_albums):
        if cov_state["cancel"]:
            break
        rel = tr.get("file", "")
        if _find_local_cover(rel):
            cov_state["skip"] += 1
            cov_state["done"] = idx + 1
            continue
        path, created = _ensure_album_cover_file(
            rel,
            tr.get("Artist", ""),
            tr.get("Album", ""),
            tr.get("Title", ""),
        )
        if created and path:
            cov_state["ok"] += 1
            cur_now = get_status().get("file", "")
            if cur_now and _cover_target_path(cur_now) == tgt:
                try:
                    os.makedirs(MDIR, exist_ok=True)
                    shutil.copyfile(path, COVER)
                    os.chmod(COVER, 0o644)
                    cover_ready_for = cur_now
                except Exception:
                    pass
        cov_state["done"] = idx + 1
        time.sleep(0.15)
    was_canceled = cov_state["cancel"]
    ok, skip, done = cov_state["ok"], cov_state["skip"], cov_state["done"]
    prefix = "Cancelado" if was_canceled else "Listo"
    cov_state["msg"] = f"{prefix}: {ok} carátulas nuevas, {skip} ya locales ({done}/{total})"
    cov_state["msg_until"] = time.time() + 6.0
    cov_state["running"] = False
    cov_state["cancel"] = False

def toggle_batch_covers(queue):
    if cov_state["running"]:
        cov_state["cancel"] = True
        return
    if not queue:
        cov_state["msg"] = "Sin canciones en la playlist"
        cov_state["msg_until"] = time.time() + 4.0
        return
    threading.Thread(target=_batch_covers_worker, args=(list(queue),), daemon=True).start()

def _batch_lyrics_worker(tracks):
    total = len(tracks)
    batch_state.update({"running": True, "cancel": False, "done": 0, "total": total, "ok": 0, "skip": 0, "msg": "", "msg_until": 0.0})
    for idx, tr in enumerate(tracks):
        if batch_state["cancel"]:
            break
        rel = tr.get("file", "")
        if not rel:
            batch_state["done"] = idx + 1
            continue
        base = os.path.splitext("/music/" + rel)[0]
        has_local = any(os.path.exists(base + ext) for ext in (".lrc", ".txt")) or bool(read_flac_lyrics("/music/" + rel))
        if has_local:
            batch_state["skip"] += 1
            batch_state["done"] = idx + 1
            continue
        raw = _fetch_lrclib_raw(
            tr.get("Title", ""),
            tr.get("Artist", ""),
            tr.get("Album", ""),
            float(tr.get("duration", tr.get("Time", 0)) or 0),
        )
        if raw:
            try: open(base + ".lrc", "w", encoding="utf-8").write(raw)
            except Exception: pass
            mode, lines = parse_lrc(raw)
            lyrics_cache[rel] = {"status": "ready", "mode": mode, "lines": lines}
            batch_state["ok"] += 1
        else:
            lyrics_cache[rel] = {"status": "none"}
        batch_state["done"] = idx + 1
        time.sleep(0.15)
    was_canceled = batch_state["cancel"]
    ok, skip, done = batch_state["ok"], batch_state["skip"], batch_state["done"]
    prefix = "Cancelado" if was_canceled else "Listo"
    batch_state["msg"] = f"{prefix}: {ok} letras descargadas, {skip} ya locales ({done}/{total})"
    batch_state["msg_until"] = time.time() + 6.0
    batch_state["running"] = False
    batch_state["cancel"] = False

def toggle_batch_lyrics(queue):
    if batch_state["running"]:
        batch_state["cancel"] = True
        return
    if not queue:
        batch_state["msg"] = "Sin canciones en la playlist"
        batch_state["msg_until"] = time.time() + 4.0
        return
    threading.Thread(target=_batch_lyrics_worker, args=(list(queue),), daemon=True).start()

def get_lyrics(rel, st):
    if not rel: return {"status": "none"}
    if rel in lyrics_cache: return lyrics_cache[rel]
    base = os.path.splitext("/music/" + rel)[0]
    for ext in (".lrc", ".txt"):
        if os.path.exists(base + ext):
            try:
                mode, lines = parse_lrc(open(base + ext, encoding="utf-8", errors="ignore").read())
                lyrics_cache[rel] = {"status": "ready", "mode": mode, "lines": lines}
                return lyrics_cache[rel]
            except Exception: pass
    emb = read_flac_lyrics("/music/" + rel)
    if emb:
        mode, lines = parse_lrc(emb)
        lyrics_cache[rel] = {"status": "ready", "mode": mode, "lines": lines}
        return lyrics_cache[rel]
    lyrics_cache[rel] = {"status": "loading"}
    threading.Thread(target=_fetch_worker, args=(rel, st.get("Title", ""), st.get("Artist", ""), st.get("Album", ""), float(st.get("duration", st.get("Time", 0)) or 0)), daemon=True).start()
    return lyrics_cache[rel]

def _mpd_fetch_art(cmd, rel_file):
    off, buf = 0, bytearray()
    with socket.create_connection(("127.0.0.1", 6600), 0.8) as s:
        s.recv(128)
        while True:
            s.sendall(f'{cmd} "{rel_file}" {off}\n'.encode())
            f = s.makefile("rb")
            n = 0
            while True:
                ln = f.readline()
                if not ln or ln[:2] in (b"OK", b"AC"):
                    break
                if ln.startswith(b"binary:"):
                    n = int(ln.split(b":")[1])
                    break
            if not n:
                break
            buf += f.read(n)
            f.readline()
            f.readline()
            off += n
    return bytes(buf)

def ensure_cover(rel_file, st=None):
    os.makedirs(MDIR, exist_ok=True)
    if not rel_file:
        return ""
    local_cov = _find_local_cover(rel_file)
    if local_cov:
        try:
            shutil.copyfile(local_cov, COVER)
            os.chmod(COVER, 0o644)
            return COVER
        except Exception:
            pass
    for cmd in ("readpicture", "albumart"):
        try:
            data = _mpd_fetch_art(cmd, rel_file)
            if data:
                with open(COVER, "wb") as out:
                    out.write(data)
                os.chmod(COVER, 0o644)
                return COVER
        except Exception:
            pass
    try:
        if os.path.exists(COVER):
            os.remove(COVER)
    except Exception:
        pass
    if st and rel_file not in cover_jobs:
        cover_jobs.add(rel_file)
        threading.Thread(
            target=_cover_bg_worker,
            args=(rel_file, st.get("Artist", ""), st.get("Album", ""), st.get("Title", "")),
            daemon=True,
        ).start()
    return ""

def dac_info(st=None):
    st = st or {}
    if st.get("file", "").lower().endswith(".m4a"):
        return "Dolby Atmos AC-4 • 48 kHz • Bit-Perfect: ACTIVO"
    mpd_audio = st.get("audio", "")
    mpd_rate, mpd_bits = 0, 0
    if ":" in mpd_audio:
        parts = mpd_audio.split(":")
        try:
            mpd_rate = int(parts[0])
            mpd_bits = int(parts[1])
        except Exception:
            pass
    for p in sorted(glob.glob("/proc/asound/card*/stream0")):
        try:
            txt = open(p, encoding="utf-8", errors="ignore").read()
            pb = txt.split("Capture:")[0]
            if "Status: Running" in pb:
                card_dir = os.path.dirname(p)
                is_usb = os.path.exists(os.path.join(card_dir, "usbid")) or ("USB Audio" in pb)
                m_alt = re.search(r"Status:\s*Running[\s\S]*?Altset\s*=\s*(\d+)", pb)
                bits = ""
                if m_alt:
                    alt = m_alt.group(1)
                    m_blk = re.search(rf"Altset\s+{alt}\b([\s\S]*?)(?:Altset\s+\d+\b|$)", pb)
                    if m_blk:
                        mb = re.search(r"Bits:\s*(\d+)", m_blk.group(1)) or re.search(r"Format:\s*S(\d+)", m_blk.group(1))
                        if mb:
                            bits = mb.group(1)
                if not bits:
                    mb = re.search(r"Bits:\s*(\d+)", pb) or re.search(r"Format:\s*S(\d+)", pb)
                    if mb:
                        bits = mb.group(1)
                m_rate = re.search(r"Momentary freq\s*=\s*(\d+)", pb) or re.search(r"Rates?:\s*(\d+)", pb)
                rate = int(m_rate.group(1)) if m_rate else mpd_rate
                b_str = f"{bits}-bit" if bits else (f"{mpd_bits}-bit" if mpd_bits else "FLAC")
                r_str = f"{rate/1000:g} kHz" if rate else ""
                same_rate = (not mpd_rate or not rate or abs(mpd_rate - rate) <= 100)
                bp = "ACTIVO" if (is_usb and same_rate) else "INACTIVO"
                mid = f"{b_str} • {r_str}" if r_str else b_str
                return f"{mid} • Bit-Perfect: {bp}"
        except Exception:
            pass
    if mpd_rate or mpd_bits:
        b_str = f"{mpd_bits}-bit" if mpd_bits else "FLAC"
        r_str = f"{mpd_rate/1000:g} kHz" if mpd_rate else ""
        mid = f"{b_str} • {r_str}" if r_str else b_str
        return f"{mid} • Bit-Perfect: INACTIVO"
    return "FLAC • Bit-Perfect: INACTIVO"

def sync_media_notif(state, st, cfile, has_art):
    try:
        os.makedirs(MDIR, exist_ok=True)
        os.chmod(MDIR, 0o777)
        mp = {"play": "Playing", "pause": "Paused"}.get(state, "Stopped")
        title = st.get("Title") or (os.path.basename(cfile) if cfile else "")
        artist = st.get("Artist") or "TOFF"
        album = st.get("Album") or ""
        info = dac_info(st)
        base = f"{artist} • {album}" if album else artist
        sub = f"{base} | {info}"
        art_ext = ""
        if has_art and os.path.exists(COVER):
            try:
                from PIL import Image
                tmp_cov = f"{COVER}.tmp"
                Image.open(COVER).convert("RGB").resize((256, 256)).save(tmp_cov, "JPEG", quality=85)
                os.chmod(tmp_cov, 0o644)
                os.replace(tmp_cov, COVER)
            except Exception:
                try:
                    os.chmod(COVER, 0o644)
                except Exception:
                    pass
            art_ext = "/data/data/com.termux/files/usr/tmp/tidal_media/cover.jpg"
        open(f"{MDIR}/status", "w", encoding="utf-8").write(mp)
        open(f"{MDIR}/title", "w", encoding="utf-8").write(title)
        open(f"{MDIR}/sub", "w", encoding="utf-8").write(sub)
        open(f"{MDIR}/art", "w", encoding="utf-8").write(art_ext)
        open(f"{MDIR}/upd", "w", encoding="utf-8").write("1")
    except Exception:
        pass

def render_art(path, w, h):
    if path and os.path.exists(path):
        try:
            from PIL import Image
            im = Image.open(path).convert("RGB").resize((w, h * 2), Image.Resampling.LANCZOS); px = im.load()
            return ["".join(f"\033[38;2;{px[x,y][0]};{px[x,y][1]};{px[x,y][2]}m\033[48;2;{px[x,y+1][0]};{px[x,y+1][1]};{px[x,y+1][2]}m\u2580" for x in range(w)) + RST + BG for y in range(0, h * 2, 2)]
        except Exception: pass
    hln = HLN * (w - 2)
    return [f"{RED}\u256d{hln}\u256e{BG}", f"{RED}\u2502{WHITE}{BOLD}{'TIDAL'.center(w-2)}{RED}\u2502{BG}", f"{RED}\u2502{RED}{'OFFLINE'.center(w-2)}{RED}\u2502{BG}", f"{RED}\u2502{GRAY}{'FLAC'.center(w-2)}{RED}\u2502{BG}", f"{RED}\u2502{RED}{'● ● ●'.center(w-2)}{RED}\u2502{BG}", f"{RED}\u2502{WHITE}{'HI-RES'.center(w-2)}{RED}\u2502{BG}", f"{RED}\u2570{hln}\u256f{BG}"][:h]

def _flush_recap_seconds(sec):
    if sec <= 0:
        return
    try:
        data = {}
        if os.path.exists(STATS_FILE):
            with open(STATS_FILE, "r", encoding="utf-8") as f:
                data = json.load(f)
        data["recap_seconds"] = float(data.get("recap_seconds", 0.0)) + float(sec)
        if "last_recap" not in data:
            data["last_recap"] = ""
        os.makedirs(os.path.dirname(STATS_FILE), exist_ok=True)
        tmp_p = STATS_FILE + ".tmp"
        with open(tmp_p, "w", encoding="utf-8") as f:
            json.dump(data, f)
        os.replace(tmp_p, STATS_FILE)
        try:
            os.chmod(STATS_FILE, 0o666)
        except Exception:
            pass
    except Exception:
        pass

def fmt_t(sec):
    try: s = max(0, int(float(sec))); return f"{s//60:02d}:{s%60:02d}"
    except Exception: return "00:00"

def trunc(s, n):
    return "" if n <= 0 else (s if len(s) <= n else s[:max(1, n - 1)] + "…")

def _enrich_track(d):
    raw_f = d.get("file", "")
    if not raw_f:
        return d
    rel_f = _rel_from_mpd_file(raw_f)
    d["stream_file"] = raw_f
    d["file"] = rel_f
    if rel_f.lower().endswith(".m4a"):
        mt = _get_m4a_meta(rel_f)
        if not d.get("Title"): d["Title"] = mt["Title"]
        if not d.get("Artist"): d["Artist"] = mt["Artist"]
        if not d.get("Album"): d["Album"] = mt["Album"]
        if not d.get("Time") and mt["Time"]: d["Time"] = str(mt["Time"])
    return d

def get_status():
    d = {}
    for ln in mpd_cmd("status", "currentsong"):
        if ": " in ln: k, v = ln.split(": ", 1); d[k] = v
    return _enrich_track(d)

_q_cache = (None, [])

def get_queue(pl_ver=None):
    global _q_cache
    if pl_ver is not None and _q_cache[0] == pl_ver and _q_cache[1]:
        return _q_cache[1]
    items, cur = [], {}
    for ln in mpd_cmd("playlistinfo"):
        if ln.startswith("file: "):
            if cur: items.append(_enrich_track(cur))
            cur = {"file": ln[6:]}
        elif ": " in ln: k, v = ln.split(": ", 1); cur[k] = v
    if cur: items.append(_enrich_track(cur))
    if pl_ver is not None and items:
        _q_cache = (pl_ver, items)
    return items

def _sync_ac4_queue():
    global _q_cache
    q = get_queue()
    if not q:
        mpd_cmd("update")
        time.sleep(0.5)
        all_f = [ln[6:] for ln in mpd_cmd("listall") if ln.startswith("file: ")]
        if all_f:
            cmds = ["clear"] + [f'add "{_ac4_stream_url(f).replace(chr(34), chr(92)+chr(34))}"' for f in all_f]
            mpd_cmd(*cmds)
        _q_cache = (None, [])
        return get_queue()
    cmds = []
    for idx, tr in enumerate(q):
        sf = tr.get("stream_file", "")
        rf = tr.get("file", "")
        if rf.lower().endswith(".m4a") and not sf.startswith(AC4_PREFIX):
            u = _ac4_stream_url(rf).replace('"', '\"')
            cmds.append(f"delete {idx}")
            cmds.append(f'addid "{u}" {idx}')
    if cmds:
        mpd_cmd(*cmds)
        _q_cache = (None, [])
        return get_queue()
    return q

def build_upcoming(queue, cur_pos, shuf, rep, next_id):
    up = []
    if not queue: return up
    if shuf:
        for i, tr in enumerate(queue):
            if next_id and tr.get("Id") == next_id:
                up.append((i, tr, "SIG.")); break
        for i, tr in enumerate(queue):
            if i != cur_pos and (not next_id or tr.get("Id") != next_id):
                up.append((i, tr, "RND"))
    else:
        start = (cur_pos + 1) if cur_pos >= 0 else 0
        for k, i in enumerate(range(start, len(queue))):
            up.append((i, queue[i], f"+{k+1}"))
        if rep and cur_pos >= 0:
            for i in range(0, cur_pos + 1):
                up.append((i, queue[i], "LOOP"))
    return up

def main():
    fd = sys.stdin.fileno(); old = termios.tcgetattr(fd)
    sys.stdout.write("\033[?1049h\033[?25l\033[?1000h\033[?1006h"); sys.stdout.flush()
    sel, scroll, nsel, nscr, loff, filt = 0, 0, 0, 0, 0, ""
    srch, view, lfile, art, lnotif, has_cov = False, "list", "", [], None, False
    session_songs, quit_by_q = 0, False
    track_play_sec, track_counted = 0.0, False
    last_tick, last_state, last_track, last_el = time.monotonic(), "", "", 0.0
    pending_recap_sec, last_flush = 0.0, time.monotonic()
    q = _sync_ac4_queue()
    try:
        tty.setraw(fd)
        while True:
            cols, rows = shutil.get_terminal_size((60, 30))
            st = get_status(); state, cfile = st.get("state", "stop"), st.get("file", "")
            cpos, vol = int(st.get("Pos", -1)), st.get("volume", "100")
            el, dur = float(st.get("elapsed", 0) or 0), float(st.get("duration", st.get("Time", 0)) or 0)
            shuf, rep, nid = st.get("random", "0") == "1", st.get("repeat", "0") == "1", st.get("nextsongid", "")
            now_t = time.monotonic()
            dt = max(0.0, now_t - last_tick)
            last_tick = now_t
            if cfile != last_track:
                if last_state == "play" and last_track and not track_counted and track_play_sec >= 5.0:
                    session_songs += 1
                track_play_sec, track_counted = 0.0, False
                last_track, last_el = cfile, el
            if state == "play" and cfile:
                if last_state == "play":
                    d_el = el - last_el
                    step = d_el if (0.0 < d_el < 5.0) else (dt if dt < 5.0 else 0.0)
                else:
                    step = dt if dt < 5.0 else 0.0
                pending_recap_sec += step
                track_play_sec += step
                thresh = min(30.0, dur * 0.5) if dur > 0 else 15.0
                if not track_counted and track_play_sec >= thresh:
                    session_songs += 1
                    track_counted = True
            elif last_state == "play" and state == "stop" and last_track and not track_counted and track_play_sec >= 5.0:
                session_songs += 1
                track_counted = True
            last_state, last_el = state, el
            if pending_recap_sec >= 5.0 and (now_t - last_flush) >= 5.0:
                _flush_recap_seconds(pending_recap_sec)
                pending_recap_sec, last_flush = 0.0, now_t
            global cover_ready_for
            if cfile != lfile:
                lfile, loff, cover_ready_for = cfile, 0, ""
                cov = ensure_cover(cfile, st)
                has_cov = bool(cov)
                art = render_art(cov, 14, 7)
            elif cover_ready_for and cover_ready_for == cfile and os.path.exists(COVER):
                cover_ready_for = ""
                has_cov = True
                art = render_art(COVER, 14, 7)
            nk = (state, cfile, st.get("Title", ""), st.get("Artist", ""), has_cov, dac_info(st))
            if nk != lnotif: lnotif = nk; sync_media_notif(state, st, cfile, has_cov)
            vis = [(i, t) for i, t in enumerate(q) if not filt or filt.lower() in (t.get("Title", "") + t.get("Artist", "") + t.get("file", "")).lower()]
            if sel >= len(vis): sel = max(0, len(vis) - 1)
            up = build_upcoming(q, cpos, shuf, rep, nid)
            if nsel >= len(up): nsel = max(0, len(up) - 1)
            hb, wi = [], max(20, cols - 2)
            cov_lbl = f"↓ {cov_state['done']}/{cov_state['total']}" if cov_state["running"] else "↓ Carátulas"
            cov_plain = f"[{cov_lbl}]"
            cov_styled = f"{BG_SEL + RED + BOLD if cov_state['running'] else BG + WHITE}{cov_plain}{BG}{RED}"
            rem_top = max(0, wi - 1 - len(cov_plain))
            buf = [f"\033[H{BG}{RED}\u256d{HLN}{cov_styled}{HLN*rem_top}\u256e\033[K\r\n"]
            hb.append((1, 3, 2 + len(cov_plain), ("btn", "dlcovers")))
            ttl = st.get("Title") or (os.path.basename(cfile) if cfile else "Sin reproduccion")
            sl = f"{RED}▶ PLAY" if state == "play" else (f"{GRAY}❚❚ PAUSA" if state == "pause" else f"{GRAY}■ STOP")
            meta = [f"{sl}  {GRAY}Vol: {WHITE}{BOLD}{vol}%", f"{WHITE}{BOLD}{ttl}", f"{RED}{st.get('Artist', 'FreeDSP Bit-Perfect')}", f"{GRAY}{st.get('Album', '/sdcard/Music/Tidal')}", f"{RED_DIM}{dac_info(st)}", f"{GRAY}Pistas:{WHITE}{len(q)} {GRAY}| Rnd(r):{'ON' if shuf else 'OFF'} Loop(A):{'ON' if rep else 'OFF'}", f"{GRAY}Enter p r:Rnd A:Loop z:Sig l:Let / q"]
            tw = max(10, wi - 17)
            for i in range(7):
                al = art[i] if i < len(art) else " " * 14
                pl = re.sub(r"\033\[[0-9;]*m", "", meta[i])
                rm = meta[i] if len(pl) <= tw else f"{WHITE}{trunc(pl, tw)}"
                buf.append(f"{BG}{RED}\u2502 {al}  {rm}{BG}{' '*max(0, tw - len(re.sub(r'\033\[[0-9;]*m', '', rm)))}{RED}\u2502\033[K\r\n")
            buf.append(f"{BG}{RED}\u2570{HLN*wi}\u256f\033[K\r\n")
            tl, tr = fmt_t(el), fmt_t(dur); bw = max(10, cols - len(tl) - len(tr) - 4)
            fl = int(bw * min(1.0, el / dur)) if dur > 0 else 0
            buf.append(f"{BG} {WHITE}{tl} {RED}{HBAR*fl}{GRAY}{HLN*(bw-fl)} {GRAY}{tr} \033[K\r\n")
            btns = [("⏮", "prev"), ("⏯", "pause"), ("⏭", "next"), ("V-", "vdown"), ("V+", "vup"), ("Rnd", "shuf"), ("Lop", "rep"), ("Let", "lyrics"), ("↓L", "dllyrics"), ("Sig", "nextq"), ("/", "find")]
            cx, bl = 2, f"{BG} "
            for lb, ac in btns:
                av = (ac == "shuf" and shuf) or (ac == "rep" and rep) or (ac == "lyrics" and view == "lyrics") or (ac == "dllyrics" and batch_state["running"]) or (ac == "nextq" and view == "next") or (ac == "find" and (srch or filt))
                bl += f"{BG_SEL + RED + BOLD if av else BG + WHITE}[{lb}]{BG} "
                hb.append((11, cx, cx + len(lb) + 1, ("btn", ac))); cx += len(lb) + 3
            buf.append(bl + "\033[K\r\n")
            if srch or filt:
                buf.append(f"{BG} {RED}Filtro:{WHITE} {filt}{'\u2588' if srch else ''} {RED}[X] {GRAY}(Borrar vacio sale)\033[K\r\n")
                hb.append((12, 1, cols, ("cfind",)))
            elif cov_state["running"]:
                prog = f"Descargando carátulas: {cov_state['done']}/{cov_state['total']} ({cov_state['ok']} nuevas) · [↓ Carátulas] cancelar"
                buf.append(f"{BG} {RED}{BOLD}{trunc(prog, max(10, cols - 2))}\033[K\r\n")
            elif batch_state["running"]:
                prog = f"Descargando letras: {batch_state['done']}/{batch_state['total']} ({batch_state['ok']} ok) · [↓L] cancelar"
                buf.append(f"{BG} {RED}{BOLD}{trunc(prog, max(10, cols - 2))}\033[K\r\n")
            elif time.time() < cov_state["msg_until"] and cov_state["msg"]:
                buf.append(f"{BG} {WHITE}{trunc(cov_state['msg'], max(10, cols - 2))}\033[K\r\n")
            elif time.time() < batch_state["msg_until"] and batch_state["msg"]:
                buf.append(f"{BG} {WHITE}{trunc(batch_state['msg'], max(10, cols - 2))}\033[K\r\n")
            else: buf.append(f"{BG}{RED_DIM}{HLN*cols}\033[K\r\n")
            lh = max(3, rows - 13)
            if view == "lyrics":
                ld = get_lyrics(cfile, st); stl = ld.get("status", "none")
                if stl != "ready":
                    msg = "Buscando letra..." if stl == "loading" else "Sin letra disponible (pulsa l)"
                    for idx in range(lh): buf.append(f"{BG}{GRAY + msg.center(cols) if idx == lh // 2 else ''}\033[K\r\n")
                else:
                    md, rl = ld["mode"], ld["lines"]; ai = 0
                    if md == "synced":
                        for i, (ts, _) in enumerate(rl):
                            if ts <= el + 0.25: ai = i
                            else: break
                    wl = [(i, ts, p) for i, (ts, tx) in enumerate(rl) for p in (textwrap.wrap(tx, max(12, cols - 6)) or [""])]
                    arw = next((k for k, (i, _, _) in enumerate(wl) if i == ai), 0)
                    top = max(0, arw - lh // 2) if md == "synced" else max(0, min(loff, max(0, len(wl) - lh)))
                    for idx in range(lh):
                        wi2 = top + idx
                        if wi2 < len(wl):
                            oi, ts, tx = wl[wi2]; isa = (md == "synced" and oi == ai)
                            buf.append(f"{BG_SEL if isa else BG}{RED + ' ▶ ' if isa else '   '}{WHITE + BOLD if isa else (GRAY if md == 'synced' and oi < ai else WHITE)}{tx}\033[K\r\n")
                            if md == "synced": hb.append((13 + idx, 1, cols, ("seek", ts)))
                        else: buf.append(f"{BG}\033[K\r\n")
            elif view == "next":
                mt = "Aleatorio (r)" if shuf else ("Bucle (A)" if rep else "Orden normal")
                buf.append(f"{BG_SEL} {RED}{BOLD}SIGUIENTES ({len(up)}) {GRAY}| {mt} (z volver)\033[K\r\n")
                uh = max(2, lh - 1)
                if not up:
                    for idx in range(uh): buf.append(f"{BG}{GRAY + 'Fin de playlist (pulsa A para bucle)'.center(cols) if idx == uh // 2 else ''}\033[K\r\n")
                else:
                    if nsel < nscr: nscr = nsel
                    if nsel >= nscr + uh: nscr = nsel - uh + 1
                    for idx in range(uh):
                        vi = nscr + idx
                        if vi < len(up):
                            qi, tr, bg2 = up[vi]; iss = (vi == nsel)
                            tt, ar, du = tr.get("Title") or os.path.basename(tr.get("file", "")), tr.get("Artist", ""), fmt_t(tr.get("Time", 0))
                            lt = trunc(f"{tt} - {ar}" if ar else tt, max(8, cols - len(du) - len(bg2) - 8))
                            buf.append(f"{BG_SEL if iss else BG} {RED + BOLD if vi == 0 else GRAY}[{bg2}] {WHITE + BOLD if iss else WHITE}{lt}{BG_SEL if iss else BG}{' '*max(1, cols - len(lt) - len(du) - len(bg2) - 6)}{GRAY}{du} \033[K\r\n")
                            hb.append((14 + idx, 1, cols, ("ntr", vi, qi)))
                        else: buf.append(f"{BG}\033[K\r\n")
            else:
                uh = max(2, lh - 1)
                if sel < scroll: scroll = sel
                if sel >= scroll + uh: scroll = sel - uh + 1
                nw = max(3, len(str(max(1, len(q)))))
                if vis:
                    v_ini, v_fin = scroll + 1, min(len(vis), scroll + uh)
                    extra = f" de {len(q)}" if filt else ""
                    hdr_r = f"Rango {v_ini}-{v_fin}"
                    hdr_l = f" LISTA {sel + 1:0{nw}d}/{len(vis):0{nw}d}{extra}"
                    buf.append(f"{BG_SEL} {RED}{BOLD}{hdr_l.strip()}{GRAY} | {hdr_r}\033[K\r\n")
                else:
                    buf.append(f"{BG_SEL} {RED}{BOLD}LISTA 0/{len(q)} {GRAY}| Sin coincidencias\033[K\r\n")
                for idx in range(uh):
                    vi = scroll + idx
                    if vi < len(vis):
                        qi, tr = vis[vi]; isp, iss = (qi == cpos), (vi == sel)
                        num_s = f"{qi + 1:0{nw}d}. "
                        tt, ar, du = tr.get("Title") or os.path.basename(tr.get("file", "")), tr.get("Artist", ""), fmt_t(tr.get("Time", 0))
                        lt = trunc(f"{tt} - {ar}" if ar else tt, max(8, cols - len(num_s) - len(du) - 4))
                        pad = " " * max(1, cols - len(num_s) - len(lt) - len(du) - 3)
                        ncol = RED if isp else GRAY
                        tcol = (RED + BOLD) if isp else ((WHITE + BOLD) if iss else WHITE)
                        buf.append(f"{BG_SEL if iss else BG}{RED + '▶ ' if isp else '  '}{ncol}{num_s}{tcol}{lt}{BG_SEL if iss else BG}{pad}{GRAY}{du} \033[K\r\n")
                        hb.append((14 + idx, 1, cols, ("tr", vi, qi)))
                    else: buf.append(f"{BG}\033[K\r\n")
            if buf:
                buf[-1] = buf[-1].rstrip("\r\n")
            sys.stdout.write("".join(buf)); sys.stdout.flush()
            if not select.select([fd], [], [], 0.3)[0]: continue
            ch = os.read(fd, 32)
            if ch.startswith(b"\033[<"):
                m = re.match(rb"\033\[<(\d+);(\d+);(\d+)([Mm])", ch)
                if m:
                    bc, mx, my, mt = int(m.group(1)), int(m.group(2)), int(m.group(3)), m.group(4)
                    if bc in (64, 65):
                        d = -3 if bc == 64 else 3
                        if view == "lyrics": loff = max(0, loff + d)
                        elif view == "next": nsel = max(0, min(max(0, len(up) - 1), nsel + d))
                        else: sel = max(0, min(max(0, len(vis) - 1), sel + d))
                    elif bc == 0 and mt == b"M":
                        for hr, x1, x2, pl in hb:
                            if my == hr and x1 <= mx <= x2:
                                if pl[0] == "btn":
                                    a = pl[1]
                                    if a == "prev": mpd_cmd("previous")
                                    elif a == "pause": mpd_cmd("pause")
                                    elif a == "next": mpd_cmd("next")
                                    elif a == "vdown": mpd_cmd("volume -5")
                                    elif a == "vup": mpd_cmd("volume +5")
                                    elif a == "shuf": ns = 0 if shuf else 1; mpd_cmd(f"random {ns}"); (mpd_cmd("play") if ns and state != "play" and q else None)
                                    elif a == "rep": nr = 0 if rep else 1; mpd_cmd(f"repeat {nr}", "single 0"); (mpd_cmd("play") if nr and state == "stop" and q else None)
                                    elif a == "lyrics": view = "lyrics" if view != "lyrics" else "list"
                                    elif a == "dllyrics": toggle_batch_lyrics(q)
                                    elif a == "dlcovers": toggle_batch_covers(q)
                                    elif a == "nextq": view = "next" if view != "next" else "list"; nsel = nscr = 0
                                    elif a == "find":
                                        if srch or filt: srch, filt = False, ""
                                        else: view, srch = "list", True
                                elif pl[0] == "cfind": srch, filt = False, ""
                                elif pl[0] == "seek": mpd_cmd(f"seekcur {pl[1]:.2f}")
                                elif pl[0] == "ntr":
                                    if nsel == pl[1]: mpd_cmd(f"play {pl[2]}"); view = "list"
                                    else: nsel = pl[1]
                                elif pl[0] == "tr":
                                    if sel == pl[1]: mpd_cmd(f"play {pl[2]}")
                                    else: sel = pl[1]
                                break
                continue
            if srch:
                if ch in (b"\r", b"\n"): srch = False
                elif ch in (b"\x1b", b"\x1b\x1b"): filt, srch = "", False
                elif ch in (b"\x7f", b"\x08", b"\x1b[3~"):
                    if filt: filt = filt[:-1]
                    else: srch = False
                elif ch == b"/" and not filt: srch = False
                elif len(ch) == 1 and 32 <= ch[0] <= 126: filt += ch.decode()
                continue
            if ch in (b"q", b"Q"): quit_by_q = True; break
            elif ch in (b"r", b"R"): ns = 0 if shuf else 1; mpd_cmd(f"random {ns}"); (mpd_cmd("play") if ns and state != "play" and q else None)
            elif ch in (b"a", b"A"): nr = 0 if rep else 1; mpd_cmd(f"repeat {nr}", "single 0"); (mpd_cmd("play") if nr and state == "stop" and q else None)
            elif ch in (b"z", b"Z"): view = "next" if view != "next" else "list"; nsel = nscr = 0
            elif ch in (b"l", b"L"): view = "lyrics" if view != "lyrics" else "list"
            elif ch in (b"d", b"D"): toggle_batch_lyrics(q)
            elif ch in (b"c", b"C"): toggle_batch_covers(q)
            elif ch in (b"\033[A", b"k"):
                if view == "lyrics": loff = max(0, loff - 1)
                elif view == "next": nsel = max(0, nsel - 1)
                else: sel = max(0, sel - 1)
            elif ch in (b"\033[B", b"j"):
                if view == "lyrics": loff += 1
                elif view == "next": nsel = min(max(0, len(up) - 1), nsel + 1)
                else: sel = min(max(0, len(vis) - 1), sel + 1)
            elif ch in (b"\r", b"\n"):
                if view == "list" and vis: mpd_cmd(f"play {vis[sel][0]}")
                elif view == "next" and up: mpd_cmd(f"play {up[nsel][0]}"); view = "list"
            elif ch in (b" ", b"p", b"P"): mpd_cmd("pause")
            elif ch in (b"n", b"N", b">"): mpd_cmd("next")
            elif ch in (b"b", b"B", b"<"): mpd_cmd("previous")
            elif ch in (b"9", b"-"): mpd_cmd("volume -5")
            elif ch in (b"0", b"+", b"="): mpd_cmd("volume +5")
            elif ch == b"/": view, srch = "list", True
            elif ch in (b"\x7f", b"\x08") and filt: filt = filt[:-1]; srch = True
            elif ch in (b"\x1b", b"\x1b\x1b"):
                if filt: filt = ""
                elif view != "list": view = "list"
            elif ch in (b"u", b"U"): mpd_cmd("update"); time.sleep(0.5); mpd_cmd("clear", 'add ""'); q = get_queue()
    finally:
        _flush_recap_seconds(pending_recap_sec)
        termios.tcsetattr(fd, termios.TCSADRAIN, old)
        sys.stdout.write("\033[?1006l\033[?1000l\033[?25h\033[?1049l"); sys.stdout.flush()
        if quit_by_q:
            print(f"Canciones escuchadas: {session_songs}")

if __name__ == "__main__":
    main()
