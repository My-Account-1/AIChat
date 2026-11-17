package local.aichat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID
import org.json.JSONObject

/** 缓存按服务器和账号分区，整页投影与游标原子提交。 */
class LocalStore(context: Context) : SQLiteOpenHelper(context, "aichat.db", null, 1) {
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val vault = TokenVault()

    val deviceId: String =
        preferences.getString("device", null)
            ?: UUID.randomUUID().toString().also {
                preferences.edit().putString("device", it).commit()
            }
    var address: String
        get() = preferences.getString("address", "")!!
        set(value) {
            preferences.edit().putString("address", value).commit()
        }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE sessions(server_id TEXT, account_id TEXT, address TEXT NOT NULL, token TEXT NOT NULL, used_at INTEGER NOT NULL, PRIMARY KEY(server_id, account_id))"
        )
        db.execSQL(
            "CREATE TABLE accounts(server_id TEXT, account_id TEXT, profile TEXT, catalog TEXT, cursor INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(server_id, account_id))"
        )
        db.execSQL(
            "CREATE TABLE events(server_id TEXT, account_id TEXT, id TEXT, seq INTEGER NOT NULL, kind TEXT NOT NULL, entity_id TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(server_id, account_id, id))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun session(serverId: String? = null): Session? {
        val where = if (serverId == null) null else "server_id = ?"
        val args = serverId?.let { arrayOf(it) }
        readableDatabase.query("sessions", null, where, args, null, null, "used_at DESC", "1").use {
            if (!it.moveToFirst()) return null
            return Session(
                serverId = it.getString(it.getColumnIndexOrThrow("server_id")),
                accountId = it.getString(it.getColumnIndexOrThrow("account_id")),
                address = it.getString(it.getColumnIndexOrThrow("address")),
                token = vault.decrypt(it.getString(it.getColumnIndexOrThrow("token"))),
            )
        }
    }

    fun saveSession(session: Session) {
        writableDatabase.insertWithOnConflict(
            "sessions",
            null,
            ContentValues().apply {
                put("server_id", session.serverId)
                put("account_id", session.accountId)
                put("address", session.address)
                put("token", vault.encrypt(session.token))
                put("used_at", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        address = session.address
        preferences.edit().putString("active_server", session.serverId).commit()
    }

    fun activeSession(): Session? =
        preferences.getString("active_server", null)?.let { session(it) }

    fun clearActive() {
        preferences.edit().remove("active_server").commit()
    }

    fun forget(session: Session) {
        writableDatabase.delete(
            "sessions",
            "server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        )
        clearActive()
    }

    fun cache(session: Session): CachedAccount {
        readableDatabase
            .rawQuery(
                "SELECT profile, catalog, cursor FROM accounts WHERE server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            .use {
                if (!it.moveToFirst()) return CachedAccount(null, 0, null)
                return CachedAccount(
                    profile = it.getString(0)?.let { value -> Profile.from(JSONObject(value)) },
                    catalog = it.getString(1)?.let(::JSONObject),
                    cursor = it.getLong(2),
                )
            }
    }

    fun saveCatalog(session: Session, catalog: JSONObject) {
        ensureAccount(session)
        writableDatabase.update(
            "accounts",
            ContentValues().apply { put("catalog", catalog.toString()) },
            "server_id = ? AND account_id = ?",
            arrayOf(session.serverId, session.accountId),
        )
    }

    private fun ensureAccount(session: Session) {
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO accounts(server_id, account_id) VALUES (?, ?)",
            arrayOf(session.serverId, session.accountId),
        )
    }

    fun applyPage(session: Session, page: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ensureAccount(session)
            val events = page.getJSONArray("events")
            for (index in 0 until events.length()) {
                val event = events.getJSONObject(index)
                val inserted =
                    db.insertWithOnConflict(
                        "events",
                        null,
                        ContentValues().apply {
                            put("server_id", session.serverId)
                            put("account_id", session.accountId)
                            put("id", event.getString("id"))
                            put("seq", event.getLong("seq"))
                            put("kind", event.getString("kind"))
                            put("entity_id", event.getString("entity_id"))
                            put("payload", event.getJSONObject("payload").toString())
                        },
                        SQLiteDatabase.CONFLICT_IGNORE,
                    )
                if (inserted == -1L) continue
                when (event.getString("kind")) {
                    "profile.upsert" ->
                        db.update(
                            "accounts",
                            ContentValues().apply {
                                put("profile", event.getJSONObject("payload").toString())
                            },
                            "server_id = ? AND account_id = ?",
                            arrayOf(session.serverId, session.accountId),
                        )
                    else -> error("Unsupported event type")
                }
            }
            db.update(
                "accounts",
                ContentValues().apply {
                    put("cursor", maxOf(cache(session).cursor, page.getLong("cursor")))
                },
                "server_id = ? AND account_id = ?",
                arrayOf(session.serverId, session.accountId),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
