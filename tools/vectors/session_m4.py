"""Independent known-answer check for the session key schedule (PROTOCOL.md section 3.1, ADR-060, ADR-062).

Recomputes TH, TH2, the master secret, both direction keys, the initiator-to-responder control-channel key and the
initiator's media key from the fixed inputs of core/crypto SessionKeyScheduleTest, using the Python `cryptography`
package and an RFC 5869 HKDF-SHA256 written here, so the frozen values in the Kotlin test are checked against a
second implementation. The ML-KEM shared secret is a fixed input here (ML-KEM itself is checked against NIST's ACVP
vectors in MlKemKnownAnswerTest); the ML-KEM key and ciphertext enter the transcript as digests of fixed bytes.

Usage: python -I tools/vectors/session_m4.py   (needs `cryptography`; prints the seven hex values)
"""
import hashlib
import hmac
import struct

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey


def raw(private_key):
    return private_key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)


def seq(base, n=32):
    return bytes(((base + i) & 0xFF) for i in range(n))


def label(name, context=b""):
    """DomainLabel.associatedData: 4-byte big-endian label length, the UTF-8 label, then the context."""
    encoded = name.encode()
    return struct.pack(">i", len(encoded)) + encoded + context


def hkdf(ikm, salt, info, length=32):
    prk = hmac.new(salt or bytes(32), ikm, hashlib.sha256).digest()
    out, block, counter = b"", b"", 1
    while len(out) < length:
        block = hmac.new(prk, block + info + bytes([counter]), hashlib.sha256).digest()
        out += block
        counter += 1
    return out[:length]


def dh(private, public):
    return X25519PrivateKey.from_private_bytes(private).exchange(X25519PublicKey.from_public_bytes(public))


def party(base):
    return {
        "signing": Ed25519PrivateKey.from_private_bytes(seq(base)),
        "agreement_private": seq(base + 40),
        "agreement": raw(X25519PrivateKey.from_private_bytes(seq(base + 40))),
        "ephemeral_private": seq(base + 80),
        "ephemeral": raw(X25519PrivateKey.from_private_bytes(seq(base + 80))),
        "nonce": seq(base + 120),
    }


def main():
    initiator, responder = party(1), party(7)
    relationship = bytes(((i * 3) & 0xFF) for i in range(32))
    kem_key = bytes(((i * 7 + 1) & 0xFF) for i in range(1184))
    kem_ciphertext = bytes(((i * 11 + 3) & 0xFF) for i in range(1088))
    kem_secret = seq(200)

    def kem_digest(data):
        return hashlib.sha256(label("nook/v2/session/kem", data)).digest()

    fields = [
        bytes([9] * 16),  # session nonce
        bytes([1] * 32),  # initiator DTLS fingerprint
        bytes([2] * 32),  # responder DTLS fingerprint
        raw(initiator["signing"]), initiator["agreement"],
        raw(responder["signing"]), responder["agreement"],
        initiator["ephemeral"], initiator["nonce"], kem_digest(kem_key),
        responder["ephemeral"], responder["nonce"], kem_digest(kem_ciphertext),
    ]
    th = hashlib.sha256(label("nook/v2/session/transcript", bytes([2, 0]) + b"".join(fields))).digest()
    signature = responder["signing"].sign(label("nook/v2/session/sign/responder", th))
    th2 = hashlib.sha256(label("nook/v2/session/transcript-final", th + signature + bytes([2, 0]))).digest()
    ikm = (
        dh(initiator["ephemeral_private"], responder["ephemeral"])
        + dh(initiator["ephemeral_private"], responder["agreement"])
        + dh(initiator["agreement_private"], responder["ephemeral"])
        + kem_secret
        + relationship
    )
    master = hkdf(ikm, th, label("nook/v2/session/handshake"))
    i2r = hkdf(master, th2, label("nook/v1/session/key/initiator"))
    r2i = hkdf(master, th2, label("nook/v1/session/key/responder"))
    control = hkdf(i2r, b"", label("nook/v1/session/channel-key", bytes([0])))
    media = hkdf(i2r, b"", label("nook/v2/session/media-key"))
    for name, value in [("TH", th), ("TH2", th2), ("MASTER", master), ("I2R", i2r), ("R2I", r2i),
                        ("CONTROL_I2R", control), ("MEDIA_I2R", media)]:
        print(f"KAT_{name} = {value.hex()}")


if __name__ == "__main__":
    main()
