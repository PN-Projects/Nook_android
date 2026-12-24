"""Known-answer vectors for the encrypted archive container (ADR-082 items 1 and 2), computed independently of the
Kotlin code with argon2-cffi (the reference C implementation) and the `cryptography` package (not Tink).

    python -m venv .venv && .venv/bin/pip install argon2-cffi==25.1.0 cryptography==46.0.3
    .venv/bin/python tools/vectors/archive_m6b.py

header = "NOOKARCH" || u16 version 1 || u8 KDF 1 || u32 memory KiB 65536 || u8 passes 3 || u8 lanes 4 || salt (32)
key    = Argon2id v1.3 (passphrase, salt, t=3, m=65536 KiB, p=4, 32 bytes, associated data = L("nook/v1/archive/key") || header)
body   = Tink AES-GCM-HKDF streaming (64 KiB segments) under key, associated data = L("nook/v1/archive/content") || header
L(label) || context = u32 big-endian label length || label || context (DomainLabel.associatedData).
The body vector uses a fixed stream salt and nonce prefix so it is reproducible; real archives draw them at random.
"""
import struct

from argon2.low_level import Type, core, ffi, lib
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

SALT = bytes(range(32))
PASSPHRASE = "correct horse battery staple".encode("utf-8")
STREAM_SALT = bytes(range(0x40, 0x60))
PREFIX = bytes.fromhex("a0a1a2a3a4a5a6")
PLAINTEXT = b"nook archive vector"


def labelled(label: str, context: bytes) -> bytes:
    raw = label.encode("utf-8")
    return struct.pack(">I", len(raw)) + raw + context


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


header = b"NOOKARCH" + struct.pack(">HBIBB", 1, 1, 65536, 3, 4) + SALT
assert len(header) == 49
key = argon2id(PASSPHRASE, SALT, labelled("nook/v1/archive/key", header))
body = stream_one_segment(key, labelled("nook/v1/archive/content", header), PLAINTEXT)
print("header", header.hex())
print("key", key.hex())
print("file", (header + body).hex())
