package app.syncchat.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import app.syncchat.crypto.Keys
import app.syncchat.crypto.SignalStore
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage

/**
 * Sends and receives end-to-end encrypted messages.
 *
 * Server layout (Firestore), all bodies are Signal ciphertext:
 *   inbox/{recipientUid}/messages/{id}  { from, type, body, ts }   deleted by the recipient after decrypting
 *   blobs/{blobId_n}                    { from, to, data }         encrypted attachment chunks, deleted after download
 */
class Messenger private constructor(private val ctx: Context) {

    companion object {
        @Volatile private var inst: Messenger? = null
        fun get(ctx: Context): Messenger = inst ?: synchronized(this) { inst ?: Messenger(ctx.applicationContext).also { inst = it } }

        const val MAX_FILE = 15L * 1024 * 1024
        private const val CHUNK = 700 * 1024
    }

    val db = Db.get(ctx)
    val store = SignalStore(db)
    val keys = Keys(ctx, store)
    private val fs = FirebaseFirestore.getInstance()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** All protocol state changes go through this lock (ratchets must advance one message at a time). */
    private val lock = Mutex()
    val errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private val me: String get() = FirebaseAuth.getInstance().currentUser?.uid ?: error("Not signed in")
    private val myAddress get() = SignalProtocolAddress(me, Keys.DEVICE_ID)
    private fun addr(uid: String) = SignalProtocolAddress(uid, Keys.DEVICE_ID)

    private val attDir get() = File(ctx.filesDir, "att").apply { mkdirs() }

    // ======================= contacts =======================

    /** Looks up a user by exact email. Returns their uid, or null if no verified account uses it. */
    suspend fun addContact(email: String): String? = withContext(Dispatchers.IO) {
        val dir = fs.collection("directory").document(Keys.emailHash(email)).get(Source.SERVER).await()
        val uid = dir.getString("uid") ?: return@withContext null
        if (uid == me) throw IllegalArgumentException("That's your own email")
        val p = keys.profile(uid)
        db.upsertContact(uid, p.getString("email") ?: email.lowercase(), p.getString("name") ?: email.substringBefore('@'))
        uid
    }

    private suspend fun ensureContact(uid: String) {
        if (db.contact(uid) != null) return
        val p = runCatching { keys.profile(uid) }.getOrNull()
        db.upsertContact(uid, p?.getString("email") ?: "", p?.getString("name") ?: "Unknown")
    }

    fun safetyNumber(peer: String): String? {
        val remote = store.getIdentity(addr(peer)) ?: return null
        return Keys.safetyNumber(me, store.getIdentityKeyPair().publicKey, peer, remote)
    }

    fun setVerified(peer: String, verified: Boolean) =
        db.updateContact(peer) { put("verified", if (verified) 1 else 0); put("id_changed", 0) }

    // ======================= sending =======================

    fun sendText(peer: String, text: String) {
        val c = db.contact(peer) ?: return
        val now = System.currentTimeMillis()
        val p = Payload(UUID.randomUUID().toString(), "text", now, text = text, expireSec = c.timerSec)
        db.insertMessage(
            Message(p.id, peer, true, text, now, Status.SENDING, null, null, null, 0, c.timerSec, expiry(now, c.timerSec)),
            preview = text, incoming = false,
        )
        scope.launch { deliver(peer, p) }
    }

    fun setTimer(peer: String, sec: Int) {
        val now = System.currentTimeMillis()
        db.updateContact(peer) { put("timer", sec) }
        val p = Payload(UUID.randomUUID().toString(), "timer", now, expireSec = sec)
        val text = if (sec == 0) "You turned off disappearing messages" else "You set disappearing messages to ${timerLabel(sec)}"
        db.insertMessage(Message(p.id, peer, true, text, now, Status.SYSTEM, null, null, null, 0, 0, null), text, false)
        scope.launch { runCatching { encryptAndPost(peer, p) }.onFailure { errors.tryEmit("Couldn't update timer: ${it.message}") } }
    }

    fun sendFile(peer: String, uri: Uri) {
        scope.launch {
            val c = db.contact(peer) ?: return@launch
            val now = System.currentTimeMillis()
            val id = UUID.randomUUID().toString()
            try {
                var (name, mime, bytes) = readUri(uri)
                if (mime.startsWith("image/") && mime != "image/gif" && bytes.size > 1_500_000) {
                    bytes = shrinkImage(bytes); mime = "image/jpeg"; name = name.substringBeforeLast('.') + ".jpg"
                }
                if (bytes.size > MAX_FILE) { errors.tryEmit("Files up to 15 MB only"); return@launch }
                val local = File(attDir, id).apply { writeBytes(bytes) }
                db.insertMessage(
                    Message(id, peer, true, "", now, Status.SENDING, local.path, name, mime, bytes.size.toLong(), c.timerSec, expiry(now, c.timerSec)),
                    preview = if (mime.startsWith("image/")) "📷 Photo" else "📎 $name", incoming = false,
                )
                val ref = uploadEncrypted(peer, bytes, name, mime)
                deliver(peer, Payload(id, "file", now, expireSec = c.timerSec, file = ref))
            } catch (e: Exception) {
                db.setStatus(id, Status.FAILED)
                errors.tryEmit("Couldn't send file: ${e.message}")
            }
        }
    }

    /** Re-sends a failed text message. */
    fun retry(m: Message) {
        if (m.filePath != null) { errors.tryEmit("Send the file again"); return }
        db.setStatus(m.id, Status.SENDING)
        val c = db.contact(m.peer) ?: return
        scope.launch { deliver(m.peer, Payload(m.id, "text", m.ts, text = m.text, expireSec = c.timerSec.coerceAtLeast(m.expireSec))) }
    }

    private suspend fun deliver(peer: String, p: Payload) {
        try {
            encryptAndPost(peer, p)
            db.setStatus(p.id, Status.SENT)
        } catch (e: Exception) {
            db.setStatus(p.id, Status.FAILED)
            errors.tryEmit("Not sent: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun encryptAndPost(peer: String, p: Payload) {
        val profile = keys.profile(peer)
        if (!profile.exists() || profile.getBlob("identity") == null) error("This person deleted their account")
        val msg = lock.withLock {
            ensureSession(peer, profile)
            SessionCipher(store, myAddress, addr(peer)).encrypt(Padding.pad(p.toJson().toByteArray()))
        }
        fs.collection("inbox").document(peer).collection("messages").add(
            mapOf("from" to me, "type" to msg.type, "body" to Blob.fromBytes(msg.serialize()), "ts" to FieldValue.serverTimestamp())
        ).await()
    }

    /** Starts a new session if there is none, or if the contact's keys on the server changed (new phone). */
    private suspend fun ensureSession(peer: String, profile: DocumentSnapshot) {
        val serverIdentity = IdentityKey(profile.getBlob("identity")!!.toBytes())
        val regId = profile.getLong("regId")!!.toInt()
        val a = addr(peer)
        store.loadSession(a)?.let { s ->
            val stale = runCatching { s.remoteIdentityKey != serverIdentity || s.remoteRegistrationId != regId }.getOrDefault(true)
            if (!stale && s.hasSenderChain()) return
            store.deleteSession(a)
        }
        SessionBuilder(store, a, myAddress).process(keys.bundle(peer, profile))
    }

    // ======================= receiving =======================

    private var listener: ListenerRegistration? = null

    /** Live delivery while the app is open. */
    fun startListening() {
        if (listener != null) return
        listener = fs.collection("inbox").document(me).collection("messages")
            .orderBy("ts", Query.Direction.ASCENDING)
            .addSnapshotListener { snap, err ->
                if (err != null) { errors.tryEmit("Sync error: ${err.message}"); return@addSnapshotListener }
                val docs = snap?.documents?.filter { !it.metadata.hasPendingWrites() } ?: return@addSnapshotListener
                if (docs.isNotEmpty()) scope.launch { processAll(docs) }
            }
        scope.launch { retryPendingFiles() }
    }

    fun stopListening() { listener?.remove(); listener = null }

    /** One-shot fetch for the background worker. Returns uids that sent new messages. */
    suspend fun fetchOnce(): List<String> {
        val docs = fs.collection("inbox").document(me).collection("messages")
            .orderBy("ts", Query.Direction.ASCENDING).get(Source.SERVER).await().documents
        val from = processAll(docs)
        retryPendingFiles()
        return from
    }

    private suspend fun processAll(docs: List<DocumentSnapshot>): List<String> {
        val senders = mutableListOf<String>()
        for (d in docs) {
            runCatching { process(d) }.onSuccess { it?.let(senders::add) }
        }
        return senders
    }

    /** Decrypts one inbox entry, stores it locally and deletes it from the server. */
    private suspend fun process(d: DocumentSnapshot): String? {
        val from = d.getString("from") ?: return null.also { d.reference.delete() }
        val payload: Payload? = lock.withLock {
            if (db.wasSeen(d.id)) { d.reference.delete(); return null }
            val body = d.getBlob("body")?.toBytes() ?: ByteArray(0)
            val type = d.getLong("type")?.toInt()
            val result = runCatching {
                val cipher = SessionCipher(store, myAddress, addr(from))
                val plain = when (type) {
                    CiphertextMessage.PREKEY_TYPE -> cipher.decrypt(PreKeySignalMessage(body))
                    CiphertextMessage.WHISPER_TYPE -> cipher.decrypt(SignalMessage(body))
                    else -> error("unknown type $type")
                }
                Payload.fromJson(String(Padding.unpad(plain)))
            }
            db.markSeen(d.id)
            result.getOrNull()
        }
        ensureContact(from)
        if (payload == null) {
            val now = System.currentTimeMillis()
            db.insertMessage(
                Message(d.id, from, false, "A message couldn't be decrypted. Ask them to send it again.", now,
                    Status.UNDECRYPTABLE, null, null, null, 0, 0, null),
                preview = "⚠ Message couldn't be decrypted", incoming = true,
            )
        } else {
            handle(from, payload)
        }
        runCatching { d.reference.delete().await() }
        return from
    }

    private suspend fun handle(from: String, p: Payload) {
        val name = db.contact(from)?.name ?: "They"
        when (p.kind) {
            "timer" -> {
                db.updateContact(from) { put("timer", p.expireSec) }
                val t = if (p.expireSec == 0) "$name turned off disappearing messages" else "$name set disappearing messages to ${timerLabel(p.expireSec)}"
                db.insertMessage(Message(p.id, from, false, t, p.ts, Status.SYSTEM, null, null, null, 0, 0, null), t, false)
            }
            "file" -> {
                val f = p.file ?: return
                db.insertMessage(
                    Message(p.id, from, false, "", p.ts, Status.RECEIVED, null, f.name, f.mime, f.size, p.expireSec, null),
                    preview = if (f.mime.startsWith("image/")) "📷 Photo" else "📎 ${f.name}", incoming = true,
                )
                // Remember the pointer (sealed) so a failed download can be retried later.
                db.kvPut("pendingfile:${p.id}", app.syncchat.crypto.KeystoreBox.seal("$from\n${p.toJson()}".toByteArray()))
                runCatching { download(p.id, f) }
            }
            else -> db.insertMessage(
                Message(p.id, from, false, p.text, p.ts, Status.RECEIVED, null, null, null, 0, p.expireSec, null),
                preview = p.text, incoming = true,
            )
        }
    }

    // ======================= attachments =======================

    private suspend fun uploadEncrypted(peer: String, bytes: ByteArray, name: String, mime: String): FileRef {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val enc = iv + c.doFinal(bytes)
        val blobId = UUID.randomUUID().toString()
        val chunks = (enc.indices step CHUNK).map { enc.copyOfRange(it, minOf(it + CHUNK, enc.size)) }
        chunks.forEachIndexed { i, part ->
            fs.collection("blobs").document("${blobId}_$i").set(
                mapOf("from" to me, "to" to peer, "data" to Blob.fromBytes(part), "ts" to FieldValue.serverTimestamp())
            ).await()
        }
        return FileRef(blobId, chunks.size, b64(key), b64(sha256(enc)), name, mime, bytes.size.toLong())
    }

    private suspend fun download(msgId: String, f: FileRef) {
        val out = ByteArrayOutputStream()
        for (i in 0 until f.chunks) {
            val d = fs.collection("blobs").document("${f.blobId}_$i").get(Source.SERVER).await()
            out.write(d.getBlob("data")?.toBytes() ?: error("Attachment expired on server"))
        }
        val enc = out.toByteArray()
        require(sha256(enc).contentEquals(unb64(f.sha256))) { "Attachment was tampered with" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(unb64(f.key), "AES"), GCMParameterSpec(128, enc, 0, 12))
        val plain = c.doFinal(enc, 12, enc.size - 12)
        val file = File(attDir, msgId).apply { writeBytes(plain) }
        db.writableDatabase.execSQL("UPDATE messages SET file_path=? WHERE id=?", arrayOf(file.path, msgId))
        db.kvDelete("pendingfile:$msgId")
        db.changes.value = db.changes.value + 1
        for (i in 0 until f.chunks) runCatching { fs.collection("blobs").document("${f.blobId}_$i").delete().await() }
    }

    private suspend fun retryPendingFiles() {
        for (k in db.kvKeys("pendingfile:")) {
            val id = k.removePrefix("pendingfile:")
            if (db.message(id) == null) { db.kvDelete(k); continue }  // expired or deleted meanwhile
            val raw = db.kvGet(k)?.let { String(app.syncchat.crypto.KeystoreBox.open(it)) } ?: continue
            val f = runCatching { Payload.fromJson(raw.substringAfter('\n')).file }.getOrNull()
            if (f == null) { db.kvDelete(k); continue }
            runCatching { download(id, f) }
        }
    }

    private fun readUri(uri: Uri): Triple<String, String, ByteArray> {
        val cr = ctx.contentResolver
        var name = "file"
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                name = it.getString(0) ?: name
                if (!it.isNull(1) && it.getLong(1) > MAX_FILE * 3) error("File too large")
            }
        }
        val mime = cr.getType(uri) ?: "application/octet-stream"
        val bytes = cr.openInputStream(uri)?.use { it.readBytes() } ?: error("Can't read file")
        return Triple(name, mime, bytes)
    }

    private fun shrinkImage(bytes: ByteArray): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2048) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return bytes
        val scale = 2048f / maxOf(bmp.width, bmp.height)
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        return ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    // ======================= disappearing messages =======================

    private fun expiry(now: Long, sec: Int): Long? = if (sec > 0) now + sec * 1000L else null

    /** Deletes expired messages and their files. Returns the next time anything expires. */
    fun sweep(): Long? {
        db.deleteExpired(System.currentTimeMillis()).forEach { runCatching { File(it).delete() } }
        return db.nextExpiry()
    }

    fun deleteMessage(m: Message) {
        m.filePath?.let { runCatching { File(it).delete() } }
        db.deleteMessage(m.id)
    }

    fun deleteChat(peer: String) {
        db.messages(peer).forEach { m -> m.filePath?.let { runCatching { File(it).delete() } } }
        db.deleteContact(peer)
    }

    // ======================= account =======================

    /** Erases every local key, session, message and file. */
    fun wipeLocal() {
        stopListening()
        db.wipe()
        attDir.deleteRecursively()
        ctx.getSharedPreferences("keys", Context.MODE_PRIVATE).edit().clear().apply()
        app.syncchat.crypto.KeystoreBox.destroy()
    }

    /** Deletes server-side keys and any undelivered messages addressed to this account. */
    suspend fun deleteServerData(email: String?) {
        val uid = me
        val inbox = fs.collection("inbox").document(uid).collection("messages").get(Source.SERVER).await()
        inbox.documents.chunked(400).forEach { part ->
            val b = fs.batch(); part.forEach { b.delete(it.reference) }; b.commit().await()
        }
        keys.unpublish(uid, email)
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
