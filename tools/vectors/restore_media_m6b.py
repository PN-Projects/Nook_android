"""Known-answer vector for restore transfer keys (ADR-073 item 2), computed independently of the Kotlin code.

key = HKDF-SHA256(ikm = secret, salt = empty, info = L(label) || message id, length 32), where
L(label) || context = u32 big-endian label length || label || context (DomainLabel.associatedData).
Uses only the standard library (hmac, hashlib); checks HKDF on RFC 5869 test case 3 first.
"""
import hashlib
import hmac
import struct


def hkdf_sha256(ikm: bytes, salt: bytes, info: bytes, length: int) -> bytes:
    prk = hmac.new(salt or b"\x00" * 32, ikm, hashlib.sha256).digest()
    out, block, counter = b"", b"", 1
    while len(out) < length:
        block = hmac.new(prk, block + info + bytes([counter]), hashlib.sha256).digest()
        out += block
        counter += 1
    return out[:length]


def labelled(label: str, context: bytes) -> bytes:
    raw = label.encode("utf-8")
    return struct.pack(">I", len(raw)) + raw + context


# RFC 5869 appendix A.3: empty salt and info.
rfc = hkdf_sha256(bytes.fromhex("0b" * 22), b"", b"", 42)
assert rfc.hex() == ("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d"
                     "9d201395faa4b61a96c8"), rfc.hex()

secret = bytes(range(32))
message_id = bytes(range(0xA0, 0xB0))
key = hkdf_sha256(secret, b"", labelled("nook/v1/restore/transfer-key", message_id), 32)
print("RESTORE_TRANSFER_KEY", key.hex())
print("ALL CHECKS PASSED")
