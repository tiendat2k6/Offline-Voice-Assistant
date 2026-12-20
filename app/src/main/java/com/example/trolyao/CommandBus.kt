package com.example.trolyao

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class RemoteCommand(
    val cmd: String,
    val args: JSONObject,
    val ts: Long,
    val nonce: String,
)

object CommandBus {
    private const val TAG = "JARVIS_FCM"
    private const val MAX_AGE_SEC = 120L
    private const val MAX_FUTURE_SKEW_SEC = 60L
    private const val MAX_NONCE_CACHE = 64

    private val seenNonces = ArrayDeque<String>()
    private val nonceLock = Any()

    @Volatile
    private var subscribedTopic: String? = null

    fun fcmTopicForSecret(secret: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "jarvis_cmd_${hex.substring(0, 16)}"
    }

    fun hmacSha256Hex(payload: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val bytes = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun verifySignedCommand(
        data: Map<String, String>,
        secret: String,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        dedupNonce: Boolean = true,
    ): RemoteCommand? {
        if (secret.isBlank()) return null
        val cmd = data["cmd"]?.trim().orEmpty()
        if (cmd.isEmpty()) return null

        val argsStr = data["args"]?.trim().takeUnless { it.isNullOrEmpty() } ?: "{}"
        val tsStr = data["ts"]?.trim().orEmpty()
        val nonce = data["nonce"]?.trim().orEmpty()
        val sig = data["sig"]?.trim()?.lowercase().orEmpty()
        if (tsStr.isEmpty() || nonce.isEmpty() || sig.isEmpty()) return null

        val ts = tsStr.toLongOrNull() ?: return null
        if (nowSec - ts > MAX_AGE_SEC || ts - nowSec > MAX_FUTURE_SKEW_SEC) {
            return null
        }

        val canonical = "$cmd|$argsStr|$tsStr|$nonce"
        val expected = hmacSha256Hex(canonical, secret)
        if (!MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                sig.toByteArray(Charsets.UTF_8),
            )
        ) {
            return null
        }

        if (dedupNonce && !markNonceIfNew(nonce)) {
            return null
        }

        val argsJson = try {
            JSONObject(argsStr)
        } catch (_: Exception) {
            JSONObject()
        }
        return RemoteCommand(cmd = cmd, args = argsJson, ts = ts, nonce = nonce)
    }

    fun markNonceIfNew(nonce: String): Boolean {
        if (nonce.isBlank()) return true
        synchronized(nonceLock) {
            if (seenNonces.contains(nonce)) return false
            seenNonces.addLast(nonce)
            while (seenNonces.size > MAX_NONCE_CACHE) {
                seenNonces.removeFirst()
            }
            return true
        }
    }

    fun ensureSubscribed(context: Context, secret: String = BuildConfig.AUTH_TOKEN) {
        if (secret.isBlank()) return
        val topic = fcmTopicForSecret(secret)
        if (subscribedTopic == topic) return
        try {
            FirebaseMessaging.getInstance().subscribeToTopic(topic)
                .addOnSuccessListener {
                    subscribedTopic = topic
                    Log.i(TAG, "Subscribed to FCM topic: $topic")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed to subscribe FCM topic $topic: ${e.message}")
                }
        } catch (e: Exception) {
            Log.w(TAG, "FCM init unavailable on ${context.packageName}: ${e.message}")
        }
    }
}
