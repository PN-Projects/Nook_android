"""Known-answer vectors for the buddy backup blob (ADR-104 items 2 and 3), computed independently of the Kotlin code
with argon2-cffi (the reference C implementation) and the `cryptography` package (not Tink), as archive_m6b.py does.

    python -m venv .venv && .venv/bin/pip install argon2-cffi==25.1.0 cryptography==46.0.3
    .venv/bin/python tools/vectors/buddy_m6b.py

header = "NOOKBUDY" || u8 version 1 || u8 content version 1 || u8 secret kind (1 code, the only one) || u8 KDF 1 ||
         u32 memory KiB 65536 || u8 passes 3 || u8 lanes 4 || salt (32)
check  = the top 10 bits of SHA-256(L("nook/v1/buddy/code-check") || 26 data symbols), as two Crockford symbols
key    = Argon2id v1.3 (26 data symbols as ASCII, salt, t=3, m=65536 KiB, p=4, 32 bytes,
         associated data = L("nook/v1/buddy/key") || header)
token  = HKDF-SHA256(key, salt empty, info = L("nook/v1/buddy/return-token") || header, 32 bytes); check = SHA-256(token)
body   = Tink AES-GCM-HKDF streaming (64 KiB segments) under key, associated data = L("nook/v1/buddy/content") || header
L(label) || context = u32 big-endian label length || label || context (DomainLabel.associatedData).
The body vector uses a fixed stream salt and nonce prefix so it is reproducible; real blobs draw them at random.
"""
import hashlib
import struct

from argon2.low_level import Type, core, ffi, lib
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
SALT = bytes(range(32))
DATA = "ABCDEFGHJKMNPQRSTVWXYZ0123"
STREAM_SALT = bytes(range(0x40, 0x60))
PREFIX = bytes.fromhex("a0a1a2a3a4a5a6")
PLAINTEXT = b"nook buddy vector"


def labelled(label: str, context: bytes) -> bytes:
    raw = label.encode("utf-8")
    return struct.pack(">I", len(raw)) + raw + context


def check(data: str) -> str:
    digest = hashlib.sha256(labelled("nook/v1/buddy/code-check", data.encode("ascii"))).digest()
    bits = (digest[0] << 8) | digest[1]
    return ALPHABET[(bits >> 11) & 0x1F] + ALPHABET[(bits >> 6) & 0x1F]


def argon2id(password: bytes, salt: bytes, ad: bytes) -> bytes:
    out = ffi.new("uint8_t[]", 32)
    pwd, slt, add = ffi.new("uint8_t[]", password), ffi.new("uint8_t[]", salt), ffi.new("uint8_t[]", ad)
    ctx = ffi.new("argon2_context *", dict(
        version=19, out=out, outlen=32, pwd=pwd, pwdlen=len(password), salt=slt, saltlen=len(salt),
        secret=ffi.NULL, secretlen=0, ad=add, adlen=len(ad), t_cost=3, m_cost=65536, lanes=4, threads=4,
        allocate_cbk=ffi.NULL, free_cbk=ffi.NULL, flags=lib.ARGON2_DEFAULT_FLAGS))
    assert core(ctx, Type.ID.value) == 0
    return bytes(ffi.buffer(out, 32))


def stream_one_segment(key: bytes, ad: bytes, plaintext: bytes) -> bytes:
    """A single (final) segment: enough for a short body."""
    stream_header = bytes([1 + 32 + 7]) + STREAM_SALT + PREFIX
    segment_key = HKDF(algorithm=hashes.SHA256(), length=32, salt=STREAM_SALT, info=ad).derive(key)
    nonce = PREFIX + struct.pack(">I", 0) + b"\x01"
    return stream_header + AESGCM(segment_key).encrypt(nonce, plaintext, None)


header = b"NOOKBUDY" + struct.pack(">BBBBIBB", 1, 1, 1, 1, 65536, 3, 4) + SALT
assert len(header) == 50
key = argon2id(DATA.encode("ascii"), SALT, labelled("nook/v1/buddy/key", header))
body = stream_one_segment(key, labelled("nook/v1/buddy/content", header), PLAINTEXT)
print("code", DATA + check(DATA))
print("check(00000000000000000000000000)", check("0" * 26))
print("header", header.hex())
print("key", key.hex())
print("file", (header + body).hex())
token = HKDF(algorithm=hashes.SHA256(), length=32, salt=None, info=labelled("nook/v1/buddy/return-token", header)).derive(key)
print("token", token.hex())
print("check", hashlib.sha256(token).hexdigest())
