package nook.core.rtc

import nook.core.common.egress.EgressEndpoint
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class IceServersTest {

    @Test
    fun turnUrisParseTheSupportedFormsOnly() {
        assertEquals(TurnUri(false, "relay.example.org", 3478, null), TurnUri.parse("turn:relay.example.org"))
        assertEquals(TurnUri(true, "relay.example.org", 5349, null), TurnUri.parse(" TURNS:Relay.Example.org "))
        assertEquals(
            TurnUri(false, "192.0.2.7", 443, TurnUri.Transport.Tcp),
            TurnUri.parse("turn:192.0.2.7:443?transport=tcp"),
        )
        assertEquals(TurnUri(true, "2001:db8::1", 5349, null), TurnUri.parse("turns:[2001:db8::1]"))
        listOf(
            "", "stun:x.org", "http://x.org", "turn:", "turn:x.org:0", "turn:x.org:70000", "turn:x.org:12a",
            "turn:x.org?transport=sctp", "turn:user@x.org", "turn:x.org/path", "turn:x .org", "turn:é.org",
            "turn:" + "a".repeat(TurnUri.MAX_LENGTH),
        ).forEach { assertNull(it, TurnUri.parse(it)) }
    }

    @Test
    fun parsingIsTotalAndRoundTrips() {
        val random = Random(7)
        val alphabet = "turns:[]?=.:-0123456789abcdefTURNxyz/@ "
        repeat(20_000) {
            val text = String(CharArray(random.nextInt(0, 40)) { alphabet[random.nextInt(alphabet.length)] })
            TurnUri.parse(text)?.let { parsed -> assertEquals(parsed, TurnUri.parse(parsed.toUrl())) }
        }
    }

    @Test
    fun onlyAuthorisedServersReachTheConfiguration() {
        val turn = TurnServer(checkNotNull(TurnUri.parse("turns:relay.example.org")), "user", "secret")
        val policy = EgressPolicy(IceDefaults.stun.toSet())
        val withoutTurn = IceConfigs.build(policy, turn, relayOnly = false)
        assertEquals(3, withoutTurn.servers.size)
        assertTrue(withoutTurn.servers.all { it.urls.single().startsWith("stun:") && it.username == null })

        policy.update(IceConfigs.withTurn(policy.allowedEndpoints(), turn.uri))
        val all = IceConfigs.build(policy, turn, relayOnly = false)
        assertEquals(4, all.servers.size)
        assertEquals("turns:relay.example.org:5349", all.servers.last().urls.single())

        val relay = IceConfigs.build(policy, turn, relayOnly = true)
        assertTrue(relay.relayOnly)
        assertEquals(listOf("turns:relay.example.org:5349"), relay.servers.map { it.urls.single() })
        assertFalse(relay.toString().contains("secret") || turn.toString().contains("secret"))
    }

    @Test
    fun plainTurnNeverReachesWebRtcEvenIfStoredAndAuthorised() {
        val uri = requireNotNull(TurnUri.parse("turn:relay.example.org"))
        val policy = EgressPolicy(setOf(EgressEndpoint("relay.example.org", 3478, EgressPurpose.Turn)))
        val config = IceConfigs.build(policy, TurnServer(uri, "user", "secret"), relayOnly = true)
        assertTrue(config.servers.isEmpty())
    }

    @Test
    fun replacingTheTurnServerKeepsEveryOtherPurpose() {
        val broker = EgressEndpoint("broker.example.org", 8883, EgressPurpose.Broker)
        val old = EgressEndpoint("old.example.org", 3478, EgressPurpose.Turn)
        val replaced = IceConfigs.withTurn(setOf(broker, old) + IceDefaults.stun, TurnUri.parse("turn:new.example.org"))
        val expected = setOf(broker, EgressEndpoint("new.example.org", 3478, EgressPurpose.Turn)) + IceDefaults.stun
        assertEquals(expected, replaced)
        assertEquals(setOf(broker), IceConfigs.withTurn(setOf(broker, old), null))
    }
}
