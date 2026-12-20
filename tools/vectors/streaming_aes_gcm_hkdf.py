# Independent encoder for the frozen vault streaming vector used by
# core/crypto/src/test/kotlin/nook/core/crypto/KnownAnswerTest.kt ("streaming vault format decrypts frozen ciphertexts").
#
# It re-implements Tink's documented AES-GCM-HKDF streaming wire format with Python's `cryptography` package (not Tink),
# so a Tink upgrade that changed the on-disk vault format would fail the Kotlin test.
#
#   python -m venv .venv && .venv/bin/pip install cryptography==46.0.3
#   .venv/bin/python tools/vectors/streaming_aes_gcm_hkdf.py core/crypto/src/test/resources/vectors/streaming-aes-gcm-hkdf-v1.bin
#
# Expected output: ctsha 0fc77f30..., ptsha 1fdbbd35..., and the short "nook" vector hex embedded in the test.
# Format: header = len(1) || salt(32) || nonce prefix(7); segment key = HKDF-SHA256(key, salt, info = associated data);
# segment nonce = prefix || segment index (4, big-endian) || last-segment flag (1); 64 KiB ciphertext segments.
import struct, sys, hashlib
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives import hashes
KEY = bytes(range(32)); SALT = bytes(range(0x40, 0x60)); PREFIX = bytes.fromhex("a0a1a2a3a4a5a6")
SEG = 64 * 1024; TAG = 16
label = b"nook/v1/vault/file-content"; ad = struct.pack(">I", len(label)) + label + b"vector"
def encrypt(pt):
    header = bytes([1 + 32 + 7]) + SALT + PREFIX
    k = HKDF(algorithm=hashes.SHA256(), length=32, salt=SALT, info=ad).derive(KEY)
    g = AESGCM(k); out = bytearray(header)
    first = SEG - len(header) - TAG; rest = SEG - TAG
    chunks = []; pos = 0; size = first
    while True:
        chunk = pt[pos:pos + size]; pos += len(chunk)
        last = pos >= len(pt)
        # Tink: a plaintext that exactly fills a segment still ends there only if nothing follows.
        chunks.append((chunk, last))
        if last: break
        size = rest
    for i, (c, last) in enumerate(chunks):
        out += g.encrypt(PREFIX + struct.pack(">I", i) + bytes([1 if last else 0]), c, None)
    return bytes(out)
pt = bytes((i * 7 + 3) % 256 for i in range(SEG + 1000))
ct = encrypt(pt)
open(sys.argv[1], "wb").write(ct)
small = encrypt(b"nook")
print("len", len(ct), "ptsha", hashlib.sha256(pt).hexdigest(), "ctsha", hashlib.sha256(ct).hexdigest())
print("small", small.hex())
print("ad", ad.hex())
