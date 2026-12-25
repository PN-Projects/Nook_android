"""Known-answer vectors for the game primitives and the daily question pick (ADR-095 item 2), computed independently
of the Kotlin code with the Python standard library only (hashlib).

    python tools/vectors/games_m9c.py

L(label) || context = u32 big-endian label length || label || context (DomainLabel.associatedData).
commitment  = SHA-256(L("nook/v1/game/commit") || u32 len(ctx) || ctx || nonce (32) || secret)   (CommitReveal)
pair seed   = SHA-256(L("nook/v1/game/pair-seed") || u8 len || lower key || u8 len || higher key)
              with the two keys in unsigned byte order                                            (PairSeed)
order       = Fisher-Yates from the last index down, j uniform in 0..i by rejection from big-endian u32 words of
              SHA-256(L("nook/v1/game/order") || seed || u32 counter), counter from 0             (SeededOrder)
daily pick  = for date d (epoch day) and n = 90: cycle c = floor(d / n), position p = d mod n, card id
              order(seed || i64 c)[p] + 1; if order(c)[0] equals order(c - 1)[n - 1], positions 0 and 1 are swapped
                                                                                                   (DailyDeck)

The frozen values are pinned by core/games CommitRevealTest and SeededOrderTest, and by feature/play DailyDeckTest.
Running this script recomputes every one of them and fails if any differs.
"""
import hashlib
import struct


def labelled(label: str, context: bytes) -> bytes:
    raw = label.encode("utf-8")
    return struct.pack(">I", len(raw)) + raw + context


def commitment(context: bytes, nonce: bytes, secret: bytes) -> bytes:
    assert len(nonce) == 32
    prefixed = struct.pack(">I", len(context)) + context
    return hashlib.sha256(labelled("nook/v1/game/commit", prefixed) + nonce + secret).digest()


def pair_seed(key_a: bytes, key_b: bytes) -> bytes:
    # Python compares bytes as unsigned, lexicographically, shorter first on a common prefix: as PairSeed does.
    low, high = sorted([key_a, key_b])
    context = bytes([len(low)]) + low + bytes([len(high)]) + high
    return hashlib.sha256(labelled("nook/v1/game/pair-seed", context)).digest()


def words(seed: bytes):
    prefix = labelled("nook/v1/game/order", seed)
    counter = 0
    while True:
        block = hashlib.sha256(prefix + struct.pack(">I", counter)).digest()
        counter += 1
        for i in range(0, 32, 4):
            yield struct.unpack(">I", block[i:i + 4])[0]


def permutation(seed: bytes, size: int) -> list:
    order = list(range(size))
    stream = words(seed)
    for i in range(size - 1, 0, -1):
        bound = i + 1
        limit = (1 << 32) - (1 << 32) % bound
        while True:
            word = next(stream)
            if word < limit:
                j = word % bound
                break
        order[i], order[j] = order[j], order[i]
    return order


EDITION_SIZE = 90


def raw_order(seed: bytes, cycle: int) -> list:
    return permutation(seed + struct.pack(">q", cycle), EDITION_SIZE)


def daily_pick(seed: bytes, day: int) -> int:
    cycle, position = divmod(day, EDITION_SIZE)  # floor division, as Math.floorDiv / floorMod
    order = raw_order(seed, cycle)
    if order[0] == raw_order(seed, cycle - 1)[-1]:
        order[0], order[1] = order[1], order[0]
    return order[position] + 1


def check(name: str, actual, expected) -> None:
    print(f"{name}: {actual}")
    assert actual == expected, f"{name}: expected {expected}"


def main() -> None:
    context = bytes([1, 2, 3, 4, 5])
    nonce = bytes(range(32))
    check("commit yes", commitment(context, nonce, b"yes").hex(),
          "f3c538712626a3916287ebd9ea3afddcf62b1653af54d1d97fa5f53bf27085ae")
    check("commit empty", commitment(b"", b"\xaa" * 32, b"").hex(),
          "f827b41e340cc17ec33a3491e198c4fe70dfb0637a85f09a33c20e5921a57869")
    check("commit utf8", commitment(context, nonce, "Meet me at the café ☕".encode("utf-8")).hex(),
          "cca514893097593f5de68f797bcca1f4314847d689e8fdec3cb0a6f2eaa89139")

    a, b = b"\x01" * 32, b"\x02" * 32
    check("pair seed", pair_seed(a, b).hex(), "7a85903cd29ecae2130274674caa2231a571ad80437cdb4e48e7e0982160eed8")
    assert pair_seed(a, b) == pair_seed(b, a)
    high = b"\x80" + b"\x00" * 31
    low = b"\x7f" + b"\xff" * 31
    check("pair seed unsigned", pair_seed(high, low).hex(),
          "a10d24406084443b9433205c1200a7aaf783727bf8cdad27a087ab42ea976805")

    check("order nook/10", permutation(b"nook", 10), [3, 2, 7, 0, 1, 5, 8, 6, 4, 9])
    check("order zeros/16", permutation(bytes(32), 16), [5, 10, 14, 13, 3, 2, 9, 8, 11, 12, 0, 4, 15, 7, 6, 1])

    days = [20_812, 20_813, 20_814, 20_899, 20_900, 18_262]
    test_seed = bytes((i * 7) & 0xFF for i in range(32))  # feature/play PlayPhone.PAIR_SEED
    check("daily pick", [daily_pick(test_seed, d) for d in days], [70, 42, 18, 8, 9, 86])
    check("daily pick other", [daily_pick(bytes(range(32)), d) for d in days], [23, 74, 34, 74, 52, 14])
    check("cycle boundary swap", [daily_pick(test_seed, d) for d in (18_719, 18_720, 18_721)], [29, 33, 29])
    print("all vectors match")


if __name__ == "__main__":
    main()
