# Independent check of the M2 signaling and pairing vectors used by
# core/signaling/src/test/kotlin/nook/core/signaling/KnownAnswerTest.kt and SignalingEnvelopeTest ("frozen signaling frame").
#
# It re-implements PROTOCOL.md sections 2.6 to 2.8 with Python's `cryptography` (X25519, Ed25519) and PyNaCl
# (XChaCha20-Poly1305), not Tink: it re-derives the sender tag, seal key, signature mask and topics from the raw test
# keys, decrypts the Kotlin-made frame (checking that the session nonce and counter travel only inside the sealed
# plaintext and the header carries a separate per-frame salt), unmasks and verifies its signature, and builds a pairing frame that
# the Kotlin test must open. The keys in signaling_m2_inputs.txt come from the seeded test fixtures (Couple(seed = 2026)) and are
# test-only values, never real key material.
#
#   python -m venv .venv && .venv/bin/pip install cryptography==46.0.3 pynacl
#   .venv/bin/python tools/vectors/signaling_m2.py tools/vectors/signaling_m2_inputs.txt
#
# Expected: "ALL CHECKS PASSED" and the hex values embedded in KnownAnswerTest.
import base64, hashlib, hmac, struct, sys
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives import serialization
from nacl.bindings import crypto_aead_xchacha20poly1305_ietf_decrypt as xdec, crypto_aead_xchacha20poly1305_ietf_encrypt as xenc

inp = dict(l.strip().split('=', 1) for l in open(sys.argv[1]) if '=' in l)
h = bytes.fromhex
raw = serialization.Encoding.Raw, serialization.PublicFormat.Raw

def ad(label, ctx=b''):
    l = label.encode()
    return struct.pack('>I', len(l)) + l + ctx

def hkdf(ikm, salt, info, n):
    prk = hmac.new(salt if salt else b'\0' * 32, ikm, hashlib.sha256).digest()
    out, t, i = b'', b'', 1
    while len(out) < n:
        t = hmac.new(prk, t + info + bytes([i]), hashlib.sha256).digest(); out += t; i += 1
    return out[:n]

def pub_ed(seed): return Ed25519PrivateKey.from_private_bytes(seed).public_key().public_bytes(*raw)
def pub_x(priv): return X25519PrivateKey.from_private_bytes(priv).public_key().public_bytes(*raw)
def fp(seed, priv): return hashlib.sha256(b'nook/v1/identity-fingerprint' + pub_ed(seed) + pub_x(priv)).digest()
def b32(b): return base64.b32encode(b).decode().rstrip('=').lower()
u32 = lambda d: struct.pack('>I', d)

a_seed, a_x, b_seed, b_x = (h(inp[k]) for k in ['alice_sign_seed', 'alice_agree_priv', 'bob_sign_seed', 'bob_agree_priv'])
afp, bfp = fp(a_seed, a_x), fp(b_seed, b_x)
assert afp.hex() == inp['alice_fp'] and bfp.hex() == inp['bob_fp'], 'fingerprints'
static = X25519PrivateKey.from_private_bytes(a_x).exchange(X25519PublicKey.from_public_bytes(pub_x(b_x)))
assert static == X25519PrivateKey.from_private_bytes(b_x).exchange(X25519PublicKey.from_public_bytes(pub_x(a_x)))

frame = h(inp['frame'])
HS = 45  # header size: version 2, kind 1, tag 16, timestamp 8, salt 16, length 2
header, L = frame[:HS], struct.unpack('>H', frame[HS - 2:HS])[0]
sealed, wire_sig = frame[HS:HS + L], frame[HS + L:]
assert len(frame) == HS + L + 64 and len(wire_sig) == 64
assert header[0] == 1 and header[1] == int(inp['minor']) and header[2] == 1, 'version and frame kind'
ts = struct.unpack('>Q', header[19:27])[0]
salt = header[27:43]
session_nonce = h(inp['session_nonce'])
assert salt != session_nonce and session_nonce not in frame, 'session nonce must never appear in the clear (ADR-040)'
day = ts // 86_400_000
tag = hkdf(static, b'', ad('nook/v1/signaling/sender-tag', afp + u32(day)), 16)
assert header[3:19] == tag, 'sender tag'
assert ts == int(inp['now']), 'timestamp'
seal_key = hkdf(static, salt, ad('nook/v1/signaling/seal', afp + bfp), 32)
pt = xdec(sealed[24:], ad('nook/v1/signaling/seal', header), sealed[:24], seal_key)
blen = struct.unpack('>H', pt[:2])[0]
content = pt[2:2 + blen]
counter = struct.unpack('>Q', content[16:24])[0]
assert counter == ts * 1024, 'sealed counter = timestamp x 1024'
assert struct.pack('>Q', counter) not in frame, 'counter must never appear in the clear'
assert content == session_nonce + struct.pack('>Q', counter) + bytes([1, 1]), 'plaintext: nonce, counter, Hello(Connect)'
assert not any(pt[2 + blen:]) and len(pt) == 256, 'zero padding to the first bucket'
mask = hkdf(static, salt, ad('nook/v1/signaling/signature-mask', afp + bfp + hashlib.sha256(header + sealed).digest()), 64)
sig = bytes(x ^ y for x, y in zip(wire_sig, mask))
Ed25519PrivateKey.from_private_bytes(a_seed).public_key().verify(sig, ad('nook/v1/signaling/signature', header + sealed))
try:
    Ed25519PrivateKey.from_private_bytes(a_seed).public_key().verify(wire_sig, ad('nook/v1/signaling/signature', header + sealed))
    raise SystemExit('masked signature must not verify')
except Exception as e:
    if isinstance(e, SystemExit): raise

rel = h(inp['relationship'])
room_ab = b32(hkdf(rel, b'', ad('nook/v1/topic/room', afp + bfp + u32(day)), 20))
room_ba = b32(hkdf(rel, b'', ad('nook/v1/topic/room', bfp + afp + u32(day)), 20))
pair_secret = bytes(range(32))
pair_topic = b32(hkdf(pair_secret, b'', ad('nook/v1/topic/pair'), 20))
k_inviter = hkdf(pair_secret, b'', ad('nook/v1/pair/seal', bytes([1])), 32)
k_invitee = hkdf(pair_secret, b'', ad('nook/v1/pair/seal', bytes([2])), 32)
# A PairAbort(SasMismatch) from the inviter, timestamp = now, counter = now * 1024, fixed nonce 0x42 * 24.
p_header = bytes([1, 0, 16]) + struct.pack('>QQH', ts * 1024, ts, 296)
p_typed = bytes([19, 1])
p_plain = struct.pack('>H', len(p_typed)) + p_typed + bytes(256 - 2 - len(p_typed))
p_nonce = bytes([0x42]) * 24
p_frame = p_header + p_nonce + xenc(p_plain, ad('nook/v1/pair/seal', p_header), p_nonce, k_inviter)
assert len(p_frame) == 317
print('day=%d' % day)
print('tag=' + tag.hex())
print('seal_key=' + seal_key.hex())
print('mask=' + mask.hex())
print('room_alice_to_bob=' + room_ab)
print('room_bob_to_alice=' + room_ba)
print('pair_topic=' + pair_topic)
print('pair_frame=' + p_frame.hex())
print('frame_sha256=' + hashlib.sha256(frame).hexdigest())
print('ALL CHECKS PASSED')
