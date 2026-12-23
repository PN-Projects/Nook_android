"""Known answers for M6 attachments (ADR-068, PROTOCOL.md sections 6.2 and 7), computed from the spec tables.

Run: python tools/vectors/transfer_m6.py  (needs the 'cryptography' package for ChaCha20-Poly1305).
HChaCha20 is written here from draft-irtf-cfrg-xchacha section 2.2 and checked against its test vector first.
"""
import struct

from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305


def rotl(v, c):
    return ((v << c) & 0xFFFFFFFF) | (v >> (32 - c))


def quarter(s, a, b, c, d):
    s[a] = (s[a] + s[b]) & 0xFFFFFFFF; s[d] = rotl(s[d] ^ s[a], 16)
    s[c] = (s[c] + s[d]) & 0xFFFFFFFF; s[b] = rotl(s[b] ^ s[c], 12)
    s[a] = (s[a] + s[b]) & 0xFFFFFFFF; s[d] = rotl(s[d] ^ s[a], 8)
    s[c] = (s[c] + s[d]) & 0xFFFFFFFF; s[b] = rotl(s[b] ^ s[c], 7)


def hchacha20(key, nonce16):
    s = [0x61707865, 0x3320646E, 0x79622D32, 0x6B206574]
    s += list(struct.unpack("<8I", key)) + list(struct.unpack("<4I", nonce16))
    for _ in range(10):
        quarter(s, 0, 4, 8, 12); quarter(s, 1, 5, 9, 13); quarter(s, 2, 6, 10, 14); quarter(s, 3, 7, 11, 15)
        quarter(s, 0, 5, 10, 15); quarter(s, 1, 6, 11, 12); quarter(s, 2, 7, 8, 13); quarter(s, 3, 4, 9, 14)
    return struct.pack("<8I", *(s[0:4] + s[12:16]))


def xchacha_seal(key, nonce24, plaintext, ad):
    return ChaCha20Poly1305(hchacha20(key, nonce24[:16])).encrypt(bytes(4) + nonce24[16:], plaintext, ad)


def label(text, context):
    raw = text.encode()
    return struct.pack(">I", len(raw)) + raw + context


# draft-irtf-cfrg-xchacha-03 section 2.2.1.
assert hchacha20(bytes(range(32)), bytes.fromhex("000000090000004a0000000031415927")).hex() == \
    "82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc"

ident = bytes(range(1, 17))
key, index = b"\x42" * 32, 5
nonce = bytes(20) + struct.pack(">I", index)
ad = label("nook/v1/transfer/chunk", ident + struct.pack(">I", index) + b"\x01")
print("chunk", xchacha_seal(key, nonce, b"nook chunk", ad).hex())
