"""Validation/normalization for android_ui requests (pure).

Execution and the signed approval card stay in the engine/app.
"""
import re

from .yaml_config import _clamp_int


ANDROID_UI_ACTIONS = ("status", "screenshot", "tree", "tap_text",
                      "tap", "swipe", "type_text", "global", "open_app")
ANDROID_UI_GLOBALS = ("back", "home", "recents", "notifications",
                      "quick_settings")


def _ui_coord(value, name):
    try:
        number = float(value)
    except Exception:
        return None, "%s harus angka 0-1000 (koordinat relatif layar)." % name
    if not 0 <= number <= 1000:
        return None, "%s harus 0-1000 (koordinat relatif layar)." % name
    return number, None


def validate_android_ui(args):
    """Normalize one android_ui request or explain why it is invalid.
    Returns (clean_args, approval_text, log_text); clean_args is None
    when invalid and approval_text holds the refusal for the model."""
    action = str(args.get("action", "status")).lower()
    if action not in ANDROID_UI_ACTIONS:
        return None, ("Action android_ui tidak dikenal: %s. Pilihan: %s"
                      % (action, ", ".join(ANDROID_UI_ACTIONS))), ""
    clean = {"action": action}
    delay = _clamp_int(args.get("delaySeconds"), 0, 0, 10)
    if delay:
        clean["delaySeconds"] = delay
    delay_text = (" sesudah jeda %d detik (beri waktu pindah aplikasi)"
                  % delay) if delay else ""
    if action == "status":
        return clean, "", ""
    if action == "screenshot":
        text = ("Ambil screenshot layar HP sekarang%s dan simpan ke "
                "/root/workspace/screenshots/." % delay_text)
        return clean, text, "screenshot layar HP"
    if action == "tree":
        text = ("Baca teks dan tombol yang tampil di layar HP "
                "sekarang%s (kolom password disembunyikan)."
                % delay_text)
        return clean, text, "baca isi layar HP"
    if action == "tap_text":
        target = str(args.get("text", "")).strip()[:200]
        if not target:
            return None, "tap_text perlu text tombol/label yang diketuk.", ""
        clean["text"] = target
        return clean, ("Ketuk elemen layar berlabel %r%s."
                       % (target, delay_text)), "ketuk elemen layar"
    if action in ("tap", "swipe"):
        keys = (("x", "y") if action == "tap"
                else ("x1", "y1", "x2", "y2"))
        for key in keys:
            value, error = _ui_coord(args.get(key), key)
            if error:
                return None, error, ""
            clean[key] = value
        if action == "tap":
            return clean, ("Ketuk layar di titik relatif (%g, %g) dari "
                           "1000x1000%s."
                           % (clean["x"], clean["y"], delay_text)), \
                "ketuk layar"
        clean["durationMs"] = _clamp_int(args.get("durationMs"), 300,
                                         50, 3000)
        return clean, ("Geser layar dari (%g, %g) ke (%g, %g)%s."
                       % (clean["x1"], clean["y1"], clean["x2"],
                          clean["y2"], delay_text)), "geser layar"
    if action == "type_text":
        text = str(args.get("text", ""))
        if not text:
            return None, "type_text perlu text yang diketik.", ""
        if len(text) > 2000:
            return None, "type_text maksimal 2000 karakter sekali jalan.", ""
        clean["text"] = text
        clean["replace"] = bool(args.get("replace"))
        shown = text if len(text) <= 300 else text[:300] + "…"
        return clean, ("Ketik teks ini ke kolom yang sedang fokus%s: %r"
                       % (" (mengganti isi lama)" if clean["replace"]
                          else "", shown)), \
            "ketik teks %d karakter ke layar" % len(text)
    if action == "global":
        target = str(args.get("target", "")).lower()
        if target not in ANDROID_UI_GLOBALS:
            return None, ("global perlu target salah satu: %s"
                          % ", ".join(ANDROID_UI_GLOBALS)), ""
        clean["target"] = target
        labels = {"back": "Kembali (Back)", "home": "Home",
                  "recents": "aplikasi terakhir (Recents)",
                  "notifications": "panel notifikasi",
                  "quick_settings": "panel pengaturan cepat"}
        return clean, ("Tekan tombol sistem %s%s."
                       % (labels[target], delay_text)), \
            "tombol sistem " + target
    if action == "open_app":
        package = str(args.get("package", "")).strip()
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+",
                            package):
            return None, ("open_app perlu package aplikasi yang valid, "
                          "contoh com.whatsapp."), ""
        clean["package"] = package
        return clean, ("Buka aplikasi %s di HP%s."
                       % (package, delay_text)), "buka aplikasi " + package
    return None, "Action android_ui tidak dikenal: " + action, ""
