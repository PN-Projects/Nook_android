package nook.core.signaling

import kotlinx.coroutines.CoroutineScope
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.testing.FakeClock
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SeededRandomSource

internal fun <T> Outcome<T>.value(): T =
    (this as? Outcome.Success)?.value ?: throw AssertionError("expected success: $this")

internal fun Outcome<*>.code(): ErrorCode? = errorOrNull()?.code

internal fun identity(seed: Long): LocalIdentityKeys {
    val random = SeededRandomSource(seed)
    return IdentityKeyManager(FakeKeyWrapper(random), random, FakeClock()).create().value().second
}

/** Two pinned identities and their shared relationship secret, as M3 pairing will leave them. */
internal class Couple(seed: Long = 1) {
    val alice = identity(seed)
    val bob = identity(seed + 1)
    val relationship: SecretBytes = SecretBytes.random(32, SeededRandomSource(seed + 2))

    fun aliceKeyring() = SignalingKeyring.create(alice, bob.signing.publicKey, bob.agreement.publicKey).value()

    fun bobKeyring() = SignalingKeyring.create(bob, alice.signing.publicKey, alice.agreement.publicKey).value()
}

/** One phone's full signaling stack over the given transports. */
internal class Phone(
    keyring: SignalingKeyring,
    relationship: SecretBytes,
    brokers: List<Broker>,
    clock: NookClock,
    random: SecureRandomSource,
) {
    val topics = RoomTopics(relationship, keyring.local, keyring.partner)
    val fanout = BrokerFanout(brokers, clock, random)
    val channel =
        SignalingChannel(
            fanout,
            topics,
            SignalingSealer(keyring, random),
            SignalingOpener(keyring, clock),
            clock
        )

    fun start(scope: CoroutineScope) {
        fanout.start(scope)
        channel.start(scope)
    }
}

/** A fake clock pinned to a readable UTC instant for envelope tests. */
internal fun clockAt(
    epochMillis: Long = FakeClock.DEFAULT_START_MILLIS + 12 * 3_600_000L
) = FakeClock(wallMillis = epochMillis)
