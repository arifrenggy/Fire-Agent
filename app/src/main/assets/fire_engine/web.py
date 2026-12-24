"""Web search and page/PDF extraction, standard library only.

Fire Agent runs inside Ubuntu on a phone, so this uses urllib and
html.parser: no requests/bs4/beautifulsoup dependency to install.
Both tools are read-only public network fetches, bounded by timeout and
size, and never run shell commands or write files.

Search: DuckDuckGo HTML (GET then POST) and public SearXNG JSON
endpoints. If every source answers with a challenge or an error, the
tool says so honestly instead of inventing results.
"""

import gzip
import html as html_mod
import json
import re
import ssl
import urllib.error
import urllib.parse
import urllib.request
import zlib
from html.parser import HTMLParser

USER_AGENT = "FireAgent/0.5 (Android; +https://github.com/arifrenggy/Fire-Agent)"
MAX_FETCH_BYTES = 2 * 1024 * 1024
MAX_TEXT_CHARS = 20000
DEFAULT_TIMEOUT = 20
SEARCH_ENGINES = (
    "https://searx.be",
    "https://searx.tiekoetter.com",
)

_SKIP_TAGS = {"script", "style", "noscript", "template", "svg", "iframe",
              "object", "embed", "head"}
_SKIP_WORDS = ("nav", "navbar", "footer", "sidebar", "breadcrumb",
               "cookie", "advert", "banner", "popup", "social-share")
_BLOCK_TAGS = {"address", "article", "aside", "blockquote", "div", "dl",
               "fieldset", "figcaption", "figure", "footer", "form",
               "header", "hr", "li", "main", "nav", "ol", "p", "pre",
               "section", "table", "ul"}


class _FetchError(Exception):
    pass


class _HTMLText(HTMLParser):
    """Crude readability pass: keep text, headings, lists and links."""

    def __init__(self, base_url):
        super().__init__(convert_charrefs=True)
        self.base_url = base_url
        self.parts = []
        self.skip_stack = []
        self.pre = False
        self._link_href = None
        self._link_parts = []

    def _skip(self, tag):
        if tag in _SKIP_TAGS:
            return True
        return False

    def _skip_attrs(self, attrs):
        for key, value in attrs:
            if key.lower() not in ("class", "id"):
                continue
            tokens = (value or "").lower().split()
            if any(any(word in token for word in _SKIP_WORDS)
                   for token in tokens):
                return True
        return False

    def handle_starttag(self, tag, attrs):
        tag = tag.lower()
        if self._skip(tag) or self._skip_attrs(attrs):
            self.skip_stack.append(tag)
            return
        if self.skip_stack:
            return
        if tag == "a":
            href = dict(attrs).get("href")
            self._link_href = href
            self._link_parts = []
        elif tag in ("h1", "h2", "h3", "h4", "h5", "h6"):
            self.parts.append("\n" + "#" * int(tag[1]) + " ")
        elif tag == "li":
            self.parts.append("\n- ")
        elif tag == "br":
            self.parts.append("\n")
        elif tag == "hr":
            self.parts.append("\n---\n")
        elif tag == "pre":
            self.pre = True
            self.parts.append("\n")
        elif tag in _BLOCK_TAGS:
            self.parts.append("\n")

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)

    def handle_endtag(self, tag):
        tag = tag.lower()
        if self.skip_stack:
            if tag == self.skip_stack[-1]:
                self.skip_stack.pop()
            return
        if tag == "a":
            text = "".join(self._link_parts).strip()
            if text and self._link_href:
                url = urllib.parse.urljoin(self.base_url, self._link_href)
                self.parts.append(" (%s)" % url)
            self._link_href = None
            self._link_parts = []
        elif tag == "pre":
            self.pre = False
            self.parts.append("\n")
        elif tag in _BLOCK_TAGS:
            self.parts.append("\n")

    def handle_data(self, data):
        if self.skip_stack:
            return
        if self.pre:
            self.parts.append(data)
        else:
            self.parts.append(data if data.strip() else " ")
        if self._link_href is not None:
            self._link_parts.append(data)


def _html_to_text(data, base_url, charset="utf-8"):
    if isinstance(data, bytes):
        data = data.decode(charset, "replace")
    parser = _HTMLText(base_url)
    try:
        parser.feed(data)
        parser.close()
    except Exception:
        pass
    raw = "".join(parser.parts)
    lines = []
    for line in raw.splitlines():
        line = re.sub(r"[ \t\r\f\v]+", " ", line).strip()
        if line:
            lines.append(line)
    text = "\n".join(lines)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def _read_pdf_string(data, start):
    """Read a PDF literal string starting at '('; return (text, index)."""
    out = []
    i = start + 1
    n = len(data)
    depth = 1
    while i < n and depth:
        ch = data[i:i + 1]
        if ch == b"\\":
            nxt = data[i + 1:i + 2]
            mapping = {b"n": "\n", b"r": "\r", b"t": "\t", b"b": "\b",
                       "f": "\f", b"(": "(", b")": ")", b"\\": "\\"}
            if nxt in mapping:
                out.append(mapping[nxt])
                i += 2
                continue
            if nxt == b"\r":
                i += 3 if data[i + 2:i + 3] == b"\n" else 2
                continue
            if nxt == b"\n":
                i += 2
                continue
            if nxt.isdigit() and nxt in b"01234567":
                digits = nxt
                i += 1
                for _ in range(2):
                    if i < n and data[i:i + 1].isdigit():
                        digits += data[i:i + 1]
                        i += 1
                    else:
                        break
                out.append(chr(int(digits.decode("ascii"), 8) % 256))
                continue
            if nxt:
                out.append(nxt.decode("latin-1"))
                i += 2
                continue
            i += 1
            continue
        if ch == b"(":
            depth += 1
        elif ch == b")":
            depth -= 1
            if not depth:
                i += 1
                break
        out.append(ch.decode("latin-1"))
        i += 1
    return "".join(out), i


def _pdf_hex_to_unicode(hex_text):
    raw = bytes.fromhex(hex_text)
    if len(raw) % 2 == 0:
        try:
            return raw.decode("utf-16-be")
        except UnicodeDecodeError:
            pass
    return "".join(chr(byte) for byte in raw)


def _pdf_cmap_maps(data):
    """Identity-H/Identity-V CMap tables: glyph code -> Unicode."""
    one, two = {}, {}
    for stream in _pdf_streams(data):
        if b"beginbfchar" not in stream and b"beginbfrange" not in stream:
            continue
        text = stream.decode("latin-1", "replace")
        codespace = re.search(
            r"begincodespacerange(.*?)endcodespacerange", text, re.S)
        if codespace:
            pairs = re.findall(
                r"<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>",
                codespace.group(1))
            if pairs and len(pairs[0][0]) == 4:
                two = {}
            else:
                one = {}
        for block in re.findall(r"beginbfchar(.*?)endbfchar", text, re.S):
            for src, dst in re.findall(
                    r"<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>", block):
                (two if len(src) == 4 else one)[src] = _pdf_hex_to_unicode(dst)
        for block in re.findall(r"beginbfrange(.*?)endbfrange", text, re.S):
            for lo, hi, dst in re.findall(
                    r"<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*"
                    r"<([0-9A-Fa-f]+)>", block):
                start, end, target = int(lo, 16), int(hi, 16), int(dst, 16)
                table = two if len(lo) == 4 else one
                width = len(lo)
                for code in range(start, min(end, start + 512) + 1):
                    table["%0*X" % (width, code)] = _pdf_hex_to_unicode(
                        "%04X" % (target + code - start))
            for lo, hi, arr in re.findall(
                    r"<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*"
                    r"\[(.*?)\]", block, re.S):
                targets = re.findall(r"<([0-9A-Fa-f]+)>", arr)
                start, end = int(lo, 16), int(hi, 16)
                table = two if len(lo) == 4 else one
                width = len(lo)
                for offset, dst in enumerate(targets):
                    code = start + offset
                    if code <= end:
                        table["%0*X" % (width, code)] = _pdf_hex_to_unicode(dst)
    return one, two


def _pdf_decode_hex(hex_bytes, one, two):
    hex_text = hex_bytes.decode("ascii")
    if not one and not two:
        return bytes.fromhex(hex_text).decode("latin-1")
    if two and len(hex_text) % 4 == 0:
        out = []
        for index in range(0, len(hex_text), 4):
            code = hex_text[index:index + 4]
            out.append(two.get(code) or one.get(code[:2])
                       or chr(int(code, 16) if int(code, 16) < 0x110000 else 0))
        return "".join(out)
    if one and len(hex_text) % 2 == 0:
        return "".join(one.get(hex_text[index:index + 2],
                              chr(int(hex_text[index:index + 2], 16)))
                       for index in range(0, len(hex_text), 2))
    try:
        return bytes.fromhex(hex_text).decode("utf-16-be", "replace")
    except (ValueError, UnicodeDecodeError):
        return "".join(chr(int(hex_text[index:index + 2], 16))
                       for index in range(0, len(hex_text), 2)
                       if len(hex_text[index:index + 2]) == 2)


_PDF_SHOW = re.compile(
    rb"\((?:\\.|[^\\()])*\)\s*Tj"
    rb"|<([0-9A-Fa-f]+)>\s*Tj"
    rb"|\[(.*?)\]\s*TJ", re.S)


def _pdf_unescape_literal(raw):
    text, _ = _read_pdf_string(raw, 0)
    return text


def _pdf_stream_text(stream, one, two):
    if b"BT" not in stream:
        return ""  # image/font/XObject stream, not page text
    out = []
    for match in _PDF_SHOW.finditer(stream):
        if match.group(1) is not None:
            out.append(_pdf_decode_hex(match.group(1), one, two))
        elif match.group(2) is not None:
            pieces = []
            for piece in re.finditer(
                    rb"\((?:\\.|[^\\()])*\)|<([0-9A-Fa-f]+)>",
                    match.group(2), re.S):
                if piece.group(1) is not None:
                    pieces.append(_pdf_decode_hex(piece.group(1), one, two))
                else:
                    pieces.append(_pdf_unescape_literal(piece.group(0)))
            out.append(" ".join(p for p in pieces if p))
        else:
            out.append(_pdf_unescape_literal(match.group(0)))
    return "".join(part for part in out if part)


def _pdf_streams(data):
    for match in re.finditer(rb"stream\r?\n", data):
        start = match.end()
        end = data.find(b"endstream", start)
        if end == -1:
            continue
        raw = data[start:end]
        if raw.endswith(b"\r\n"):
            raw = raw[:-2]
        elif raw.endswith(b"\n"):
            raw = raw[:-1]
        try:
            yield zlib.decompress(raw)
        except Exception:
            yield raw


def _pdf_text(data):
    one, two = _pdf_cmap_maps(data)
    parts = []
    for stream in _pdf_streams(data):
        text = _pdf_stream_text(stream, one, two)
        if text.strip():
            parts.append(text)
    text = "\n".join(parts)
    text = re.sub(r"[ \t]+", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def _printable_ratio(text):
    if not text:
        return 0.0
    good = sum(1 for ch in text if ch.isprintable() or ch in "\n\t")
    return good / len(text)


class _SearchParser(HTMLParser):
    """DuckDuckGo html/lite result blocks."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.results = []
        self._mode = None  # "title" or "snippet"
        self._buf = []
        self._href = None

    def handle_starttag(self, tag, attrs):
        classes = " ".join(v for k, v in attrs if k == "class").lower()
        if tag == "a" and "result__a" in classes:
            self._mode, self._buf, self._href = "title", [], dict(attrs).get("href")
        elif tag == "a" and "result__snippet" in classes:
            self._mode, self._buf = "snippet", []
        elif tag == "div" and "snippet" in classes and "result" in classes:
            self._mode, self._buf = "snippet", []

    def handle_data(self, data):
        if self._mode:
            self._buf.append(data)

    def handle_endtag(self, tag):
        if self._mode == "title" and tag == "a" and self._href:
            title = re.sub(r"\s+", " ", "".join(self._buf)).strip()
            if title:
                self.results.append({"title": title, "url": self._href,
                                     "snippet": ""})
            self._mode, self._buf, self._href = None, [], None
        elif self._mode == "snippet" and tag == "a":
            snippet = re.sub(r"\s+", " ", "".join(self._buf)).strip()
            if snippet and self.results:
                self.results[-1]["snippet"] = snippet[:400]
            self._mode, self._buf = None, []


def _parse_ddg_results(html_text):
    parser = _SearchParser()
    try:
        parser.feed(html_text)
        parser.close()
    except Exception:
        return []
    seen, out = set(), []
    for item in parser.results:
        url = item.get("url") or ""
        if not url.startswith("http") or url in seen:
            continue
        seen.add(url)
        out.append(item)
    return out[:10]


def _decode(data, charset):
    if not charset:
        charset = "utf-8"
    try:
        return data.decode(charset, "replace")
    except LookupError:
        return data.decode("utf-8", "replace")


def _charset_from(content_type, head):
    match = re.search(r"charset=[\"']?([\w.:-]+)", content_type or "",
                      re.I)
    if match:
        return match.group(1)
    match = re.search(rb"<meta[^>]+charset=[\"']?([\w.:-]+)", head[:4096],
                      re.I)
    if match:
        return match.group(1).decode("latin-1", "replace")
    return "utf-8"


def _fetch(url, timeout, max_bytes=MAX_FETCH_BYTES):
    request = urllib.request.Request(
        url, headers={"User-Agent": USER_AGENT,
                      "Accept": "text/html,application/xhtml+xml,"
                                 "application/pdf,text/plain;q=0.8,*/*;q=0.5",
                      "Accept-Language": "id-ID,id;q=0.9,en;q=0.8"})
    context = ssl.create_default_context()
    try:
        response = urllib.request.urlopen(request, timeout=timeout,
                                         context=context)
    except urllib.error.HTTPError as exc:
        raise _FetchError("server menolak permintaan (HTTP %d)" % exc.code)
    except urllib.error.URLError as exc:
        raise _FetchError("tidak bisa terhubung: %s"
                          % (getattr(exc, "reason", exc) or exc))
    except Exception as exc:
        raise _FetchError(str(exc))
    try:
        content_type = response.headers.get_content_type() or ""
        charset = _charset_from(response.headers.get("Content-Type", ""), b"")
        data = response.read(max_bytes + 1)
        if len(data) > max_bytes:
            data = data[:max_bytes]
    finally:
        response.close()
    if data[:2] == b"\x1f\x8b":
        try:
            data = gzip.decompress(data)
        except Exception:
            pass
    return content_type, charset, data


def _clean_text(text, max_chars):
    if len(text) > max_chars:
        text = text[:max_chars].rstrip() + "\n\n… (dipotong; pakai URL lain atau terminal untuk sisa)"
    return text


def web_extract(url, max_chars=MAX_TEXT_CHARS, timeout=DEFAULT_TIMEOUT):
    """Fetch a URL and return readable text (HTML or PDF)."""
    url = (url or "").strip()
    if not url.startswith(("http://", "https://")):
        return "URL harus mulai dengan http:// atau https://."
    import ipaddress, os, urllib.parse
    if os.environ.get("FIRE_AGENT_ALLOW_PRIVATE_WEB") == "1":
        pass
    else:
        host = urllib.parse.urlparse(url).hostname or ""
        if host in ("localhost",) or host.endswith(".local"):
            return "Alamat privat diblokir: " + host
        try:
            if ipaddress.ip_address(host).is_private or \
                    ipaddress.ip_address(host).is_loopback:
                return "Alamat privat diblokir: " + host
        except ValueError:
            pass
    try:
        content_type, charset, data = _fetch(url, timeout)
    except _FetchError as exc:
        return "Gagal membuka %s: %s" % (url, exc)
    if not data:
        return "URL kosong jawabannya: " + url
    lowered = content_type.lower()
    if "pdf" in lowered or data[:4] == b"%PDF":
        text = _pdf_text(data)
        if not text or _printable_ratio(text) < 0.35:
            return ("PDF ini tidak memuat teks yang bisa dibaca "
                    "(kemungkinan scan/gambar). Tool ini tidak mengolah gambar.")
        return _clean_text(re.sub(r"\u00a0", " ", text),
                           max(2000, int(max_chars or MAX_TEXT_CHARS)))
    elif "html" in lowered or b"<html" in data[:4096].lower():
        text = _html_to_text(data, url, _charset_from(content_type, data))
    elif "text" in lowered or "json" in lowered:
        text = _decode(data, charset)
    else:
        return ("Isi ini bukan teks yang bisa dibaca (%s). Tool ini membuka "
                "halaman HTML dan PDF; gambar/biner lewat lampiran chat." % content_type)
    text = re.sub(r"\u00a0", " ", text)
    if len(text.strip()) < 40:
        return "Halaman ini tampak kosong atau hanya berisi skrip: " + url
    return _clean_text(text, max(2000, int(max_chars or MAX_TEXT_CHARS)))


def _format_search(results, limit):
    lines = []
    for index, item in enumerate(results[:limit], 1):
        lines.append("%d. %s" % (index, (item.get("title") or "Tanpa judul").strip()))
        lines.append("   %s" % item.get("url", ""))
        snippet = (item.get("snippet") or "").strip()
        if snippet:
            lines.append("   " + snippet)
    return "\n".join(lines)


def _searx_json(base, query, timeout):
    url = base.rstrip("/") + "/search?" + urllib.parse.urlencode(
        {"q": query, "format": "json", "language": "id"})
    request = urllib.request.Request(
        url, headers={"User-Agent": USER_AGENT, "Accept": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            data = json.loads(response.read(MAX_FETCH_BYTES).decode("utf-8", "replace"))
    except Exception:
        return []
    results = []
    for item in data.get("results") or []:
        url = item.get("url") or ""
        if not url.startswith("http"):
            continue
        results.append({"title": item.get("title") or "",
                        "url": url,
                        "snippet": item.get("content") or ""})
    return results


def web_search(query, limit=8, timeout=DEFAULT_TIMEOUT):
    """Search the web; returns numbered titles, URLs and snippets."""
    query = (query or "").strip()
    if not query:
        return "Pertanyaan pencarian kosong."
    try:
        limit = max(3, min(10, int(limit)))
    except (TypeError, ValueError):
        limit = 8
    failures = []
    for base in SEARCH_ENGINES:
        try:
            results = _searx_json(base, query, timeout)
            if results:
                return _format_search(results, limit)
            failures.append(base + " tanpa hasil")
        except Exception:
            failures.append(base)
    for method in ("get", "post"):
        endpoint = "https://html.duckduckgo.com/html/?"
        if method == "post":
            endpoint = "https://html.duckduckgo.com/html/"
        query_string = urllib.parse.urlencode({"q": query})
        try:
            request = urllib.request.Request(
                endpoint + (("?" + query_string) if method == "get" else ""),
                data=(None if method == "get"
                      else query_string.encode()),
                headers={"User-Agent": USER_AGENT,
                         "Content-Type": "application/x-www-form-urlencoded"
                         if method == "post" else "text/html",
                         "Accept": "text/html"})
            with urllib.request.urlopen(request, timeout=timeout) as response:
                body = response.read(MAX_FETCH_BYTES).decode("utf-8", "replace")
        except Exception:
            failures.append("DuckDuckGo " + method)
            continue
        results = _parse_ddg_results(body)
        if results:
            return _format_search(results, limit)
        failures.append("DuckDuckGo " + method + " tanpa hasil")
    return ("Pencarian web gagal: semua sumber yang dicoba tidak memberi "
            "hasil (bisa diblokir/dibatasi). Coba lagi; atau pakai terminal "
            "dengan curl untuk URL yang langsung diketahui.")