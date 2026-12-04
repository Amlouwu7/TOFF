#!/usr/bin/env python3
import base64, errno, fcntl, hashlib, json, os, pty, re, secrets, subprocess, sys, termios, time, urllib.error, urllib.parse, urllib.request

ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[a-zA-Z]")
ERR_RE = re.compile(
    r"API Error:\s*Album\s*\[(\d+)\]\s*not found,\s*404/\d+\s*\(Track:\s*(.+?)\s*\(ID:\s*(\d+)\),\s*Album ID:\s*(\d+)\)"
)
PL_RE = re.compile(r"tidal\.com/(?:browse/)?playlist/([0-9a-fA-F-]{36})")

def http_json(url, headers=None, timeout=12):
    req = urllib.request.Request(url, headers=headers or {"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8", errors="ignore"))

def is_tiddl_v3():
    try:
        out = subprocess.check_output(["/usr/bin/tiddl", "--help"], stderr=subprocess.STDOUT, text=True)
        cmds = re.findall(r"^\s+([a-zA-Z0-9_-]+)\s+", out, re.M)
        return "download" not in cmds
    except Exception:
        return False

def sync_and_ensure_config():
    cfg_dir = "/home/user/.config/tiddl"
    cfg_file = os.path.join(cfg_dir, "config.toml")
    try:
        os.makedirs(cfg_dir, exist_ok=True)
        if os.path.exists(cfg_file):
            txt = open(cfg_file, encoding="utf-8", errors="ignore").read()
            if "atmos_filter" in txt:
                txt = re.sub(r'atmos_filter\s*=\s*"[^"]*"', 'atmos_filter = "allow"', txt)
            else:
                txt += '\n[download]\natmos_filter = "allow"\n'
            open(cfg_file, "w", encoding="utf-8").write(txt)
        else:
            open(cfg_file, "w", encoding="utf-8").write('[download]\natmos_filter = "allow"\n')
    except Exception:
        pass

    v2_auth_p = "/home/user/.tiddl/auth.json"
    v3_json_p = "/home/user/tiddl.json"
    try:
        v2_data = json.load(open(v2_auth_p, encoding="utf-8")) if os.path.exists(v2_auth_p) else {}
    except Exception:
        v2_data = {}
    try:
        v3_data = json.load(open(v3_json_p, encoding="utf-8")) if os.path.exists(v3_json_p) else {}
    except Exception:
        v3_data = {}

    v3_auth = v3_data.get("auth") if isinstance(v3_data.get("auth"), dict) else {}
    v2_exp = int(v2_data.get("expires_at") or v2_data.get("expires") or 0)
    v3_exp = int(v3_auth.get("expires") or v3_auth.get("expires_at") or 0)

    if v2_data.get("token") and v2_exp >= v3_exp:
        v3_data.setdefault("download", {})
        v3_data["download"]["quality"] = "master"
        v3_data["download"]["path"] = "/music"
        v3_data["download"]["scan_path"] = "/music"
        v3_data["auth"] = {
            "token": v2_data["token"],
            "refresh_token": v2_data.get("refresh_token"),
            "expires": v2_exp,
            "user_id": str(v2_data.get("user_id") or ""),
            "country_code": v2_data.get("country_code") or "MX",
        }
        try:
            with open(v3_json_p, "w", encoding="utf-8") as f:
                json.dump(v3_data, f, indent=2)
        except Exception:
            pass
    elif v3_auth.get("token") and v3_exp > v2_exp:
        os.makedirs("/home/user/.tiddl", exist_ok=True)
        try:
            with open(v2_auth_p, "w", encoding="utf-8") as f:
                json.dump({
                    "token": v3_auth["token"],
                    "refresh_token": v3_auth.get("refresh_token"),
                    "expires_at": v3_exp,
                    "user_id": str(v3_auth.get("user_id") or ""),
                    "country_code": v3_auth.get("country_code") or "MX",
                }, f, indent=2)
        except Exception:
            pass

def load_tidal_auth():
    token, cc = None, "MX"
    for p in ("/home/user/tiddl.json", "/home/user/.tiddl/auth.json"):
        if not os.path.exists(p):
            continue
        try:
            d = json.load(open(p, encoding="utf-8"))
            src = d.get("auth") if isinstance(d.get("auth"), dict) else d
            if src.get("token"):
                token = src["token"]
                cc = src.get("country_code") or cc
                return token, cc
        except Exception:
            pass
    return token, cc

def fetch_playlist_items(pl_uuid, token, cc):
    items = []
    offset = 0
    while True:
        u = f"https://api.tidal.com/v1/playlists/{pl_uuid}/items?countryCode={cc}&limit=100&offset={offset}"
        data = http_json(u, headers={"Authorization": f"Bearer {token}", "User-Agent": "Mozilla/5.0"})
        batch = data.get("items") or []
        items.extend(batch)
        total = data.get("totalNumberOfItems", len(items))
        offset += len(batch)
        if not batch or offset >= total:
            break
    return items

def resolve_artist(track_name, old_tid, token, cc):
    if token:
        try:
            d = http_json(
                f"https://api.tidal.com/v1/tracks/{old_tid}?countryCode={cc}",
                headers={"Authorization": f"Bearer {token}", "User-Agent": "Mozilla/5.0"},
            )
            art = (d.get("artist") or {}).get("name")
            if art:
                return art
        except Exception:
            pass
    try:
        dz = http_json(f"https://api.deezer.com/search/track?q={urllib.parse.quote(track_name)}&limit=3")
        for item in dz.get("data", []):
            if item.get("title", "").lower() == track_name.lower():
                return item["artist"]["name"]
        if dz.get("data"):
            return dz["data"][0]["artist"]["name"]
    except Exception:
        pass
    return ""

def measure_stream_size(url):
    try:
        req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=10) as r:
            cl = r.headers.get("Content-Length")
            if cl and cl.isdigit():
                return int(cl)
    except Exception:
        pass
    return 0

def inspect_tidal_quality(tid, duration_s, token, cc):
    for q in ("HI_RES_LOSSLESS", "LOSSLESS"):
        try:
            u = (
                f"https://api.tidal.com/v1/tracks/{tid}/playbackinfopostpaywall"
                f"?audioquality={q}&playbackmode=STREAM&assetpresentation=FULL&countryCode={cc}"
            )
            info = http_json(u, headers={"Authorization": f"Bearer {token}", "User-Agent": "Mozilla/5.0"})
            bits = info.get("bitDepth") or (24 if q == "HI_RES_LOSSLESS" else 16)
            sr = info.get("sampleRate") or 44100
            khz = f"{sr / 1000:g} kHz"
            raw_manifest = base64.b64decode(info.get("manifest", "")).decode("utf-8", errors="ignore")
            stream_url = None
            if raw_manifest.strip().startswith("{"):
                urls = json.loads(raw_manifest).get("urls") or []
                if urls:
                    stream_url = urls[0]
            else:
                m = re.search(r"<BaseURL>([^<]+)</BaseURL>", raw_manifest)
                if m:
                    stream_url = m.group(1).replace("&amp;", "&")
            size_bytes = measure_stream_size(stream_url) if stream_url else 0
            if not size_bytes and duration_s:
                kbps = 2600 if int(bits) >= 24 else 900
                size_bytes = int((duration_s * kbps * 1000) / 8)
            return f"{bits}-bit / {khz}", size_bytes
        except Exception:
            continue
    est = int((duration_s * 900 * 1000) / 8) if duration_s else 0
    return "16-bit / 44.1 kHz", est

def search_tidal_alt(track_name, artist, old_aid, token, cc):
    if not token:
        return None
    q = f"{artist} {track_name}".strip()
    try:
        res = http_json(
            f"https://api.tidal.com/v1/search/tracks?query={urllib.parse.quote(q)}&limit=10&countryCode={cc}",
            headers={"Authorization": f"Bearer {token}", "User-Agent": "Mozilla/5.0"},
        )
    except Exception:
        return None
    target = track_name.lower().strip()
    for it in res.get("items", []):
        if not it.get("allowStreaming"):
            continue
        aid = str((it.get("album") or {}).get("id", ""))
        if not aid or aid == str(old_aid):
            continue
        title = it.get("title", "").lower().strip()
        cand_art = (it.get("artist") or {}).get("name", "")
        if target in title or title in target:
            if artist and cand_art and artist.lower() not in cand_art.lower() and cand_art.lower() not in artist.lower():
                continue
            qual, size_b = inspect_tidal_quality(it["id"], it.get("duration", 0), token, cc)
            return {
                "source": f"TIDAL (Catálogo activo - Álbum: {(it.get('album') or {}).get('title', 'N/A')})",
                "artist": cand_art or artist or "Desconocido",
                "title": it.get("title", track_name),
                "album": (it.get("album") or {}).get("title", "Singles"),
                "quality": qual,
                "size_mb": size_b / (1024 * 1024) if size_b else 0.0,
                "type": "tidal",
                "id": it["id"],
            }
    return None

def search_archive_flac(track_name, artist):
    q_parts = [f'title:"{track_name}"', '(format:"Flac" OR format:"24bit Flac")']
    if artist:
        q_parts.append(f'creator:"{artist}"')
    url = (
        "https://archive.org/advancedsearch.php?q="
        + urllib.parse.quote(" AND ".join(q_parts))
        + "&fl[]=identifier,title,creator&rows=5&page=1&output=json"
    )
    try:
        docs = http_json(url).get("response", {}).get("docs", [])
    except Exception:
        return None
    for doc in docs:
        ident = doc.get("identifier")
        if not ident:
            continue
        try:
            meta = http_json(f"https://archive.org/metadata/{ident}")
            for f in meta.get("files", []):
                fn = f.get("name", "")
                if fn.lower().endswith(".flac") and track_name.lower() in fn.lower():
                    sz = int(f.get("size", 0))
                    bits = "24-bit" if "24" in f.get("format", "") else "16-bit"
                    return {
                        "source": f"Internet Archive ({ident})",
                        "artist": artist or str(doc.get("creator", "Archive")),
                        "title": track_name,
                        "album": str(doc.get("title", "Archive FLAC")),
                        "quality": f"{bits} / 44.1 kHz (FLAC)",
                        "size_mb": sz / (1024 * 1024) if sz else 0.0,
                        "type": "archive",
                        "url": f"https://archive.org/download/{ident}/{urllib.parse.quote(fn)}",
                    }
        except Exception:
            continue
    return None

def safe_name(s):
    return re.sub(r'[\\/*?:"<>|]', "_", s).strip() or "Unknown"

def run_with_pty(cmd):
    try:
        master_fd, slave_fd = pty.openpty()
    except OSError:
        return subprocess.run(cmd).returncode, {}
    try:
        winsz = fcntl.ioctl(sys.stdout.fileno(), termios.TIOCGWINSZ, b"\x00" * 8)
        fcntl.ioctl(slave_fd, termios.TIOCSWINSZ, winsz)
    except Exception:
        pass

    proc = subprocess.Popen(cmd, stdin=slave_fd, stdout=slave_fd, stderr=slave_fd, close_fds=True)
    os.close(slave_fd)

    text_buf = ""
    missing = {}
    while True:
        try:
            data = os.read(master_fd, 4096)
        except OSError as e:
            if e.errno == errno.EIO:
                break
            raise
        if not data:
            break
        sys.stdout.buffer.write(data)
        sys.stdout.buffer.flush()
        text_buf += data.decode("utf-8", errors="ignore")
        if "\n" in text_buf or "\r" in text_buf:
            lines = re.split(r"[\r\n]+", text_buf)
            text_buf = lines.pop()
            for ln in lines:
                clean = ANSI_RE.sub("", ln)
                m = ERR_RE.search(clean)
                if m:
                    _, t_name, t_id, a_id = m.groups()
                    missing[(t_name.strip(), t_id)] = (a_id, "")

    os.close(master_fd)
    return proc.wait(), missing

def pkce_login():
    cid = "km8T1xS355y7dd3H"
    redir = "https://tidal.com/android/login/auth"
    verifier = base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode()
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    cuk = secrets.token_hex(8)
    q = urllib.parse.urlencode({
        "response_type": "code",
        "redirect_uri": redir,
        "client_id": cid,
        "lang": "en",
        "appMode": "ANDROID",
        "client_unique_key": cuk,
        "code_challenge_method": "S256",
        "code_challenge": challenge,
    })
    auth_url = f"https://login.tidal.com/authorize?{q}"
    print("\n1. Abre este enlace en Brave/Chrome e inicia sesion en TIDAL:\n")
    print(auth_url)
    print("\n2. Al iniciar sesion, el navegador redirigira a:")
    print(f"   {redir}?code=...")
    print("   Copia la URL completa de la barra de direcciones y pegala abajo:\n")

    while True:
        raw = input("URL con ?code=... : ").strip()
        if "/authorize?" in raw and "code=" not in raw:
            print("[!] Pegaste el enlace inicial. Abrelo en el navegador y pega la URL con '?code='.\n")
            continue
        qs = urllib.parse.parse_qs(urllib.parse.urlparse(raw).query)
        code = qs.get("code", [""])[0].strip() if "code=" in raw else raw
        if code and not code.startswith("http"):
            break
        print("[!] No se detecto 'code=' en esa URL. Intenta de nuevo.\n")

    data = urllib.parse.urlencode({
        "client_id": cid,
        "grant_type": "authorization_code",
        "code": code,
        "redirect_uri": redir,
        "code_verifier": verifier,
        "client_unique_key": cuk,
    }).encode()
    req = urllib.request.Request("https://auth.tidal.com/v1/oauth2/token", data=data)
    try:
        res = json.loads(urllib.request.urlopen(req, timeout=15).read().decode())
    except urllib.error.HTTPError as e:
        print(f"[ERROR HTTP {e.code}] {e.read().decode('utf-8', 'ignore')}")
        return 1

    tok = res["access_token"]
    uid = str(res.get("user_id") or res.get("user", {}).get("userId") or "")
    cc = res.get("user", {}).get("countryCode") or ""
    if "." in tok:
        try:
            seg = tok.split(".")[1]
            seg += "=" * (-len(seg) % 4)
            claims = json.loads(base64.urlsafe_b64decode(seg).decode("utf-8", "ignore"))
            if not uid and claims.get("uid"):
                uid = str(claims["uid"])
            if not cc and claims.get("cc"):
                cc = str(claims["cc"])
        except Exception:
            pass
    cc = cc or "MX"
    exp = int(time.time()) + int(res.get("expires_in", 86400))

    os.makedirs("/home/user/.tiddl", exist_ok=True)
    with open("/home/user/.tiddl/auth.json", "w", encoding="utf-8") as af:
        json.dump({
            "token": tok,
            "refresh_token": res.get("refresh_token"),
            "expires_at": exp,
            "user_id": uid,
            "country_code": cc,
        }, af, indent=2)
    with open("/home/user/.tiddl/hires_client.txt", "w", encoding="utf-8") as cf:
        cf.write(f"{cid};\n")
    for cache_p in ("/home/user/.tiddl/api_cache.sqlite", "/home/user/tiddl_api_cache.sqlite"):
        if os.path.exists(cache_p):
            os.remove(cache_p)
    sync_and_ensure_config()
    print(f"\n[OK] Sesion Hi-Res PKCE ({cid}) guardada (pais: {cc}).")
    return 0

def parse_raw_args(raw_args):
    if len(raw_args) >= 2 and raw_args[0] == "--args-file" and os.path.exists(raw_args[1]):
        with open(raw_args[1], "rb") as f:
            raw_args = [x.decode("utf-8", "replace") for x in f.read().split(b"\x00") if x]
    return raw_args

def build_tiddl_cmd(mode, targets, v3):
    if v3:
        if mode == "fav":
            cmd = ["/usr/bin/tiddl", "fav"]
            if targets:
                cmd += ["-r", targets[0]]
            return cmd + ["download", "-q", "master", "-p", "/music"]
        if mode == "search":
            return ["/usr/bin/tiddl", "search", " ".join(targets), "download", "-q", "master", "-p", "/music"]
        if len(targets) == 1:
            return ["/usr/bin/tiddl", "url", targets[0], "download", "-q", "master", "-p", "/music"]
        batch_p = "/tmp/tiddl_batch.txt"
        with open(batch_p, "w", encoding="utf-8") as bf:
            bf.write("\n".join(targets) + "\n")
        return ["/usr/bin/tiddl", "file", batch_p, "download", "-q", "master", "-p", "/music"]
    else:
        if mode == "fav":
            rest = ["-t", targets[0]] if targets else []
            return ["/usr/bin/tiddl", "download", "-q", "max", "-da", "allow", "-p", "/music", "fav"] + rest
        if mode == "search":
            return ["/usr/bin/tiddl", "download", "-q", "max", "-da", "allow", "-p", "/music", "search"] + targets
        return ["/usr/bin/tiddl", "download", "-q", "max", "-da", "allow", "-p", "/music", "url"] + targets

def main():
    sync_and_ensure_config()
    raw = parse_raw_args(sys.argv[1:])
    if not raw:
        sys.exit(0)
    if raw[0] == "login":
        sys.exit(pkce_login())

    v3 = is_tiddl_v3()
    first = raw[0]
    if first == "fav":
        mode = "fav"
        targets = [x for x in raw[1:] if not x.startswith("-")]
    elif first == "search":
        mode = "search"
        targets = raw[1:]
    elif first == "url":
        mode = "url"
        targets = raw[1:]
    else:
        mode = "url"
        targets = raw

    token, cc = load_tidal_auth()
    missing = {}
    rc = 0

    pl_match = next((PL_RE.search(a) for a in targets if PL_RE.search(a)), None) if mode == "url" else None
    if pl_match and token:
        pl_uuid = pl_match.group(1)
        print(f"[*] Analizando playlist ({pl_uuid}) en lotes de 20 canciones...")
        try:
            items = fetch_playlist_items(pl_uuid, token, cc)
            active_resources = []
            for entry in items:
                it = entry.get("item") or {}
                tid = str(it.get("id", ""))
                if not tid:
                    continue
                t_name = it.get("title", "").strip()
                art = (it.get("artist") or {}).get("name", "").strip()
                aid = str((it.get("album") or {}).get("id", ""))
                if not it.get("allowStreaming"):
                    missing[(t_name, tid)] = (aid, art)
                else:
                    active_resources.append(f"track/{tid}")

            print(f"[*] Pistas activas: {len(active_resources)} | No disponibles en enlace original: {len(missing)}\n")
            batch_size = 20
            total_batches = (len(active_resources) + batch_size - 1) // batch_size
            for b in range(total_batches):
                chunk = active_resources[b * batch_size : (b + 1) * batch_size]
                print(f"\n=== Lote {b + 1}/{total_batches} ({len(chunk)} canciones) ===")
                b_rc, b_miss = run_with_pty(build_tiddl_cmd("url", chunk, v3))
                if b_rc != 0:
                    rc = b_rc
                missing.update(b_miss)
        except Exception as e:
            print(f"[!] Aviso al paginar playlist ({e}), usando modo directo...")
            rc, missing = run_with_pty(build_tiddl_cmd(mode, targets, v3))
    else:
        rc, missing = run_with_pty(build_tiddl_cmd(mode, targets, v3))

    if not missing:
        sys.exit(rc)

    print(f"\n[!] Se detectaron {len(missing)} canciones no disponibles en el enlace original.")
    print("[*] Buscando en repositorios alternativos...\n")

    for (t_name, old_tid), (old_aid, known_art) in missing.items():
        artist = known_art or resolve_artist(t_name, old_tid, token, cc)
        found = search_tidal_alt(t_name, artist, old_aid, token, cc) or search_archive_flac(t_name, artist)
        label = f"{t_name} — {artist}" if artist else t_name
        if not found:
            print(f"[-] Sin coincidencias FLAC en repositorios alternativos para: {label}")
            continue

        size_str = f"{found['size_mb']:.2f} MB" if found["size_mb"] > 0 else "Tamaño variable (stream)"
        print("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")
        print(f"Canción faltante : {label}")
        print(f"Repositorio      : {found['source']}")
        print(f"Calidad          : {found['quality']}")
        print(f"Peso del paquete : {size_str}")
        try:
            ans = input("¿Deseas descargar esta canción? [s/N]: ").strip().lower()
        except EOFError:
            ans = "n"

        if ans in ("s", "si", "sí", "y", "yes"):
            if found["type"] == "tidal":
                run_with_pty(build_tiddl_cmd("url", [f"track/{found['id']}"], v3))
            else:
                out_dir = os.path.join("/music", safe_name(found["artist"]), safe_name(found["album"]))
                os.makedirs(out_dir, exist_ok=True)
                out_file = os.path.join(out_dir, f"{safe_name(found['title'])}.flac")
                print(f"[*] Descargando en {out_file}...")
                urllib.request.urlretrieve(found["url"], out_file)
                print("[OK] Descarga completada.")
        else:
            print("[*] Omitida por el usuario.")

if __name__ == "__main__":
    main()
