package app.syncchat.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers

/**
 * Local database. Lives only on this phone (app-private storage, excluded from backups).
 * Protocol secrets in `kv` are additionally sealed with the Android Keystore (see SignalStore).
 */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "sync.db", null, 1) {

    companion object {
        @Volatile private var inst: Db? = null
        fun get(ctx: Context): Db = inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
    }

    /** Bumped on every write so UI flows re-query. */
    val changes = MutableStateFlow(0L)
    private fun bump() { changes.value = changes.value + 1 }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v BLOB NOT NULL)")
        db.execSQL("CREATE TABLE kyber_used (k TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE seen (id TEXT PRIMARY KEY, ts INTEGER NOT NULL)")
        db.execSQL(
            """CREATE TABLE contacts (
                uid TEXT PRIMARY KEY, email TEXT NOT NULL, name TEXT NOT NULL,
                verified INTEGER NOT NULL DEFAULT 0, id_changed INTEGER NOT NULL DEFAULT 0,
                timer INTEGER NOT NULL DEFAULT 0, last_ts INTEGER NOT NULL DEFAULT 0,
                last_text TEXT NOT NULL DEFAULT '', unread INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL(
            """CREATE TABLE messages (
                id TEXT PRIMARY KEY, peer TEXT NOT NULL, out INTEGER NOT NULL, text TEXT NOT NULL,
                ts INTEGER NOT NULL, status INTEGER NOT NULL, file_path TEXT, file_name TEXT, mime TEXT,
                size INTEGER NOT NULL DEFAULT 0, expire_sec INTEGER NOT NULL DEFAULT 0, expire_at INTEGER)"""
        )
        db.execSQL("CREATE INDEX msg_peer ON messages(peer, ts)")
        db.execSQL("CREATE INDEX msg_exp ON messages(expire_at)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    // ---------- raw key/value (protocol state) ----------

    fun kvGet(k: String): ByteArray? =
        readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getBlob(0) else null }

    fun kvPut(k: String, v: ByteArray) {
        writableDatabase.insertWithOnConflict("kv", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun kvDelete(k: String) { writableDatabase.delete("kv", "k=?", arrayOf(k)) }
    fun kvDeletePrefix(prefix: String) { writableDatabase.delete("kv", "k LIKE ?", arrayOf("$prefix%")) }
    fun kvKeys(prefix: String): List<String> =
        readableDatabase.rawQuery("SELECT k FROM kv WHERE k LIKE ?", arrayOf("$prefix%")).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    /** Returns false if this (kyber, signed prekey, base key) triple was used before: a replayed handshake. */
    fun markKyberUsed(tag: String): Boolean =
        writableDatabase.insertWithOnConflict("kyber_used", null, ContentValues().apply { put("k", tag) }, SQLiteDatabase.CONFLICT_IGNORE) != -1L

    fun wasSeen(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM seen WHERE id=?", arrayOf(id)).use { it.moveToFirst() }

    fun markSeen(id: String) {
        writableDatabase.insertWithOnConflict("seen", null, ContentValues().apply { put("id", id); put("ts", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_IGNORE)
        // Server message ids are random; forget ones older than 30 days.
        writableDatabase.delete("seen", "ts < ?", arrayOf((System.currentTimeMillis() - 30L * 86_400_000).toString()))
    }

    // ---------- contacts ----------

    private fun Cursor.contact() = Contact(
        uid = getString(0), email = getString(1), name = getString(2), verified = getInt(3) == 1,
        idChanged = getInt(4) == 1, timerSec = getInt(5), lastTs = getLong(6), lastText = getString(7), unread = getInt(8),
    )

    private val contactCols = "uid, email, name, verified, id_changed, timer, last_ts, last_text, unread"

    fun contact(uid: String): Contact? =
        readableDatabase.rawQuery("SELECT $contactCols FROM contacts WHERE uid=?", arrayOf(uid)).use { if (it.moveToFirst()) it.contact() else null }

    fun contacts(): List<Contact> =
        readableDatabase.rawQuery("SELECT $contactCols FROM contacts ORDER BY last_ts DESC", null).use { c ->
            buildList { while (c.moveToNext()) add(c.contact()) }
        }

    fun contactsFlow(): Flow<List<Contact>> = changes.map { contacts() }.flowOn(Dispatchers.IO)
    fun contactFlow(uid: String): Flow<Contact?> = changes.map { contact(uid) }.flowOn(Dispatchers.IO)

    fun upsertContact(uid: String, email: String, name: String) {
        val cv = ContentValues().apply { put("email", email); put("name", name) }
        if (writableDatabase.update("contacts", cv, "uid=?", arrayOf(uid)) == 0) {
            cv.put("uid", uid); cv.put("last_ts", System.currentTimeMillis())
            writableDatabase.insert("contacts", null, cv)
        }
        bump()
    }

    fun updateContact(uid: String, block: ContentValues.() -> Unit) {
        writableDatabase.update("contacts", ContentValues().apply(block), "uid=?", arrayOf(uid))
        bump()
    }

    fun deleteContact(uid: String) {
        writableDatabase.delete("contacts", "uid=?", arrayOf(uid))
        writableDatabase.delete("messages", "peer=?", arrayOf(uid))
        bump()
    }

    fun markRead(uid: String) {
        val st = writableDatabase.compileStatement("UPDATE contacts SET unread=0 WHERE uid=? AND unread>0")
        st.bindString(1, uid)
        if (st.executeUpdateDelete() > 0) bump()
    }

    // ---------- messages ----------

    private val msgCols = "id, peer, out, text, ts, status, file_path, file_name, mime, size, expire_sec, expire_at"

    private fun Cursor.message() = Message(
        id = getString(0), peer = getString(1), out = getInt(2) == 1, text = getString(3), ts = getLong(4), status = getInt(5),
        filePath = getString(6), fileName = getString(7), mime = getString(8), size = getLong(9), expireSec = getInt(10),
        expireAt = if (isNull(11)) null else getLong(11),
    )

    fun messages(peer: String): List<Message> =
        readableDatabase.rawQuery("SELECT $msgCols FROM messages WHERE peer=? ORDER BY ts, rowid", arrayOf(peer)).use { c ->
            buildList { while (c.moveToNext()) add(c.message()) }
        }

    fun messagesFlow(peer: String): Flow<List<Message>> = changes.map { messages(peer) }.flowOn(Dispatchers.IO)

    fun message(id: String): Message? =
        readableDatabase.rawQuery("SELECT $msgCols FROM messages WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.message() else null }

    fun insertMessage(m: Message, preview: String, incoming: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("messages", null, ContentValues().apply {
                put("id", m.id); put("peer", m.peer); put("out", if (m.out) 1 else 0); put("text", m.text)
                put("ts", m.ts); put("status", m.status); put("file_path", m.filePath); put("file_name", m.fileName)
                put("mime", m.mime); put("size", m.size); put("expire_sec", m.expireSec)
                if (m.expireAt != null) put("expire_at", m.expireAt) else putNull("expire_at")
            }, SQLiteDatabase.CONFLICT_IGNORE)
            // Disappearing messages don't leave their text behind in the chat list.
            val shown = if (m.expireSec > 0 && m.status != Status.SYSTEM) "Disappearing message" else preview
            db.execSQL(
                "UPDATE contacts SET last_ts=?, last_text=?, unread=unread+? WHERE uid=?",
                arrayOf<Any>(System.currentTimeMillis(), shown, if (incoming) 1 else 0, m.peer),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        bump()
    }

    fun setStatus(id: String, status: Int) {
        writableDatabase.update("messages", ContentValues().apply { put("status", status) }, "id=?", arrayOf(id))
        bump()
    }

    /** Starts the countdown on disappearing messages the user has now seen. */
    fun startTimers(peer: String, now: Long) {
        val st = writableDatabase.compileStatement(
            "UPDATE messages SET expire_at = ? + expire_sec * 1000 WHERE peer=? AND expire_sec > 0 AND expire_at IS NULL"
        )
        st.bindLong(1, now); st.bindString(2, peer)
        if (st.executeUpdateDelete() > 0) bump()
    }

    /** Deletes expired messages and returns their attachment paths so the caller can delete the files. */
    fun deleteExpired(now: Long): List<String> {
        val files = readableDatabase.rawQuery(
            "SELECT file_path FROM messages WHERE expire_at IS NOT NULL AND expire_at <= ? AND file_path IS NOT NULL",
            arrayOf(now.toString()),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        val n = writableDatabase.delete("messages", "expire_at IS NOT NULL AND expire_at <= ?", arrayOf(now.toString()))
        if (n > 0) bump()
        return files
    }

    fun nextExpiry(): Long? =
        readableDatabase.rawQuery("SELECT MIN(expire_at) FROM messages WHERE expire_at IS NOT NULL", null)
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    fun deleteMessage(id: String) {
        writableDatabase.delete("messages", "id=?", arrayOf(id))
        bump()
    }

    fun wipe() {
        val db = writableDatabase
        listOf("kv", "kyber_used", "seen", "contacts", "messages").forEach { db.delete(it, null, null) }
        bump()
    }
}
