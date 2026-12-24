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

# Per-model usage/limit info for the picker UI. Filled only from
# real provider rate-limit headers and limit errors; never invented.
# Contract: option["usage"] = {state: "unknown"|"ok"|"limited",
# remainingRequests, limitRequests, remainingTokens, limitTokens,
# resetAt, updatedAt} with nulls where the provider gave no data.
MODEL_USAGE = {}


def record_model_usage(provider, model, headers=None, limited=False):
    import time as _time
    h = {str(k).lower(): v for k, v in (headers or {}).items()}
    def num(*names):
        for name in names:
            if h.get(name) is not None:
                try:
                    return int(float(str(h[name]).replace(",", "")))
                except ValueError:
                    return None
        return None
    entry = {
        "state": "limited" if limited else "ok",
        "remainingRequests": num("x-ratelimit-remaining-requests",
                                 "x-ratelimit-remaining",
                                 "x-trial-endpoint-call-limit-remaining",
                                 "x-trial-api-call-limit-remaining"),
        "limitRequests": num("x-ratelimit-limit-requests",
                             "x-ratelimit-limit",
                             "x-trial-endpoint-call-limit",
                             "x-trial-api-call-limit"),
        "remainingTokens": num("x-ratelimit-remaining-tokens"),
        "limitTokens": num("x-ratelimit-limit-tokens"),
        "resetAt": h.get("x-ratelimit-reset-requests")
                   or h.get("x-ratelimit-reset") or h.get("retry-after"),
        "updatedAt": int(_time.time()),
    }
    if limited:
        entry["remainingRequests"] = 0
    MODEL_USAGE[(provider, model)] = entry
    return entry


def fetch_provider_usage(provider, key):
    """Official per-provider usage/limit lookup.

    OpenRouter: GET /api/v1/key returns per-key credit limit/limit_remaining (USD) per official docs.
    Groq: no usage endpoint; limits arrive as x-ratelimit headers
    on chat responses, recorded by record_model_usage.
    Gemini, GLM, Cohere, NVIDIA, OpenCode: no documented per-key
    usage endpoint for these keys, so state stays unknown honestly.
    """
    if provider == "openrouter" and key:
        try:
            with http_json("https://openrouter.ai/api/v1/key",
                           key, timeout=15) as r:
                data = json.loads(r.read().decode()).get("data") or {}
            limit = data.get("limit")
            remaining = data.get("limit_remaining")
            if not isinstance(remaining, (int, float)):
                remaining = None
            # limit/limit_remaining are USD credits, not requests.
            return {"state": "limited" if remaining == 0 else "ok",
                    "remainingRequests": None,
                    "limitRequests": None,
                    "remainingCredits": remaining,
                    "limitCredits": limit if isinstance(limit,(int,float)) else None,
                    "remainingTokens": None, "limitTokens": None,
                    "resetAt": data.get("limit_reset"),
                    "updatedAt": None, "source": "openrouter/key"}
        except Exception:
            pass
    return None


def model_usage(provider, model):
    return MODEL_USAGE.get((provider, model)) or {
        "state": "unknown", "remainingRequests": None,
        "limitRequests": None, "remainingTokens": None,
        "limitTokens": None, "resetAt": None, "updatedAt": None}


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


# Models that must never receive tool definitions. Evidence from the
# phone: Groq qwen3.8-27b answers HTTP 400 "tool calling not
# supported". Non-chat families (speech, embedding, guard) likewise.
_NO_TOOL_MARKERS = ("qwen3.8", "whisper", "tts", "embedding",
                    "guard", "moderation", "rerank")


def model_capabilities(provider, model_id, metadata=None):
    """Capability contract for the picker UI and the engine.

    {tools: bool, vision: bool, chat: bool, contextTokens: int|None}
    Provider metadata wins when present (OpenRouter
    supported_parameters / architecture.input_modalities /
    context_length); otherwise name-based tables. Unknown chat
    models default tools=True except known no-tool families.
    "free" stays an internal sort key only; the UI must not label
    free/paid, free models simply sort first.
    """
    name = (model_id or "").lower()
    meta = metadata or {}
    params = meta.get("supported_parameters") or []
    modalities = ((meta.get("architecture") or {})
                  .get("input_modalities") or [])
    tools = not any(m in name for m in _NO_TOOL_MARKERS)
    if params:
        tools = "tools" in params or "tool_choice" in params
    vision = "image" in modalities
    if not modalities:
        from fire_engine.vision import is_vision_model
        vision = is_vision_model(provider, model_id)
    # Non-chat families never reach the picker: audio/transcription
    # (whisper-large-v3 answered 400 does not support chat
    # completions on the phone), embedding, image generation, TTS.
    chat = not any(m in name for m in
                   ("whisper", "tts", "embedding", "transcribe",
                    "speech", "audio", "image", "imagen", "veo",
                    "moderation", "rerank", "guard"))
    if modalities and "text" not in modalities:
        chat = False
    context = meta.get("context_length") or meta.get("context_window")
    return {"tools": bool(tools), "vision": bool(vision),
            "chat": bool(chat),
            "contextTokens": int(context) if context else None}


def _option(model_id, free, chat=True, provider="", metadata=None):
    return {"id": model_id, "name": model_id,
            "free": bool(free), "chat": bool(chat),
            "capabilities": model_capabilities(provider, model_id,
                                               metadata),
            "usage": model_usage(provider, model_id)}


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
    # Arif's rule: the picker shows chat models with tool support;
    # vision support is shown per model. Audio/transcription,
    # embedding, image, and other non-chat models, plus models
    # without tool support, are hidden entirely, not labelled.
    options = [o for o in options
               if o["capabilities"]["chat"]
               and o["capabilities"]["tools"]]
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
        options = [_option(model_id, True, provider=provider)
                   for model_id in known]
        options += [_option(m["id"], False, provider=provider,
                            metadata=m) for m in fetched
                    if m["id"] not in known_set]
        return _sorted_options(_dedupe(options))

    models = _fetch_models(info, key)
    if provider == "openrouter":
        options = _sorted_options(_dedupe([
            _option(m["id"], _openrouter_free(m),
                    provider=provider, metadata=m)
            for m in models
        ]))
        key_usage = fetch_provider_usage(provider, key)
        if key_usage:
            for option in options:
                if option["usage"]["state"] == "unknown":
                    option["usage"] = key_usage
        return options
    if provider == "gemini":
        options = []
        for m in models:
            model_id = m["id"].removeprefix("models/")
            if not _gemini_chat(model_id):
                continue
            options.append(_option(model_id,
                                   _gemini_free(model_id),
                                   provider=provider, metadata=m))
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
                         or m["id"] in known),
                provider=provider, metadata=m)
        for m in models
    ]))


def list_models(provider, key):
    """Return all pickable model ids, free first, paid/unknown below."""
    return [option["id"] for option in list_model_options(provider, key)]