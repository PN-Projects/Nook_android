"""Independent known-answer check for the mailbox ratchet's derivations (ADR-067, SECURITY_AND_THREAT_MODEL.md 12).

Recomputes, with an RFC 5869 HKDF-SHA256 written here and no Nook code, the values frozen in
core/ratchet MailboxRatchetTest: the mailbox seed of a fixed master secret and TH2, the generation of that TH2, the
initiator-to-responder direction root of a fixed seed, that direction's topic, tag and signing keys (and the Ed25519
public key of the signing seed, when the cryptography package is installed), the day's frame tag and topic bytes, the day seed of a fixed day through the day tree, that day's chain key, and the first two message keys.

Usage: python -I tools/vectors/mailbox_m5b.py   (standard library, plus cryptography for the public key; prints hex)
"""
import hashlib
import hmac
import struct


def label(name, context=b""):
    """DomainLabel.associatedData: 4-byte big-endian label length, the UTF-8 label, then the context."""
    encoded = name.encode()
    return struct.pack(">I", len(encoded)) + encoded + context


def hkdf(ikm, info, salt=b"", length=32):
    prk = hmac.new(salt if salt else b"\x00" * 32, ikm, hashlib.sha256).digest()
    out, block, counter = b"", b"", 1
    while len(out) < length:
        block = hmac.new(prk, block + info + bytes([counter]), hashlib.sha256).digest()
        out += block
        counter += 1
    return out[:length]


def seq(base, n=32):
    return bytes(((base + i) & 0xFF) for i in range(n))


MASTER = seq(0x10)
SEED = seq(0x40)
TH2 = seq(0x90)
DAY = 20_445  # 2025-12-23

mailbox_seed = hkdf(MASTER, label("nook/v1/mailbox/seed"), salt=TH2)
generation = int.from_bytes(hashlib.sha256(label("nook/v1/mailbox/generation", TH2)).digest()[:8], "big", signed=True)
root = hkdf(SEED, label("nook/v1/mailbox/direction/initiator"))
topic_key = hkdf(root, label("nook/v1/mailbox/topic-key"))
tag_key = hkdf(root, label("nook/v1/mailbox/tag-key"))
sign_key = hkdf(root, label("nook/v1/mailbox/sign-key"))
tag = hkdf(tag_key, label("nook/v1/mailbox/tag", struct.pack(">I", DAY)))[:8]
topic = hkdf(topic_key, label("nook/v1/topic/mailbox", struct.pack(">I", DAY)))[:20]
node = root
for depth in range(32):
    bit = (DAY >> (31 - depth)) & 1
    node = hkdf(node, label("nook/v1/mailbox/next-day", bytes([bit])))
day_seed = node
chain = hkdf(day_seed, label("nook/v1/mailbox/chain"))
key0 = hkdf(chain, label("nook/v1/mailbox/message-key"))
chain1 = hkdf(chain, label("nook/v1/mailbox/next-chain"))
key1 = hkdf(chain1, label("nook/v1/mailbox/message-key"))

print("mailbox_seed", mailbox_seed.hex())
print("generation", generation)
print("root", root.hex())
print("topic_key", topic_key.hex())
print("tag_key", tag_key.hex())
print("sign_key", sign_key.hex())
try:
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

    public = Ed25519PrivateKey.from_private_bytes(sign_key).public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)
    print("sign_public", public.hex())
except ImportError:
    print("sign_public (install cryptography to print it)")
print("tag", tag.hex())
print("topic", topic.hex())
print("day_seed", day_seed.hex())
print("chain", chain.hex())
print("key0", key0.hex())
print("key1", key1.hex())
