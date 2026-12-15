package app.syncchat.crypto

import app.syncchat.data.Db
import java.util.UUID
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.ReusedBaseKeyException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord

/**
 * Persistent Signal protocol store. Every value is sealed with the Android Keystore before it is
 * written to SQLite, so a copy of the database file alone does not reveal any keys.
 *
 * Key layout in `kv`: local:identity, local:regid, pk:<id>, spk:<id>, kpk:<id>, sess:<uid>.<dev>, id:<uid>
 */
class SignalStore(private val db: Db) : SignalProtocolStore {

    private fun put(k: String, v: ByteArray) = db.kvPut(k, KeystoreBox.seal(v))
    private fun get(k: String): ByteArray? = db.kvGet(k)?.let { KeystoreBox.open(it) }

    // ---------- local identity ----------

    fun hasIdentity(): Boolean = db.kvGet("local:identity") != null

    fun initIdentity(pair: IdentityKeyPair, registrationId: Int) {
        put("local:identity", pair.serialize())
        put("local:regid", registrationId.toString().toByteArray())
    }

    override fun getIdentityKeyPair(): IdentityKeyPair =
        IdentityKeyPair(get("local:identity") ?: error("No local identity"))

    override fun getLocalRegistrationId(): Int =
        String(get("local:regid") ?: error("No registration id")).toInt()

    // ---------- remote identities (trust on first use) ----------

    override fun saveIdentity(address: SignalProtocolAddress, identityKey: IdentityKey): IdentityKeyStore.IdentityChange {
        val k = "id:${address.name}"
        val existing = get(k)?.let { IdentityKey(it) }
        if (existing == identityKey) return IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        put(k, identityKey.serialize())
        if (existing == null) return IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        // Key changed: the contact reinstalled or moved phones, or someone is in the middle.
        // Drop the verified mark and show a "safety number changed" banner in the chat.
        db.updateContact(address.name) { put("verified", 0); put("id_changed", 1) }
        return IdentityKeyStore.IdentityChange.REPLACED_EXISTING
    }

    /**
     * Like Signal, a changed key is accepted and surfaced in the UI rather than silently blocking
     * delivery; the user can compare safety numbers and re-verify.
     */
    override fun isTrustedIdentity(address: SignalProtocolAddress, identityKey: IdentityKey, direction: IdentityKeyStore.Direction): Boolean = true

    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? = get("id:${address.name}")?.let { IdentityKey(it) }

    fun forgetIdentity(uid: String) = db.kvDelete("id:$uid")

    // ---------- one-time prekeys ----------

    override fun loadPreKey(preKeyId: Int): PreKeyRecord =
        get("pk:$preKeyId")?.let { PreKeyRecord(it) } ?: throw InvalidKeyIdException("No prekey $preKeyId")

    override fun storePreKey(preKeyId: Int, record: PreKeyRecord) = put("pk:$preKeyId", record.serialize())
    override fun containsPreKey(preKeyId: Int): Boolean = db.kvGet("pk:$preKeyId") != null
    override fun removePreKey(preKeyId: Int) = db.kvDelete("pk:$preKeyId")

    // ---------- signed prekeys ----------

    override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord =
        get("spk:$signedPreKeyId")?.let { SignedPreKeyRecord(it) } ?: throw InvalidKeyIdException("No signed prekey $signedPreKeyId")

    override fun loadSignedPreKeys(): List<SignedPreKeyRecord> =
        db.kvKeys("spk:").mapNotNull { k -> get(k)?.let { SignedPreKeyRecord(it) } }

    override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) = put("spk:$signedPreKeyId", record.serialize())
    override fun containsSignedPreKey(signedPreKeyId: Int): Boolean = db.kvGet("spk:$signedPreKeyId") != null
    override fun removeSignedPreKey(signedPreKeyId: Int) = db.kvDelete("spk:$signedPreKeyId")

    // ---------- Kyber (post-quantum) prekeys; we publish a last-resort key ----------

    override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord =
        get("kpk:$kyberPreKeyId")?.let { KyberPreKeyRecord(it) } ?: throw InvalidKeyIdException("No kyber prekey $kyberPreKeyId")

    override fun loadKyberPreKeys(): List<KyberPreKeyRecord> =
        db.kvKeys("kpk:").mapNotNull { k -> get(k)?.let { KyberPreKeyRecord(it) } }

    override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) = put("kpk:$kyberPreKeyId", record.serialize())
    override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean = db.kvGet("kpk:$kyberPreKeyId") != null

    override fun markKyberPreKeyUsed(kyberPreKeyId: Int, signedPreKeyId: Int, baseKey: ECPublicKey) {
        // Last-resort keys are reused across sessions; refuse a handshake whose base key we've seen.
        val tag = "$kyberPreKeyId:$signedPreKeyId:" + android.util.Base64.encodeToString(baseKey.serialize(), android.util.Base64.NO_WRAP)
        if (!db.markKyberUsed(tag)) throw ReusedBaseKeyException()
    }

    // ---------- sessions ----------

    private fun sk(a: SignalProtocolAddress) = "sess:${a.name}.${a.deviceId}"

    override fun loadSession(address: SignalProtocolAddress): SessionRecord? = get(sk(address))?.let { SessionRecord(it) }

    override fun loadExistingSessions(addresses: List<SignalProtocolAddress>): List<SessionRecord> =
        addresses.map { a -> loadSession(a) ?: throw NoSessionException(a, "no session for $a") }

    override fun getSubDeviceSessions(name: String): List<Int> =
        db.kvKeys("sess:$name.").mapNotNull { it.substringAfterLast('.').toIntOrNull() }.filter { it != 1 }

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) = put(sk(address), record.serialize())
    override fun containsSession(address: SignalProtocolAddress): Boolean = db.kvGet(sk(address)) != null
    override fun deleteSession(address: SignalProtocolAddress) = db.kvDelete(sk(address))
    override fun deleteAllSessions(name: String) = db.kvDeletePrefix("sess:$name.")
    fun deleteAllLocalSessions() = db.kvDeletePrefix("sess:")

    // ---------- sender keys (group chats; unused in v0.1) ----------

    private val senderKeys = HashMap<String, ByteArray>()

    override fun storeSenderKey(sender: SignalProtocolAddress, distributionId: UUID, record: SenderKeyRecord) {
        senderKeys["$sender/$distributionId"] = record.serialize()
    }

    override fun loadSenderKey(sender: SignalProtocolAddress, distributionId: UUID): SenderKeyRecord? =
        senderKeys["$sender/$distributionId"]?.let { SenderKeyRecord(it) }
}
