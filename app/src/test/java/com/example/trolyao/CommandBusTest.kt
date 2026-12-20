package com.example.trolyao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandBusTest {

    private val secret = "Jarvis-K20-FPT-2026-ngocminh-tiendat"

    private fun buildSigned(cmd: String, args: String, ts: Long, nonce: String): Map<String, String> {
        val sig = CommandBus.hmacSha256Hex("$cmd|$args|$ts|$nonce", secret)
        return mapOf(
            "cmd" to cmd,
            "args" to args,
            "ts" to ts.toString(),
            "nonce" to nonce,
            "sig" to sig,
        )
    }

    @Test
    fun topicDerivation_isDeterministic() {
        val topic = CommandBus.fcmTopicForSecret(secret)
        assertTrue(topic.startsWith("jarvis_cmd_"))
        assertEquals(27, topic.length)
        assertEquals(topic, CommandBus.fcmTopicForSecret(secret))
    }

    @Test
    fun validSignedCommand_passesAndDeduplicatesNonce() {
        val now = 1_800_000_000L
        val payload = buildSigned("blackout", "{}", now - 5, "nonce-abc-123")
        val parsed = CommandBus.verifySignedCommand(payload, secret, nowSec = now, dedupNonce = true)
        assertNotNull(parsed)
        assertEquals("blackout", parsed?.cmd)

        val duplicate = CommandBus.verifySignedCommand(payload, secret, nowSec = now, dedupNonce = true)
        assertNull(duplicate)
    }

    @Test
    fun tamperedOrExpiredCommand_isRejected() {
        val now = 1_800_000_000L
        val tampered = buildSigned("blackout", "{}", now, "nonce-tamper").toMutableMap()
        tampered["cmd"] = "mute_10m"
        assertNull(CommandBus.verifySignedCommand(tampered, secret, nowSec = now, dedupNonce = false))

        val expired = buildSigned("blackout", "{}", now - 200, "nonce-expired")
        assertNull(CommandBus.verifySignedCommand(expired, secret, nowSec = now, dedupNonce = false))
    }
}
