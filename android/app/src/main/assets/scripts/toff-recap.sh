#!/system/bin/sh
export PATH="/debug_ramdisk:/sbin:/product/bin:/system/bin:/system/xbin:$PATH"
SU_BIN=$(command -v su 2>/dev/null)
for p in /debug_ramdisk/su /sbin/su /system/bin/su /system/xbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su; do
  [ -z "$SU_BIN" ] && [ -x "$p" ] && SU_BIN="$p"
done

"$SU_BIN" -c 'chroot /data/local/alpine-tidal /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin /usr/bin/python3 - << "PY"
import json, os
from datetime import datetime

p = "/music/.toff_stats.json"
data = {}
if os.path.exists(p):
    try:
        with open(p, "r", encoding="utf-8") as f:
            data = json.load(f)
    except Exception:
        data = {}

sec = float(data.get("recap_seconds", 0.0))
mins = round(sec / 60.0, 1)
mins_str = f"{int(mins)}" if mins.is_integer() else f"{mins}"
last_recap = data.get("last_recap", "").strip()
desde = (
    f"desde la última vez que se usó el comando TOFF RECAP ({last_recap})"
    if last_recap
    else "desde la última vez que se usó el comando TOFF RECAP (inicio del registro)"
)

print("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")
print("            TOFF RECAP            ")
print("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")
print(f"Minutos escuchados: {mins_str} min")
print(f"Contados {desde}")
print("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")

data["recap_seconds"] = 0.0
data["last_recap"] = datetime.now().strftime("%d/%m/%Y %H:%M")
try:
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w", encoding="utf-8") as f:
        json.dump(data, f)
except Exception:
    pass
PY'
