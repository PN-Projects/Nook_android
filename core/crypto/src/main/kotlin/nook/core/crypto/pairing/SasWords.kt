package nook.core.crypto.pairing

/**
 * The 256 words a Short Authentication String is spelled with (ADR-043 item 6). An original list written for Nook:
 * common, concrete English words of 3 to 8 letters, chosen to be easy to say over a phone line, with no homophones
 * and no two words sharing their first four letters. Frozen: the index of each word is part of the protocol (the
 * SAS on both phones must agree), so the list is never reordered or edited, only replaced by a new protocol version.
 */
object SasWords {
    const val COUNT = 256

    val all: List<String> = listOf(
        "otter", "badger", "beaver", "bison", "camel", "coyote", "dolphin", "donkey", "eagle", "falcon", "ferret",
        "giraffe", "hamster", "heron", "jaguar", "koala", "lizard", "llama", "lobster", "magpie", "moose", "panda",
        "parrot", "pelican", "penguin", "rabbit", "raven", "salmon", "shark", "sparrow", "swan", "tiger", "turtle",
        "walrus", "wombat", "zebra", "owl", "fox", "wolf", "crab", "frog", "goose", "horse", "mouse", "kitten",
        "puppy", "robin", "apple", "apricot", "banana", "cherry", "coconut", "grape", "lemon", "mango", "melon",
        "olive", "orange", "papaya", "peach", "plum", "almond", "walnut", "pepper", "carrot", "celery", "garlic",
        "ginger", "onion", "potato", "pumpkin", "radish", "tomato", "turnip", "butter", "cookie", "muffin", "noodle",
        "pancake", "pasta", "pickle", "pretzel", "waffle", "yogurt", "honey", "mustard", "toffee", "anchor", "arrow",
        "basket", "bucket", "bottle", "candle", "castle", "compass", "diamond", "drum", "feather", "guitar",
        "hammer", "helmet", "kettle", "ladder", "lantern", "magnet", "marble", "mirror", "needle", "pencil", "piano",
        "pillow", "puzzle", "ribbon", "rocket", "saddle", "shovel", "spoon", "teapot", "ticket", "trumpet", "tunnel",
        "umbrella", "violin", "wagon", "kite", "window", "zipper", "canyon", "cavern", "cliff", "desert", "forest",
        "glacier", "harbor", "island", "jungle", "lagoon", "meadow", "valley", "volcano", "river", "beach", "autumn",
        "winter", "summer", "spring", "morning", "evening", "sunset", "rainbow", "thunder", "breeze", "comet",
        "planet", "galaxy", "meteor", "orbit", "star", "cloud", "storm", "amber", "bronze", "copper", "crimson",
        "golden", "indigo", "ivory", "jade", "maroon", "scarlet", "silver", "cotton", "denim", "linen", "velvet",
        "wool", "silk", "bakery", "bridge", "cabin", "chapel", "garden", "library", "market", "museum", "palace",
        "school", "temple", "tower", "village", "airport", "station", "bicycle", "canoe", "engine", "kayak",
        "scooter", "subway", "tractor", "trolley", "sled", "circle", "square", "triangle", "spiral", "banjo",
        "cello", "flute", "harp", "oboe", "tuba", "dragon", "giant", "goblin", "wizard", "pirate", "robot", "ninja",
        "happy", "brave", "calm", "clever", "eager", "gentle", "jolly", "lucky", "proud", "quiet", "swift", "wise",
        "cozy", "bold", "jump", "dance", "laugh", "smile", "whisper", "acorn", "bamboo", "cactus", "clover", "daisy",
        "fern", "lily", "lotus", "maple", "orchid", "poppy", "tulip", "willow", "cedar", "pine", "oak", "mint",
        "pixel", "laser",
    )

    init {
        check(all.size == COUNT && all.toSet().size == COUNT) { "Invariant: 256 distinct SAS words" }
    }

    /** The word for one SAS byte. */
    fun of(byte: Byte): String = all[byte.toInt() and BYTE_MASK]

    private const val BYTE_MASK = 0xFF
}
