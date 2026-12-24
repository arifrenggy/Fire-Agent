"""ECDSA P-256 approval-signature verification (pure stdlib).

The caller passes the Android Keystore public key explicitly; this
module never reads engine globals or the environment.
"""
import base64
import hashlib


def _b64url_decode(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


# ECDSA P-256 verification, pure stdlib. Android signs approvals with
# SHA256withECDSA in the Keystore; the signature arrives as raw r||s.
_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_A = _P - 3
_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
_G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
      0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)
_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551


def _ec_add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    x1, y1 = p1
    x2, y2 = p2
    if x1 == x2 and (y1 + y2) % _P == 0:
        return None
    if p1 == p2:
        slope = (3 * x1 * x1 + _A) * pow(2 * y1, -1, _P) % _P
    else:
        slope = (y2 - y1) * pow(x2 - x1, -1, _P) % _P
    x3 = (slope * slope - x1 - x2) % _P
    return x3, (slope * (x1 - x3) - y1) % _P


def _ec_mul(k, point):
    result = None
    addend = point
    while k:
        if k & 1:
            result = _ec_add(result, addend)
        addend = _ec_add(addend, addend)
        k >>= 1
    return result


def verify_approval_signature(message, signature_b64, pubkey_b64=None):
    """True only for a valid Keystore signature over the exact message.

    Fail closed: no public key configured, malformed input, or a point
    not on the curve all count as not approved."""
    try:
        pub = _b64url_decode(pubkey_b64 if pubkey_b64 is not None
                             else "")
        sig = _b64url_decode(signature_b64 or "")
        if len(pub) != 64 or len(sig) != 64:
            return False
        q = (int.from_bytes(pub[:32], "big"), int.from_bytes(pub[32:], "big"))
        if (q[1] * q[1] - (q[0] ** 3 + _A * q[0] + _B)) % _P != 0:
            return False
        r = int.from_bytes(sig[:32], "big")
        s = int.from_bytes(sig[32:], "big")
        if not (1 <= r < _N and 1 <= s < _N):
            return False
        z = int.from_bytes(hashlib.sha256(message.encode()).digest(), "big")
        w = pow(s, -1, _N)
        point = _ec_add(_ec_mul(z * w % _N, _G), _ec_mul(r * w % _N, q))
        return point is not None and point[0] % _N == r
    except Exception:
        return False


def approval_message(request_id, approval_id, approved):
    return "fire-approve-v1\n%s\n%s\n%s" % (
        request_id, approval_id, "1" if approved else "0")


def approval_message_v2(request_id, approval_id, approved, scope,
                        content_hash, expires_at):
    """Signed decision bound to the exact card content and expiry.

    scope is one of once|always|session_total (rejected scope is
    always "once"). The UI signs this exact string; the engine
    recomputes content_hash from the pending card description and
    rejects expired or mismatched decisions."""
    return "fire-approve-v2\n%s\n%s\n%s\n%s\n%s\n%s" % (
        request_id, approval_id, "1" if approved else "0",
        scope or "once", content_hash or "", int(expires_at or 0))


def approval_decision_message(request_id, approval_id, decision,
                              reason=""):
    """UI contract (Anggota 2): decision is reject|once|always|
    session_total|tell, signed so scope cannot be raised
    afterwards. Tell appends newline + trimmed reason."""
    message = "fire-approve-v2\n%s\n%s\n%s" % (
        request_id, approval_id, decision)
    reason = str(reason or "").strip()
    if reason:
        message += "\n" + reason
    return message
