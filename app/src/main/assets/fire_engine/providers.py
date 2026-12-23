"""Provider registry and gateway HTTP helpers.

Timeout defaults are supplied by the engine facade so config reloads
and test monkeypatching of engine.http_json keep working.

Free-model rule: the model picker must never show a paid model.
Providers whose catalog mixes paid and free models are filtered
here, in the engine, so every client sees the same free list:
OpenRouter by zero pricing / :free suffix, Gemini by Flash/Gemma
free-tier families, NVIDIA by a Free Endpoint allowlist, and GLM /
Cohere by static free/trial chat lists.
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
    if key:
        req.add_header("Authorization", "Bearer " + key)
    if "opencode.ai" in url:
        # OpenCode Zen free models are gated on the client user agent.
        req.add_header("User-Agent", "opencode/1.17.0")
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


def _openrouter_free(model):
    if model.get("id", "").endswith(":free"):
        return True
    pricing = model.get("pricing") or {}
    return (_is_zero_price(pricing.get("prompt"))
            and _is_zero_price(pricing.get("completion")))


def _gemini_free(model_id):
    name = model_id.removeprefix("models/").lower()
    if any(word in name for word in
           ("tts", "image", "embedding", "veo", "imagen", "-pro")):
        return False
    return "flash" in name or name.startswith("gemma")


def _fetch_models(info, key):
    with http_json(info["base"] + "/models", key, timeout=30) as r:
        data = json.loads(r.read().decode())
    return [m for m in data.get("data", []) if m.get("id")]


def list_models(provider, key):
    info = PROVIDERS.get(provider)
    if not info or not info["base"]:
        raise GatewayError("Provider ini tidak memakai API key gateway.")
    static = info.get("static_models")
    if static:
        # The static list is the free filter. Still probe /models so
        # a bad key is reported as a connection failure instead of
        # a false "connected"; an unverified /models shape (404 and
        # friends) falls back to the static list.
        try:
            fetched = {m["id"] for m in _fetch_models(info, key)}
        except GatewayError as e:
            if e.status in (401, 403):
                raise
            return sorted(static)
        known = [m for m in static if m in fetched]
        return sorted(known or static)
    models = _fetch_models(info, key)
    if provider == "openrouter":
        ids = [m["id"] for m in models if _openrouter_free(m)]
    elif provider == "gemini":
        ids = [m["id"].removeprefix("models/") for m in models
               if _gemini_free(m["id"])]
    elif info.get("allowlist"):
        fetched = {m["id"] for m in models}
        ids = [m for m in info["allowlist"] if m in fetched]
    else:
        ids = [m["id"] for m in models]
    return sorted(set(ids))
