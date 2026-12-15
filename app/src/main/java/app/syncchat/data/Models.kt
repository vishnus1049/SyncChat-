package app.syncchat.data

import org.json.JSONObject

val EMAIL_RE = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")

data class Contact(
    val uid: String,
    val email: String,
    val name: String,
    val verified: Boolean,
    /** The contact's identity key changed since we last saw it (new phone or reinstall). */
    val idChanged: Boolean,
    /** Disappearing-message timer for this chat, in seconds; 0 = off. */
    val timerSec: Int,
    val lastTs: Long,
    val lastText: String,
    val unread: Int,
)

object Status {
    const val SENDING = 0
    const val SENT = 1
    const val FAILED = 2
    const val RECEIVED = 3
    const val UNDECRYPTABLE = 4
    const val SYSTEM = 5
}

data class Message(
    val id: String,
    val peer: String,
    val out: Boolean,
    val text: String,
    val ts: Long,
    val status: Int,
    val filePath: String?,
    val fileName: String?,
    val mime: String?,
    val size: Long,
    val expireSec: Int,
    /** When the message is deleted locally; null until the countdown starts (on first view). */
    val expireAt: Long?,
) {
    val isImage get() = mime?.startsWith("image/") == true
}

/** Encrypted attachment pointer carried inside a Signal message. */
data class FileRef(
    val blobId: String,
    val chunks: Int,
    val key: String,     // base64 AES-256 key
    val sha256: String,  // base64 digest of the ciphertext
    val name: String,
    val mime: String,
    val size: Long,
)

/**
 * The plaintext that goes inside a Signal message. Everything here is end-to-end encrypted;
 * the server only sees sender uid, recipient uid, timestamp and ciphertext size.
 */
data class Payload(
    val id: String,
    val kind: String,          // "text" | "file" | "timer"
    val ts: Long,
    val text: String = "",
    val expireSec: Int = 0,
    val file: FileRef? = null,
) {
    fun toJson(): String = JSONObject().apply {
        put("v", 1)
        put("id", id); put("k", kind); put("ts", ts); put("t", text); put("e", expireSec)
        file?.let {
            put("f", JSONObject().apply {
                put("b", it.blobId); put("n", it.chunks); put("k", it.key); put("h", it.sha256)
                put("name", it.name); put("mime", it.mime); put("size", it.size)
            })
        }
    }.toString()

    companion object {
        fun fromJson(s: String): Payload {
            val o = JSONObject(s)
            val f = o.optJSONObject("f")?.let {
                FileRef(
                    it.getString("b"), it.getInt("n"), it.getString("k"), it.getString("h"),
                    it.optString("name", "file"), it.optString("mime", "application/octet-stream"), it.optLong("size"),
                )
            }
            return Payload(o.getString("id"), o.getString("k"), o.getLong("ts"), o.optString("t"), o.optInt("e"), f)
        }
    }
}

val TIMER_OPTIONS = listOf(0, 30, 5 * 60, 60 * 60, 24 * 60 * 60, 7 * 24 * 60 * 60)

fun timerLabel(sec: Int): String = when {
    sec <= 0 -> "Off"
    sec < 60 -> "${sec}s"
    sec < 3600 -> "${sec / 60} min"
    sec < 86400 -> "${sec / 3600} h"
    sec < 7 * 86400 -> "${sec / 86400} day"
    else -> "${sec / (7 * 86400)} week"
}

/** Pads plaintext to a multiple of 160 bytes so ciphertext length leaks less (Signal does the same). */
object Padding {
    private const val BLOCK = 160
    fun pad(b: ByteArray): ByteArray {
        val len = ((b.size + 1 + BLOCK - 1) / BLOCK) * BLOCK
        val out = ByteArray(len)
        System.arraycopy(b, 0, out, 0, b.size)
        out[b.size] = 0x80.toByte()
        return out
    }

    fun unpad(b: ByteArray): ByteArray {
        var i = b.size - 1
        while (i >= 0 && b[i] == 0.toByte()) i--
        require(i >= 0 && b[i] == 0x80.toByte()) { "bad padding" }
        return b.copyOf(i)
    }
}
