"""Bundled, curated plugin catalog data and entry lookup (pure).

Installing/removing files stays in the engine, where the plugins
directory and approval flow live. No install-from-URL path exists.
"""
import hashlib


def _catalog_source(body):
    return body.strip() + "\n"


PLUGIN_CATALOG = {
    "halo": {
        "file": "halo.py",
        "description": "Menyapa nama dari input JSON (contoh plugin).",
        "source": _catalog_source("""
# Contoh plugin Python: menyapa nama dari input JSON.
import json
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
except Exception:
    data = {"input": raw}
nama = data.get("nama") or data.get("name") or "Arif"
print(json.dumps({
    "ok": True,
    "pesan": "Halo, %s! Plugin contoh Fire Agent jalan." % nama,
    "input": data,
}, ensure_ascii=False))
"""),
    },
    "waktu": {
        "file": "waktu.sh",
        "description": "Waktu Ubuntu dan folder kerja sekarang.",
        "source": _catalog_source("""
# Contoh plugin shell: melaporkan waktu dan folder kerja Ubuntu.
printf '{"ok":true,"waktu":"%s","folder":"%s"}\n' "$(date -Is)" "$PWD"
"""),
    },
    "teks": {
        "file": "teks.py",
        "description": "Hitung kata/karakter/baris dan buat slug dari teks.",
        "source": _catalog_source("""
# Plugin teks: hitung kata, karakter, baris; buat slug.
import json
import re
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
    teks = str(data.get("teks") or data.get("text") or "")
except Exception:
    teks = raw
slug = re.sub(r"[^a-z0-9]+", "-", teks.lower()).strip("-")[:80]
print(json.dumps({
    "ok": True, "kata": len(teks.split()), "karakter": len(teks),
    "baris": teks.count(chr(10)) + (1 if teks else 0), "slug": slug,
}, ensure_ascii=False))
"""),
    },
    "json_rapi": {
        "file": "json_rapi.py",
        "description": "Periksa JSON, rapikan atau padatkan, daftar kuncinya.",
        "source": _catalog_source("""
# Plugin JSON: periksa, rapikan/padatkan, daftar kunci tingkat atas.
import json
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
    isi = data.get("json", data) if isinstance(data, dict) else data
    if isinstance(isi, str):
        isi = json.loads(isi)
    padat = bool(data.get("padat")) if isinstance(data, dict) else False
    hasil = (json.dumps(isi, ensure_ascii=False, separators=(",", ":"))
             if padat else json.dumps(isi, ensure_ascii=False, indent=2))
    print(json.dumps({
        "ok": True, "valid": True,
        "kunci": sorted(isi) if isinstance(isi, dict) else [],
        "hasil": hasil[:8000],
    }, ensure_ascii=False))
except Exception as e:
    print(json.dumps({"ok": False, "valid": False, "error": str(e)},
                     ensure_ascii=False))
"""),
    },
    "hitung": {
        "file": "hitung.py",
        "description": "Hitung ekspresi aritmetika aman (+ - * / % ** kurung).",
        "source": _catalog_source("""
# Plugin hitung: aritmetika aman lewat AST, tanpa eval bebas.
import ast
import json
import operator
import sys

OPS = {ast.Add: operator.add, ast.Sub: operator.sub,
       ast.Mult: operator.mul, ast.Div: operator.truediv,
       ast.FloorDiv: operator.floordiv, ast.Mod: operator.mod,
       ast.Pow: operator.pow, ast.USub: operator.neg,
       ast.UAdd: operator.pos}

def nilai(node):
    if isinstance(node, ast.Expression):
        return nilai(node.body)
    if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
        return node.value
    if isinstance(node, ast.BinOp) and type(node.op) in OPS:
        if isinstance(node.op, ast.Pow) and abs(nilai(node.right)) > 1000:
            raise ValueError("pangkat terlalu besar")
        return OPS[type(node.op)](nilai(node.left), nilai(node.right))
    if isinstance(node, ast.UnaryOp) and type(node.op) in OPS:
        return OPS[type(node.op)](nilai(node.operand))
    raise ValueError("ekspresi tidak diizinkan")

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
    ekspresi = str(data.get("ekspresi") or data.get("expression") or "")
except Exception:
    ekspresi = raw
try:
    hasil = nilai(ast.parse(ekspresi, mode="eval"))
    print(json.dumps({"ok": True, "ekspresi": ekspresi, "hasil": hasil},
                     ensure_ascii=False))
except Exception as e:
    print(json.dumps({"ok": False, "ekspresi": ekspresi,
                      "error": str(e)}, ensure_ascii=False))
"""),
    },
    "file_ringkas": {
        "file": "file_ringkas.py",
        "description": "Ringkasan file workspace: jumlah, total ukuran, terbesar.",
        "source": _catalog_source("""
# Plugin file: ringkasan isi /root/workspace (hanya baca).
import json
import os
import sys

raw = sys.stdin.read() or (sys.argv[1] if len(sys.argv) > 1 else "{}")
try:
    data = json.loads(raw)
except Exception:
    data = {}
akar = os.path.realpath(str(data.get("folder") or "/root/workspace"))
if not (akar == "/root/workspace" or akar.startswith("/root/workspace/")):
    print(json.dumps({"ok": False,
                      "error": "folder harus di dalam /root/workspace"},
                     ensure_ascii=False))
    raise SystemExit
berkas = []
for dirpath, dirnames, filenames in os.walk(akar):
    dirnames[:] = [d for d in dirnames if not os.path.islink(
        os.path.join(dirpath, d))]
    for nama in filenames:
        jalur = os.path.join(dirpath, nama)
        if os.path.islink(jalur):
            continue
        try:
            berkas.append((os.path.getsize(jalur),
                           os.path.relpath(jalur, akar)))
        except OSError:
            pass
berkas.sort(reverse=True)
print(json.dumps({
    "ok": True, "folder": akar, "jumlahFile": len(berkas),
    "totalBytes": sum(b[0] for b in berkas),
    "terbesar": [{"file": b[1], "bytes": b[0]} for b in berkas[:10]],
}, ensure_ascii=False))
"""),
    },
}


def catalog_entry(name):
    entry = PLUGIN_CATALOG.get(str(name or "").strip().lower())
    if entry is None:
        return None
    digest = hashlib.sha256(entry["source"].encode()).hexdigest()
    return dict(entry, name=str(name).strip().lower(), sha256=digest)
