# Independent check of the M3 pairing handshake vectors used by
# core/signaling/src/test/kotlin/nook/core/signaling/PairingHandshakeTest.kt ("match the independent implementation").
#
# It re-implements PROTOCOL.md sections 2.5 and 2.8.1 with Python's `cryptography` (X25519, Ed25519) and hashlib/hmac,
# not Tink. From the invitee's private inputs and the inviter's public values it recomputes the commitment, both
# transcripts, the handshake secret, both key confirmations and signatures (Ed25519 is deterministic), both verified
# tokens, the relationship secret, the safety words and the invitation text, and checks them against the values the
# Kotlin test printed. The keys in pairing_m3_inputs.txt are test-only values from seeded fixtures, never real keys.
#
#   python tools/vectors/pairing_m3.py tools/vectors/pairing_m3_inputs.txt
#
# Expected: "ALL CHECKS PASSED" and the constants embedded in PairingHandshakeTest.
import base64, hashlib, hmac, re, struct, sys
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives import serialization

inp = dict(l.rstrip('\n').split('=', 1) for l in open(sys.argv[1]) if '=' in l and not l.startswith('#'))
h = bytes.fromhex
raw = serialization.Encoding.Raw, serialization.PublicFormat.Raw

def L(label, ctx=b''):
    l = label.encode()
    return struct.pack('>I', len(l)) + l + ctx

def hkdf(ikm, salt, info, n=32):
    prk = hmac.new(salt if salt else b'\0' * 32, ikm, hashlib.sha256).digest()
    out, t, i = b'', b'', 1
    while len(out) < n:
        t = hmac.new(prk, t + info + bytes([i]), hashlib.sha256).digest(); out += t; i += 1
    return out[:n]

sha = lambda b: hashlib.sha256(b).digest()
pub_ed = lambda seed: Ed25519PrivateKey.from_private_bytes(seed).public_key().public_bytes(*raw)
pub_x = lambda priv: X25519PrivateKey.from_private_bytes(priv).public_key().public_bytes(*raw)
dh = lambda priv, pub: X25519PrivateKey.from_private_bytes(priv).exchange(X25519PublicKey.from_public_bytes(pub))

expiry = int(inp['expiry'])
ps = h(inp['pairing_secret'])
sI, aI = pub_ed(h(inp['inviter_sign_seed'])), pub_x(h(inp['inviter_agree_priv']))
e_seed, e_agree, e_eph, nE = (h(inp[k]) for k in ['invitee_sign_seed', 'invitee_agree_priv', 'invitee_ephemeral_priv', 'invitee_nonce'])
sE, aE, eE = pub_ed(e_seed), pub_x(e_agree), pub_x(e_eph)
eI, nI = h(inp['inviter_ephemeral_pub']), h(inp['inviter_nonce'])

# Invitation (section 2.5).
minor = int(inp['minor'])  # the protocol minor the Kotlin build writes (PROTOCOL.md section 10)
body = bytes([1, minor]) + struct.pack('>q', expiry) + sI + aI + ps + struct.pack('>H', 7)
checksum = sha(L('nook/v1/pair/invitation', body))[:4]
text = 'NOOK1:' + base64.b32encode(body + checksum).decode().rstrip('=')
assert len(text) == 6 + 180

# Handshake (section 2.8.1).
commitment = sha(L('nook/v1/pair/commit', nE))
th1 = sha(L('nook/v1/pair/transcript', bytes([1, minor]) + struct.pack('>q', expiry) + sI + aI + sE + aE + eE + commitment + eI + nI))
assert th1.hex() == inp['th1'], 'TH1'
th2 = sha(L('nook/v1/pair/transcript-final', th1 + nE))
# ADR-072 amendment item 14: a restore code's TH1 has its own label over the same fields.
th1_restore = sha(L('nook/v1/pair/restore-transcript', bytes([1, minor]) + struct.pack('>q', expiry) + sI + aI + sE + aE + eE + commitment + eI + nI))
assert th1_restore != th1
assert th2.hex() == inp['th2'], 'TH2'
hs = hkdf(dh(e_eph, eI) + dh(e_agree, aI) + ps, th1, L('nook/v1/pair/handshake'))
K = lambda label, transcript: hkdf(hs, b'', L(label, transcript))
assert K('nook/v1/pair/confirm/inviter', th1).hex() == inp['inviter_confirmation'], 'inviter confirmation'
assert K('nook/v1/pair/confirm/invitee', th2).hex() == inp['invitee_confirmation'], 'invitee confirmation'
Ed25519PublicKey.from_public_bytes(sI).verify(h(inp['inviter_signature']), L('nook/v1/pair/sign/inviter', th1))
sigE = Ed25519PrivateKey.from_private_bytes(e_seed).sign(L('nook/v1/pair/sign/invitee', th2))
assert sigE.hex() == inp['invitee_signature'], 'invitee signature'
vI, vE = K('nook/v1/pair/verified/inviter', th2), K('nook/v1/pair/verified/invitee', th2)
assert vI.hex() == inp['verified_inviter'] and vE.hex() == inp['verified_invitee'], 'verified tokens'
# ADR-047: abort proofs, K(abort/<sender role>, transcript || reason byte). Reasons: 1 SasMismatch, 2 Expired,
# 3 Cancelled, 4 Failure. TH2 while comparing; TH1 for an inviter that has not yet received PairConfirm.
abI = K('nook/v1/pair/abort/inviter', th2 + bytes([3]))
abE = K('nook/v1/pair/abort/invitee', th2 + bytes([1]))
abI_early = K('nook/v1/pair/abort/inviter', th1 + bytes([2]))
rel = K('nook/v1/pair/relationship', th2)
assert rel.hex() == inp['relationship'], 'relationship secret'

src = open('core/crypto/src/main/kotlin/nook/core/crypto/pairing/SasWords.kt', encoding='utf-8').read()
words = re.findall(r'"([a-z]+)"', src[src.index('listOf('):])
assert len(words) == 256 and len(set(words)) == 256, 'word list'
sas = ' '.join(words[b] for b in sha(L('nook/v1/pair/sas', th2))[:4])
assert sas == inp['sas'], 'safety words'

print('TH2', th2.hex())
print('VERIFIED_INVITER', vI.hex())
print('VERIFIED_INVITEE', vE.hex())
print('RELATIONSHIP', rel.hex())
print('ABORT_INVITER', abI.hex())
print('ABORT_INVITEE', abE.hex())
print('ABORT_INVITER_EARLY', abI_early.hex())
print('SAS', sas)
print('RESTORE_TH1', th1_restore.hex())
print('INVITATION_TEXT', text)
print('ALL CHECKS PASSED')
