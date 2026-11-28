package local.aichat.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert

/** 会话按服务端和账号保存，以登录实例区分同一账号的新旧凭据。 */
@Entity(tableName = "sessions", primaryKeys = ["server_id", "account_id"])
internal data class StoredSession(
    @ColumnInfo(name = "server_id") val serverId: String,
    @ColumnInfo(name = "account_id") val accountId: String,
    val address: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "key_alias") val keyAlias: String,
    @ColumnInfo(name = "used_at") val usedAt: Long,
) {
    fun session() = Session(
        serverId = serverId,
        accountId = accountId,
        address = address,
        id = sessionId,
        keyAlias = keyAlias,
    )
}

/** 设备选定的服务器地址和当前登录账号共用一份记录。 */
@Entity(tableName = "active_connection")
internal data class ActiveConnection(
    val address: String,
    @ColumnInfo(name = "active_server") val serverId: String?,
    @ColumnInfo(name = "active_account") val accountId: String?,
    @PrimaryKey val singleton: Int = 1,
)

@Dao
internal interface ConnectionDao {
    @Query("SELECT address FROM active_connection WHERE singleton = 1")
    fun address(): String?

    @Query(
        """SELECT sessions.* FROM active_connection JOIN sessions
           ON sessions.server_id = active_connection.active_server
           AND sessions.account_id = active_connection.active_account
           WHERE active_connection.singleton = 1""",
    )
    fun activeSession(): StoredSession?

    @Query("SELECT * FROM sessions WHERE server_id = :serverId ORDER BY used_at DESC LIMIT 1")
    fun lastSession(serverId: String): StoredSession?

    @Query("SELECT * FROM sessions WHERE server_id = :serverId AND account_id = :accountId")
    fun findSession(serverId: String, accountId: String): StoredSession?

    @Upsert
    fun save(session: StoredSession)

    @Upsert
    fun select(connection: ActiveConnection)

    @Query(
        """DELETE FROM sessions
           WHERE server_id = :serverId AND account_id = :accountId AND session_id = :sessionId""",
    )
    fun delete(serverId: String, accountId: String, sessionId: String): Int

    @Query(
        """UPDATE active_connection SET active_server = NULL, active_account = NULL
           WHERE singleton = 1 AND active_server = :serverId AND active_account = :accountId""",
    )
    fun clearSelection(serverId: String, accountId: String)
}

/** 客户端本地数据共用同一个数据库及事务。 */
@Database(
    entities = [StoredSession::class, ActiveConnection::class],
    version = 1,
    exportSchema = false,
)
internal abstract class AppDatabase : RoomDatabase() {
    abstract fun connections(): ConnectionDao
}
