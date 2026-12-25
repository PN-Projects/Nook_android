package nook.feature.together

import nook.core.protocol.chat.MessageId

/** A distinct identifier for test number [n]: the counter sits in the last four bytes of the random part. */
internal fun testId(timeMillis: Long, n: Int): MessageId {
    val random = ByteArray(RANDOM_BYTES)
    for (i in 0 until Int.SIZE_BYTES) random[RANDOM_BYTES - 1 - i] = (n ushr (i * Byte.SIZE_BITS)).toByte()
    return MessageId.of(timeMillis, random)
}

private const val RANDOM_BYTES = 10
