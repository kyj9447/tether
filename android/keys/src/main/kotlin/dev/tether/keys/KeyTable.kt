package dev.tether.keys

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteOpenHelper

/** 암호화한 키를 두는 표. 연결이 쓰는 키를 지우지 못하게 앱의 데이터베이스 안에 있지만, 읽고 쓰는 곳은 여기뿐이다. */
class KeyTable(private val helper: SQLiteOpenHelper) : KeyStore {
    companion object {
        const val CREATE = """CREATE TABLE ssh_keys(id TEXT PRIMARY KEY, name TEXT NOT NULL, algorithm TEXT NOT NULL, public_line TEXT NOT NULL,
            fingerprint TEXT NOT NULL, generated INTEGER NOT NULL, encrypted INTEGER NOT NULL, sealed_key BLOB NOT NULL, sealed_pass BLOB, created_at INTEGER NOT NULL)"""
    }

    override fun keys(): List<KeyInfo> = helper.readableDatabase.rawQuery("SELECT id,name,algorithm,public_line,fingerprint,generated,encrypted,sealed_pass IS NOT NULL,created_at FROM ssh_keys ORDER BY created_at", null).map {
        KeyInfo(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getInt(5) != 0, it.getInt(6) != 0, it.getInt(7) != 0, it.getLong(8))
    }

    override fun insertKey(k: KeyInfo, sealedKey: ByteArray, sealedPass: ByteArray?) {
        helper.writableDatabase.insertOrThrow("ssh_keys", null, ContentValues().apply {
            put("id", k.id); put("name", k.name); put("algorithm", k.algorithm); put("public_line", k.publicKeyLine); put("fingerprint", k.fingerprint)
            put("generated", if (k.generated) 1 else 0); put("encrypted", if (k.encrypted) 1 else 0); put("sealed_key", sealedKey); put("sealed_pass", sealedPass); put("created_at", k.createdAt)
        })
    }

    override fun updateKey(id: String, name: String, publicLine: String) {
        helper.writableDatabase.update("ssh_keys", ContentValues().apply { put("name", name); put("public_line", publicLine) }, "id=?", arrayOf(id))
    }
    override fun deleteKey(id: String) { helper.writableDatabase.delete("ssh_keys", "id=?", arrayOf(id)) }
    override fun sealedKey(id: String): Pair<ByteArray, ByteArray?>? =
        helper.readableDatabase.rawQuery("SELECT sealed_key, sealed_pass FROM ssh_keys WHERE id=?", arrayOf(id)).map { it.getBlob(0) to (if (it.isNull(1)) null else it.getBlob(1)) }.firstOrNull()

    private fun <T> Cursor.map(f: (Cursor) -> T): List<T> = use { c -> ArrayList<T>(c.count).also { while (c.moveToNext()) it += f(c) } }
}
