"""Known-answer vectors for Intimacy Mode's mutual match and pair key (ADR-109 items 3 and 6), computed independently
of the Kotlin code with the Python standard library only (hashlib, hmac) and a from-scratch RFC 7748 X25519.

    python tools/vectors/intimacy_m9g.py

L(label) || context = u32 big-endian label length || label || context (DomainLabel.associatedData).
point(t)  = the first c in 0..255 for which u = SHA-256(L("nook/v1/intimacy/match") || u16 t || u8 c), top bit of
            the last byte cleared, is the u-coordinate of a point on curve25519 itself (u < p and u^3 + A u^2 + u a
            square mod p), never its twist                                                    (MutualMatch.point)
on_curve  = the Legendre test above; every round-1 value, real or dummy, passes it        (MutualMatch.onCurve)
blind     = X25519(scalar, u)                                                                 (MutualMatch.blind)
pair key  = HKDF-SHA256(ikm = X25519(a, B), salt = lo || hi, info = "nook/v1/intimacy/pair-key", 32)
            where A = X25519(a, 9), B = X25519(b, 9) and lo, hi are A and B in unsigned byte order (PairSeal.derive)

Scalars: a = 00 01 .. 1f, b = 20 21 .. 3f. The frozen values are pinned by feature/intimacy MutualMatchTest and
PairSealTest; running this script recomputes every one of them and fails if any differs.
"""
import hashlib
import hmac
import struct

P = 2**255 - 19
A = 486662
A24 = 121665


def labelled(label: str, context: bytes) -> bytes:
    raw = label.encode("utf-8")
    return struct.pack(">I", len(raw)) + raw + context


def clamp(k: bytes) -> int:
    b = bytearray(k)
    b[0] &= 248
    b[31] &= 127
    b[31] |= 64
    return int.from_bytes(b, "little")


def x25519(k: bytes, u: bytes) -> bytes:
    """RFC 7748 section 5, the Montgomery ladder, constant-time in structure (not needed for test vectors)."""
    scalar = clamp(k)
    ub = bytearray(u)
    ub[31] &= 127
    x1 = int.from_bytes(ub, "little") % P
    x2, z2, x3, z3, swap = 1, 0, x1, 1, 0
    for t in reversed(range(255)):
        bit = (scalar >> t) & 1
        swap ^= bit
        if swap:
            x2, x3 = x3, x2
            z2, z3 = z3, z2
        swap = bit
        a = (x2 + z2) % P
        aa = a * a % P
        b = (x2 - z2) % P
        bb = b * b % P
        e = (aa - bb) % P
        c = (x3 + z3) % P
        d = (x3 - z3) % P
        da = d * a % P
        cb = c * b % P
        x3 = (da + cb) ** 2 % P
        z3 = x1 * (da - cb) ** 2 % P
        x2 = aa * bb % P
        z2 = e * (aa + A24 * e) % P
    if swap:
        x2, x3 = x3, x2
        z2, z3 = z3, z2
    return (x2 * pow(z2, P - 2, P) % P).to_bytes(32, "little")


def on_curve(u_bytes: bytes) -> bool:
    """True when u is canonical and lies on curve25519 (not its twist): one Legendre symbol."""
    if len(u_bytes) != 32 or u_bytes[31] & 0x80:
        return False
    u = int.from_bytes(u_bytes, "little")
    if u >= P:
        return False
    rhs = (u * u * u + A * u * u + u) % P
    return rhs == 0 or pow(rhs, (P - 1) // 2, P) == 1


def point(topic: int) -> bytes:
    for counter in range(256):
        context = struct.pack(">HB", topic, counter)
        digest = bytearray(hashlib.sha256(labelled("nook/v1/intimacy/match", context)).digest())
        digest[31] &= 0x7F
        if on_curve(bytes(digest)):
            return bytes(digest)
    raise AssertionError("no point on the curve")


def hkdf(ikm: bytes, salt: bytes, info: bytes, length: int) -> bytes:
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    out, block, counter = b"", b"", 1
    while len(out) < length:
        block = hmac.new(prk, block + info + bytes([counter]), hashlib.sha256).digest()
        out += block
        counter += 1
    return out[:length]


# RFC 7748 section 5.2 first test vector: proves the ladder above before it is trusted.
RFC_K = bytes.fromhex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4")
RFC_U = bytes.fromhex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")
assert x25519(RFC_K, RFC_U).hex() == "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"

SCALAR_A = bytes(range(32))
SCALAR_B = bytes(range(32, 64))
BASE = (9).to_bytes(32, "little")

EXPECTED = {
    "point1": "fcdaf9b16c13f404a695300c11bd9f0b4dd60dfde6dc495e301e68eb41b5ba11",
    "point24": "6e2736b33b9628cc9ada3b37ac8a5ce2b8113ae2a1766617ae75349e24c40a13",
    "blindA1": "90c5c87f6e9416c6891b508c978c1d15d82a872ee5bc2496d4a3c0c351092f39",
    "double1": "bafb52499725b8da2d170a79256336197c971b9bea46bed6a89cc8dbb6d3a149",
    "publicA": "8f40c5adb68f25624ae5b214ea767a6ec94d829d3d7b5e1ad1ba6f3e2138285f",
    "publicB": "358072d6365880d1aeea329adf9121383851ed21a28e3b75e965d0d2cd166254",
    "pairKey": "7cdf9de233ff09f4d0ea4ebdbb91650ed50e13cad6bb6a09a43e60c9650f196a",
}


def compute() -> dict:
    # Every topic maps onto the curve, and blinding keeps a value there: a real value and a dummy X25519(r, 9) have
    # the same side, so the side of a round-1 value says nothing about the answer.
    for topic in range(1, 25):
        assert on_curve(point(topic)), f"topic {topic} is on the twist"
        assert on_curve(x25519(SCALAR_A, point(topic)))
    assert on_curve(x25519(SCALAR_B, BASE))
    twist = next(bytes([i]) + bytes(31) for i in range(2, 256) if not on_curve(bytes([i]) + bytes(31)))
    assert not on_curve(x25519(SCALAR_A, twist)), "X25519 keeps a twist point on the twist"
    p1 = point(1)
    a1 = x25519(SCALAR_A, p1)
    double = x25519(SCALAR_B, a1)
    assert double == x25519(SCALAR_A, x25519(SCALAR_B, p1)), "X25519 blinding must commute"
    public_a = x25519(SCALAR_A, BASE)
    public_b = x25519(SCALAR_B, BASE)
    lo, hi = sorted([public_a, public_b])
    shared = x25519(SCALAR_A, public_b)
    assert shared == x25519(SCALAR_B, public_a)
    key = hkdf(shared, lo + hi, b"nook/v1/intimacy/pair-key", 32)
    return {
        "point1": p1.hex(),
        "point24": point(24).hex(),
        "blindA1": a1.hex(),
        "double1": double.hex(),
        "publicA": public_a.hex(),
        "publicB": public_b.hex(),
        "pairKey": key.hex(),
    }


if __name__ == "__main__":
    values = compute()
    for name, value in values.items():
        expected = EXPECTED[name]
        if expected is not None:
            assert value == expected, f"{name} differs"
        print(f"{name} = {value}")
