"""Small YAML-subset parsing and config value helpers (pure)."""


def _yaml_scalar(text):
    value = text.strip()
    if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
        return value[1:-1]
    if value.startswith("[") and value.endswith("]"):
        inner = value[1:-1].strip()
        return [_yaml_scalar(v) for v in inner.split(",")] if inner else []
    low = value.lower()
    if low in ("true", "yes", "on"):
        return True
    if low in ("false", "no", "off"):
        return False
    try:
        return int(value)
    except ValueError:
        pass
    try:
        return float(value)
    except ValueError:
        return value


def parse_simple_yaml(text):
    """Parse the config subset; unknown shapes are ignored, not fatal."""
    root = {}
    section = None
    list_key = None
    for raw in str(text or "").splitlines():
        line = raw.split(" #", 1)[0].rstrip()
        if not line.strip() or line.strip().startswith("#"):
            continue
        indent = len(line) - len(line.lstrip(" "))
        stripped = line.strip()
        if stripped.startswith("- ") or stripped == "-":
            if section is not None and list_key:
                target = root.setdefault(section, {})
                if not isinstance(target.get(list_key), list):
                    target[list_key] = []
                target[list_key].append(_yaml_scalar(stripped[1:].strip()))
            continue
        if ":" not in stripped:
            continue
        key, _, value = stripped.partition(":")
        key = key.strip()
        value = value.strip()
        if indent == 0:
            if value == "":
                section = key
                root.setdefault(section, {})
                list_key = None
            else:
                root[key] = _yaml_scalar(value)
                section = None
                list_key = key if isinstance(root[key], list) else None
        elif section is not None:
            target = root.setdefault(section, {})
            if value == "":
                target[key] = []
                list_key = key
            else:
                target[key] = _yaml_scalar(value)
                list_key = key if isinstance(target[key], list) else None
    return root


def _deep_merge(base, overlay):
    out = dict(base)
    for key, value in (overlay or {}).items():
        if isinstance(value, dict) and isinstance(out.get(key), dict):
            out[key] = _deep_merge(out[key], value)
        else:
            out[key] = value
    return out


def _clamp_int(value, default, low, high):
    try:
        return max(low, min(high, int(value)))
    except Exception:
        return default
