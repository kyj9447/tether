package dev.tether.app.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.tether.core.model.TetherJson
import dev.tether.core.model.ThreadEvent
import dev.tether.keys.KeyTable
import dev.tether.ssh.HostKey
import dev.tether.ssh.SshTarget
import dev.tether.core.sync.EventStore
import dev.tether.core.sync.PendingTurn
import dev.tether.core.sync.supersededDeltaType
import dev.tether.core.model.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

data class Profile(
    val id: String, val name: String, val host: String, val port: Int, val user: String, val keyId: String,
    val pin: HostKey?, val setupDone: Boolean, val cloudflare: Boolean = false,
) {
    val target get() = SshTarget(host, port, user, cloudflare)
    val address get() = "$user@$host" + if (cloudflare) " (Cloudflare)" else if (port == 22) "" else ":$port"
}

class AppDb(context: Context, name: String? = "tether.db") : SQLiteOpenHelper(context, name, null, 2) {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(KeyTable.CREATE)
        db.execSQL("""CREATE TABLE profiles(id TEXT PRIMARY KEY, name TEXT NOT NULL, host TEXT NOT NULL, port INTEGER NOT NULL, user TEXT NOT NULL,
            key_id TEXT NOT NULL REFERENCES ssh_keys(id) ON DELETE RESTRICT, pin_type TEXT, pin_key TEXT, pin_fp TEXT, setup_done INTEGER NOT NULL, created_at INTEGER NOT NULL, cloudflare INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE events(profile TEXT NOT NULL, thread TEXT NOT NULL, seq INTEGER NOT NULL, at INTEGER NOT NULL, turn TEXT, type TEXT NOT NULL,
            item TEXT, data TEXT NOT NULL, PRIMARY KEY(profile, thread, seq)) WITHOUT ROWID""")
        db.execSQL("CREATE TABLE cursors(profile TEXT NOT NULL, thread TEXT NOT NULL, last_seq INTEGER NOT NULL, PRIMARY KEY(profile, thread)) WITHOUT ROWID")
        db.execSQL("""CREATE TABLE pending(client_id TEXT PRIMARY KEY, profile TEXT NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)""")
        db.execSQL("CREATE TABLE cache(profile TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, PRIMARY KEY(profile, key)) WITHOUT ROWID")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE profiles ADD COLUMN cloudflare INTEGER NOT NULL DEFAULT 0")
    }

    // ---- 프로필 ----

    fun profiles(): List<Profile> = readableDatabase.rawQuery("SELECT id,name,host,port,user,key_id,pin_type,pin_key,pin_fp,setup_done,cloudflare FROM profiles ORDER BY created_at", null).map {
        Profile(it.getString(0), it.getString(1), it.getString(2), it.getInt(3), it.getString(4), it.getString(5),
            if (it.isNull(7)) null else HostKey(it.getString(6), it.getString(7), it.getString(8)), it.getInt(9) != 0, it.getInt(10) != 0)
    }

    fun saveProfile(p: Profile) {
        val v = ContentValues().apply {
            put("name", p.name); put("host", p.host); put("port", p.port); put("user", p.user); put("key_id", p.keyId)
            put("pin_type", p.pin?.type); put("pin_key", p.pin?.keyBase64); put("pin_fp", p.pin?.fingerprint); put("setup_done", if (p.setupDone) 1 else 0); put("cloudflare", if (p.cloudflare) 1 else 0)
        }
        if (writableDatabase.update("profiles", v, "id=?", arrayOf(p.id)) == 0) {
            v.put("id", p.id); v.put("created_at", System.currentTimeMillis())
            writableDatabase.insertOrThrow("profiles", null, v)
        }
    }

    fun deleteProfile(id: String) = tx { db ->
        for (t in listOf("events", "cursors", "pending", "cache")) db.delete(t, "profile=?", arrayOf(id))
        db.delete("profiles", "id=?", arrayOf(id)); Unit
    }

    fun <T> tx(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try { return block(db).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }

    fun eventStore(profile: String): EventStore = SqlEventStore(this, profile)
}

internal fun <T> Cursor.map(f: (Cursor) -> T): List<T> = use { c -> ArrayList<T>(c.count).also { while (c.moveToNext()) it += f(c) } }

private class SqlEventStore(private val helper: AppDb, private val profile: String) : EventStore {
    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
    private val r get() = helper.readableDatabase

    override suspend fun lastSeq(threadId: String) = io { last(r, threadId) }
    private fun last(db: SQLiteDatabase, t: String) =
        db.rawQuery("SELECT last_seq FROM cursors WHERE profile=? AND thread=?", arrayOf(profile, t)).map { it.getLong(0) }.firstOrNull() ?: 0L

    override suspend fun load(threadId: String): List<ThreadEvent> = io {
        // 큰 대화도 CursorWindow 한계를 넘지 않도록 나눠 읽는다.
        val out = ArrayList<ThreadEvent>()
        var after = 0L
        while (true) {
            val page = r.rawQuery("SELECT seq,at,turn,type,data FROM events WHERE profile=? AND thread=? AND seq>? ORDER BY seq LIMIT 200", arrayOf(profile, threadId, after.toString())).map {
                ThreadEvent(threadId, it.getLong(0), it.getLong(1), it.getString(2), it.getString(3), TetherJson.parseToJsonElement(it.getString(4)) as JsonObject)
            }
            if (page.isEmpty()) break
            out += page
            after = page.last().seq
        }
        out
    }


    override suspend fun append(threadId: String, events: List<ThreadEvent>) = io {
        if (events.isEmpty()) return@io
        helper.tx { db ->
            var expect = last(db, threadId) + 1
            val ins = db.compileStatement("INSERT INTO events(profile,thread,seq,at,turn,type,item,data) VALUES(?,?,?,?,?,?,?,?)")
            for (e in events) {
                check(e.seq == expect++) { "seq 불연속" }
                val item = e.data.str("item_id")
                val old = supersededDeltaType(e.type)
                if (old != null && item != null) db.delete("events", "profile=? AND thread=? AND item=? AND type=?", arrayOf(profile, threadId, item, old))
                ins.clearBindings()
                ins.bindString(1, profile); ins.bindString(2, threadId); ins.bindLong(3, e.seq); ins.bindLong(4, e.at)
                e.turnId?.let { ins.bindString(5, it) }
                ins.bindString(6, e.type); item?.let { ins.bindString(7, it) }; ins.bindString(8, clip(e).toString())
                ins.executeInsert()
            }
            ins.close()
            db.execSQL("INSERT OR REPLACE INTO cursors(profile,thread,last_seq) VALUES(?,?,?)", arrayOf<Any>(profile, threadId, events.last().seq))
        }
    }

    /** SQLite 커서 한 줄은 약 2 MB 가 한계다. 그보다 긴 값은 앞뒤만 보관한다. 전체는 서버에 있다. */
    private fun clip(e: ThreadEvent): JsonObject {
        val s = e.data.toString()
        if (s.length < 400_000) return e.data
        return JsonObject(e.data.mapValues { (_, v) ->
            val p = v as? kotlinx.serialization.json.JsonPrimitive
            if (p != null && p.isString && p.content.length > 100_000)
                kotlinx.serialization.json.JsonPrimitive(p.content.take(60_000) + "\n… (너무 길어 기기에는 일부만 보관합니다) …\n" + p.content.takeLast(30_000))
            else v
        })
    }

    override suspend fun clear(threadId: String) = io {
        helper.tx { db -> for (t in listOf("events", "cursors")) db.delete(t, "profile=? AND thread=?", arrayOf(profile, threadId)) }
    }

    override suspend fun pending(): List<PendingTurn> = io {
        r.rawQuery("SELECT body FROM pending WHERE profile=? ORDER BY created_at", arrayOf(profile)).map { TetherJson.decodeFromString(PendingTurn.serializer(), it.getString(0)) }
    }
    override suspend fun putPending(turn: PendingTurn) = io {
        helper.writableDatabase.execSQL("INSERT OR REPLACE INTO pending(client_id,profile,body,created_at) VALUES(?,?,?,?)",
            arrayOf<Any>(turn.clientId, profile, TetherJson.encodeToString(PendingTurn.serializer(), turn), turn.createdAt))
    }
    override suspend fun removePending(clientId: String) = io { helper.writableDatabase.delete("pending", "client_id=?", arrayOf(clientId)); Unit }

    override suspend fun getCache(key: String) = io { r.rawQuery("SELECT value FROM cache WHERE profile=? AND key=?", arrayOf(profile, key)).map { it.getString(0) }.firstOrNull() }
    override suspend fun putCache(key: String, value: String?) = io {
        if (value == null) { helper.writableDatabase.delete("cache", "profile=? AND key=?", arrayOf(profile, key)); Unit }
        else helper.writableDatabase.execSQL("INSERT OR REPLACE INTO cache(profile,key,value) VALUES(?,?,?)", arrayOf<Any>(profile, key, value))
    }
    override suspend fun clearAll() = io { helper.tx { db -> for (t in listOf("events", "cursors", "pending", "cache")) db.delete(t, "profile=?", arrayOf(profile)) } }
}

