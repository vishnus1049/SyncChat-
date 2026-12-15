package app.syncchat.crypto

import android.content.Context
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.tasks.await
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord

/**
 * Publishes this phone's public keys to Firestore and fetches other users' prekey bundles.
 *
 * users/{uid}            name, email, regId, identity, spkId/spk/spkSig, kpkId/kpk/kpkSig (all public)
 * users/{uid}/prekeys/{id}  one-time EC prekeys, each claimed (deleted) by the first sender that uses it
 * directory/{sha256(email)} -> uid, so contacts can be found by exact email without listing users
 */
class Keys(ctx: Context, private val store: SignalStore) {
    private val fs = FirebaseFirestore.getInstance()
    private val prefs = ctx.getSharedPreferences("keys", Context.MODE_PRIVATE)
    private val rnd = SecureRandom()

    companion object {
        const val DEVICE_ID = 1
        private const val PREKEY_BATCH = 100
        private const val PREKEY_MIN = 25
        private const val SPK_MAX_AGE_MS = 30L * 86_400_000

        fun emailHash(email: String): String =
            MessageDigest.getInstance("SHA-256").digest(email.trim().lowercase().toByteArray())
                .joinToString("") { "%02x".format(it) }

        fun safetyNumber(localUid: String, local: IdentityKey, remoteUid: String, remote: IdentityKey): String {
            // Both sides compute the same 60 digits (the library orders the two halves).
            val text = NumericFingerprintGenerator(5200)
                .createFor(2, localUid.toByteArray(), local, remoteUid.toByteArray(), remote)
                .displayableFingerprint.displayText
            return text.chunked(5).joinToString(" ")
        }
    }

    enum class State { READY, REPLACED_ELSEWHERE }

    /**
     * Makes sure this phone has keys and they are the ones on the server. Returns REPLACED_ELSEWHERE
     * if the account was registered on another phone after this one.
     */
    suspend fun ensure(uid: String, email: String, name: String): State {
        val doc = fs.collection("users").document(uid).get(Source.SERVER).await()
        if (!store.hasIdentity()) {
            register(uid, email, name)
            return State.READY
        }
        val serverId = doc.getBlob("identity")?.toBytes()
        if (serverId == null) {
            publishAll(uid, email, name)  // doc was deleted (e.g. account reset); republish ours
            return State.READY
        }
        if (!serverId.contentEquals(store.getIdentityKeyPair().publicKey.serialize())) return State.REPLACED_ELSEWHERE

        // Keep profile fields current, top up prekeys, rotate the signed prekey monthly.
        if (doc.getString("name") != name || doc.getString("email") != email.lowercase()) {
            fs.collection("users").document(uid).update(mapOf("name" to name, "email" to email.lowercase())).await()
        }
        publishDirectory(uid, email)
        if (System.currentTimeMillis() - prefs.getLong("spkTs", 0) > SPK_MAX_AGE_MS) rotateSignedPreKey(uid)
        val count = fs.collection("users").document(uid).collection("prekeys").count().get(AggregateSource.SERVER).await().count
        if (count < PREKEY_MIN) uploadPreKeys(uid)
        return State.READY
    }

    /** Fresh identity for this phone. Anyone chatting with this account will see the safety number change. */
    suspend fun register(uid: String, email: String, name: String) {
        val identity = IdentityKeyPair.generate()
        store.initIdentity(identity, rnd.nextInt(16380) + 1)
        // Sessions were built with the old identity; peers will rebuild theirs when they see the change.
        store.deleteAllLocalSessions()
        prefs.edit().clear().apply()
        publishAll(uid, email, name)
    }

    private suspend fun publishAll(uid: String, email: String, name: String) {
        val identity = store.getIdentityKeyPair()
        val spk = newSignedPreKey(identity)
        val kpk = newKyberPreKey(identity)
        val userRef = fs.collection("users").document(uid)

        // Old one-time prekeys on the server belong to a previous identity: remove them first.
        val old = userRef.collection("prekeys").get(Source.SERVER).await()
        old.documents.chunked(400).forEach { part ->
            val b = fs.batch(); part.forEach { b.delete(it.reference) }; b.commit().await()
        }

        userRef.set(
            mapOf(
                "name" to name,
                "email" to email.lowercase(),
                "regId" to store.getLocalRegistrationId(),
                "identity" to Blob.fromBytes(identity.publicKey.serialize()),
                "spkId" to spk.id,
                "spk" to Blob.fromBytes(spk.keyPair.publicKey.serialize()),
                "spkSig" to Blob.fromBytes(spk.signature),
                "kpkId" to kpk.id,
                "kpk" to Blob.fromBytes(kpk.keyPair.publicKey.serialize()),
                "kpkSig" to Blob.fromBytes(kpk.signature),
                "updatedAt" to FieldValue.serverTimestamp(),
            )
        ).await()
        publishDirectory(uid, email)
        uploadPreKeys(uid)
    }

    /** Lets others find this account by email. Rules only allow it once the email is verified. */
    private suspend fun publishDirectory(uid: String, email: String) {
        runCatching { fs.collection("directory").document(emailHash(email)).set(mapOf("uid" to uid)).await() }
    }

    private fun newSignedPreKey(identity: IdentityKeyPair): SignedPreKeyRecord {
        val id = prefs.getInt("spkId", 0) + 1
        val pair = ECKeyPair.generate()
        val sig = identity.privateKey.calculateSignature(pair.publicKey.serialize())
        val rec = SignedPreKeyRecord(id, System.currentTimeMillis(), pair, sig)
        store.storeSignedPreKey(id, rec)
        prefs.edit().putInt("spkId", id).putLong("spkTs", System.currentTimeMillis()).apply()
        return rec
    }

    private fun newKyberPreKey(identity: IdentityKeyPair): KyberPreKeyRecord {
        val id = prefs.getInt("kpkId", 0) + 1
        val pair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val sig = identity.privateKey.calculateSignature(pair.publicKey.serialize())
        val rec = KyberPreKeyRecord(id, System.currentTimeMillis(), pair, sig)
        store.storeKyberPreKey(id, rec)
        prefs.edit().putInt("kpkId", id).apply()
        return rec
    }

    private suspend fun rotateSignedPreKey(uid: String) {
        val identity = store.getIdentityKeyPair()
        val spk = newSignedPreKey(identity)
        fs.collection("users").document(uid).update(
            mapOf(
                "spkId" to spk.id,
                "spk" to Blob.fromBytes(spk.keyPair.publicKey.serialize()),
                "spkSig" to Blob.fromBytes(spk.signature),
            )
        ).await()
        // Keep the previous few so in-flight handshakes still complete.
        store.loadSignedPreKeys().sortedByDescending { it.id }.drop(3).forEach { store.removeSignedPreKey(it.id) }
    }

    private suspend fun uploadPreKeys(uid: String) {
        val start = prefs.getInt("nextPk", 1)
        val col = fs.collection("users").document(uid).collection("prekeys")
        val batch = fs.batch()
        for (i in 0 until PREKEY_BATCH) {
            val id = (start + i) % 0xFFFFFF
            val rec = PreKeyRecord(id, ECKeyPair.generate())
            store.storePreKey(id, rec)
            batch.set(col.document(id.toString()), mapOf("id" to id, "pub" to Blob.fromBytes(rec.keyPair.publicKey.serialize())))
        }
        batch.commit().await()
        prefs.edit().putInt("nextPk", (start + PREKEY_BATCH) % 0xFFFFFF).apply()
    }

    /** Fetches [uid]'s public profile fresh from the server. */
    suspend fun profile(uid: String): DocumentSnapshot = fs.collection("users").document(uid).get(Source.SERVER).await()

    /** Builds a prekey bundle for [uid], claiming one of their one-time prekeys if any are left. */
    suspend fun bundle(uid: String, doc: DocumentSnapshot): PreKeyBundle {
        var pkId = PreKeyBundle.NULL_PRE_KEY_ID
        var pkPub: ECPublicKey? = null
        val candidates = fs.collection("users").document(uid).collection("prekeys").limit(5).get(Source.SERVER).await()
        for (c in candidates.documents) {
            val claimed = runCatching {
                fs.runTransaction { tx ->
                    val snap = tx.get(c.reference)
                    if (!snap.exists()) return@runTransaction false
                    tx.delete(c.reference)
                    true
                }.await()
            }.getOrDefault(false)
            if (claimed) {
                pkId = (c.getLong("id") ?: c.id.toLong()).toInt()
                pkPub = ECPublicKey(c.getBlob("pub")!!.toBytes())
                break
            }
        }
        return PreKeyBundle(
            (doc.getLong("regId") ?: error("No keys for this user")).toInt(),
            DEVICE_ID,
            pkId,
            pkPub,
            doc.getLong("spkId")!!.toInt(),
            ECPublicKey(doc.getBlob("spk")!!.toBytes()),
            doc.getBlob("spkSig")!!.toBytes(),
            IdentityKey(doc.getBlob("identity")!!.toBytes()),
            doc.getLong("kpkId")!!.toInt(),
            KEMPublicKey(doc.getBlob("kpk")!!.toBytes()),
            doc.getBlob("kpkSig")!!.toBytes(),
        )
    }

    /** Removes this account's keys and directory entry from the server (account deletion). */
    suspend fun unpublish(uid: String, email: String?) {
        val userRef = fs.collection("users").document(uid)
        val pks = userRef.collection("prekeys").get(Source.SERVER).await()
        pks.documents.chunked(400).forEach { part ->
            val b = fs.batch(); part.forEach { b.delete(it.reference) }; b.commit().await()
        }
        userRef.delete().await()
        if (email != null) runCatching { fs.collection("directory").document(emailHash(email)).delete().await() }
    }
}
