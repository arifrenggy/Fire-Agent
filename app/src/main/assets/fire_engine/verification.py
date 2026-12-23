"""Hermes-style verification classification (pure).

The ledger itself lives on the engine Run object; this module only
classifies edit targets and verification commands.
"""
import os
import re


_CODE_EXTS = {
    ".php", ".py", ".js", ".jsx", ".ts", ".tsx", ".kt", ".kts", ".java",
    ".html", ".htm", ".css", ".scss", ".json", ".yaml", ".yml", ".toml",
    ".sh", ".xml", ".sql", ".vue", ".rb", ".go", ".rs", ".c", ".cpp",
}
_MUTATING_RE = [re.compile(p, re.I) for p in (
    r"(^|[;&|]\s*)(cp|mv|install|mkdir|touch|ln)\b",
    r"\b(sed\s+-i|perl\s+-[a-z]*pi|tee\b)",
    r"(?<![0-9<>])>>?\s*[^&\s]",
    r"\b(composer\s+(create-project|require|install|update)"
    r"|npm\s+(install|ci|create)|yarn\s+add|pnpm\s+(add|install)"
    r"|pip3?\s+install|apt(-get)?\s+install"
    r"|php\s+artisan\s+(make:|migrate|db:seed)"
    r"|git\s+(apply|checkout|clone|pull|merge|rebase|commit)"
    r"|laravel\s+new)\b",
    r"\b(python3?|node)\b.*\b(open\([^)]*['\"][wa]|writeFile|write_text)\b",
)]
_FUNCTIONAL_VERIFY_RE = [re.compile(p, re.I) for p in (
    r"\b(pytest|unittest|phpunit|jest|vitest|mocha)\b",
    r"\b(gradle|gradlew|mvn|make|cargo|go)\b[^;&|]*\b(test|build|check|lint)\b",
    r"\bnpm\s+(test|run\s+(test|build|lint|check))\b",
    r"\bphp\s+artisan\s+(--version|route:list|test)\b",
    r"\bphp\s+-l\b",
    r"\bpython3?\s+-m\s+(py_compile|unittest|pytest)\b",
    r"\bnode\s+--check\b",
    r"\bcomposer\s+(validate|test)\b",
    r"\bcurl\b[^;&|]*https?://(127\.0\.0\.1|localhost)",
    r"\b(php|python3?|node|ruby)\s+(-v|--version|version)\b",
    r"\b(composer|npm|git)\s+--version\b",
)]
_REREAD_VERIFY_RE = [re.compile(p, re.I) for p in (
    r"(^|[;&|]\s*)(cat|head|tail|grep|rg|ls|stat|sha256sum|md5sum|wc)\b",
    r"\bgit\s+(diff|status)\b",
)]


def _is_code_target(target):
    return os.path.splitext(str(target).split(" ")[0])[1].lower() in _CODE_EXTS

def command_mutates(command):
    return any(p.search(command or "") for p in _MUTATING_RE)


def command_verification_kind(command):
    if any(p.search(command or "") for p in _FUNCTIONAL_VERIFY_RE):
        return "functional"
    if any(p.search(command or "") for p in _REREAD_VERIFY_RE):
        return "reread"
    return ""
