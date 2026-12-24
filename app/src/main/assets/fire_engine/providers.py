"""Provider registry and gateway HTTP helpers.

Timeout defaults are supplied by the engine facade so config reloads
and test monkeypatching of engine.http_json keep working.

Model-picker rule: show every model from a connected provider. Free
models sort first, paid/unknown models below. Gemini non-chat models
are excluded. OpenRouter uses zero pricing / :free suffix, Gemini by
Flash/Gemma free-tier families, NVIDIA by a Free Endpoint allowlist,
and GLM / Cohere by static free/trial chat lists.
"""
import json
import urllib.error
import urllib.request


# Static free/trial chat models, used where the provider's /models
# shape is unverified or its catalog mixes paid models without a
# reliable free marker. GLM: the three Flash models Z AI prices at
# zero. Cohere: chat models a trial key may call (trial keys are
# non-commercial, 1,000 calls/month). NVIDIA: chat endpoints marked
# Free Endpoint on build.nvidia.com; /v1/models also lists older
# ids without that mark, so membership alone is not free access.
GLM_FREE_MODELS = ["glm-4.7-flash", "glm-4.5-flash", "glm-4.6v-flash"]
COHERE_TRIAL_MODELS = [
    "command-a-plus-05-2026", "command-a-03-2025",
    "command-a-reasoning-08-2025", "command-a-vision-07-2025",
    "command-a-translate-08-2025", "command-r-plus-08-2024",
    "command-r-08-2024", "command-r7b-12-2024",
    "north-mini-code-1.0", "c4ai-aya-expanse-32b",
]
NVIDIA_FREE_MODELS = [
    "minimaxai/minimax-m3.1-flash", "stepfun-ai/step-5-preview",
    "z-ai/glm-5.3-flash", "nvidia/nemotron-3.5-super-vl-120b-a12b",
    "nvidia/nemotron-3-ultra-550b-a55b", "meta/muse-glimmer-30b",
    "nvidia/nemotron-3.5-lightning-30b-a3b", "google/gemma-4-31b-it",
    "deepseek-ai/deepseek-v4.1-flash",
    "google/diffusiongemma-26b-a4b-it", "openai/gpt-oss-20b",
    "poolside/laguna-xs-2.1", "meta/llama-3.2-11b-vision-instruct",
    "meta/llama-3.2-90b-vision-instruct",
    "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning",
    "nvidia/nemotron-3.5-bolt-e4b",
]
# Groq and OpenCode do not expose a reliable free marker in every
# response. Use :free / zero pricing when present; extend these lists
# only with a verified free catalog. All models are still returned.
GROQ_FREE_MODELS: list[str] = []
OPENCODE_FREE_MODELS: list[str] = []

# Display order follows 9Router's API-key provider table and is
# locked by tests, mirrored by the Provider enum in Core.kt.
# Antigravity stays last (Terminal login, not a chat model).
PROVIDERS = {
    "openrouter": {"label": "OpenRouter",
                   "base": "https://openrouter.ai/api/v1"},
    "glm": {"label": "GLM (Z AI)", "base": "https://api.z.ai/api/paas/v4",
            "static_models": GLM_FREE_MODELS},
    "gemini": {"label": "Gemini",
               "base": "https://generativelanguage.googleapis.com/v1beta/openai"},
    "groq": {"label": "Groq", "base": "https://api.groq.com/openai/v1"},
    "cohere": {"label": "Cohere",
               "base": "https://api.cohere.ai/compatibility/v1",
               "static_models": COHERE_TRIAL_MODELS},
    "nvidia": {"label": "NVIDIA NIM",
               "base": "https://integrate.api.nvidia.com/v1",
               "allowlist": NVIDIA_FREE_MODELS},
    "opencode": {"label": "OpenCode",
                 "base": "https://opencode.ai/zen/v1"},
    # Antigravity uses a Google account login (agy), not an API key that a
    # gateway can reuse. It stays a terminal login for now; the gateway
    # reports that honestly instead of pretending to route it.
    "antigravity": {"label": "Antigravity", "base": None},
}

class GatewayError(Exception):
    def __init__(self, message, status=0):
        super().__init__(message)
        self.status = status


def http_json(url, key, payload=None, timeout=120):
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(url, data=data, method="POST" if data else "GET")
    req.add_header("Content-Type", "application/json")
    req.add_header("Accept", "application/json")
    if key:
        req.add_header("Authorization", "Bearer " + key)
    if "opencode.ai" in url:
        # OpenCode Zen free models are gated on the client user agent.
        req.add_header("User-Agent", "opencode/1.17.0")
    else:
        # Every provider gets an app User-Agent. The urllib default
        # (Python-urllib/x.y) is rejected by Cloudflare in front of
        # Groq with HTTP 403 error 1010, which broke the model
        # picker list on the phone while the key itself was fine.
        req.add_header("User-Agent", "Fire-Agent/0.5 (Android)")
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")[:500]
        raise GatewayError(f"HTTP {e.code}: {body}", e.code)
    except Exception as e:
        raise GatewayError(str(e), 0)


def _is_zero_price(value):
    try:
        return float(value) == 0
    except (TypeError, ValueError):
        return False


def _free_from_pricing(model):
    pricing = model.get("pricing") or {}
    return (_is_zero_price(pricing.get("prompt"))
            and _is_zero_price(pricing.get("completion")))


def _openrouter_free(model):
    if model.get("id", "").endswith(":free"):
        return True
    return _free_from_pricing(model)


def _gemini_chat(model_id):
    name = model_id.removeprefix("models/").lower()
    return not any(word in name for word in
                   ("tts", "image", "embedding", "veo", "imagen"))


def _gemini_free(model_id):
    name = model_id.removeprefix("models/").lower()
    return "flash" in name or name.startswith("gemma")


def _fetch_models(info, key):
    with http_json(info["base"] + "/models", key, timeout=30) as r:
        data = json.loads(r.read().decode())
    return [m for m in data.get("data", []) if m.get("id")]


def _option(model_id, free, chat=True):
    return {"id": model_id, "name": model_id,
            "free": bool(free), "chat": bool(chat)}


def _dedupe(options):
    seen = set()
    result = []
    for option in options:
        model_id = option["id"]
        if model_id and model_id not in seen:
            seen.add(model_id)
            result.append(option)
    return result


def _sorted_options(options):
    # Free group first, then paid/unknown; alphabetical inside each group.
    return sorted(options, key=lambda o: (0 if o["free"] else 1,
                                         o["id"].lower()))


def list_model_options(provider, key):
    """Return every pickable model with its free/chat flags.

    Static free lists and NVIDIA's allowlist are included even when the
    provider's /models response is unavailable or partial (other than a
    401/403, which is a real key/connection failure). Fetched models
    outside those lists are kept below as paid/unknown.
    """
    info = PROVIDERS.get(provider)
    if not info or not info["base"]:
        raise GatewayError("Provider ini tidak memakai API key gateway.")
    static = info.get("static_models")
    allow = info.get("allowlist")
    if static or allow:
        try:
            fetched = _fetch_models(info, key)
        except GatewayError as e:
            if e.status in (401, 403):
                raise
            fetched = []
        known = list(static or []) + list(allow or [])
        known_set = set(known)
        options = [_option(model_id, True) for model_id in known]
        options += [_option(m["id"], False) for m in fetched
                    if m["id"] not in known_set]
        return _sorted_options(_dedupe(options))

    models = _fetch_models(info, key)
    if provider == "openrouter":
        return _sorted_options(_dedupe([
            _option(m["id"], _openrouter_free(m)) for m in models
        ]))
    if provider == "gemini":
        options = []
        for m in models:
            model_id = m["id"].removeprefix("models/")
            if not _gemini_chat(model_id):
                continue
            options.append(_option(model_id, _gemini_free(model_id)))
        return _sorted_options(_dedupe(options))

    if provider == "groq":
        known = set(GROQ_FREE_MODELS)
    elif provider == "opencode":
        known = set(OPENCODE_FREE_MODELS)
    else:
        known = set()
    return _sorted_options(_dedupe([
        _option(m["id"], (m["id"].endswith(":free")
                         or _free_from_pricing(m)
                         or m["id"] in known))
        for m in models
    ]))


def list_models(provider, key):
    """Return all pickable model ids, free first, paid/unknown below."""
    return [option["id"] for option in list_model_options(provider, key)]