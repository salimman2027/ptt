package com.nq.callptt.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "profile")
data class ProfileEntity(
    @PrimaryKey val id: Int = 1,
    val deviceId: String,
    val name: String,
    val code: String,
    val department: String,
    val deviceName: String,
    /** Admin rights are protected by a separate PIN — never by the employee code. */
    val adminPinHash: String? = null,
    val adminPinSalt: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "call_log")
data class CallLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val peerDeviceId: String,
    val peerName: String,
    val peerDepartment: String,
    val direction: String,
    val startedAt: Long,
    val durationSec: Int
)

@Entity(tableName = "manual_peer")
data class ManualPeerEntity(
    @PrimaryKey val ip: String,
    val addedAt: Long = System.currentTimeMillis()
)

/** Internet mode: connection to the standalone NQ Call server. */
@Entity(tableName = "server_config")
data class ServerConfigEntity(
    @PrimaryKey val id: Int = 1,
    val url: String,
    val employeeCode: String,
    val pin: String,
    val enabled: Boolean
)

enum class CallDirection {
    IN, OUT, MISSED, REJECTED,
    OUT_NO_ANSWER, OUT_REJECTED, OUT_BUSY, OUT_CANCELLED,
    PTT_IN, PTT_OUT
}

@Dao
interface ProfileDao {
    @Query("SELECT * FROM profile WHERE id = 1")
    fun observe(): Flow<ProfileEntity?>

    @Query("SELECT * FROM profile WHERE id = 1")
    suspend fun get(): ProfileEntity?

    @Upsert
    suspend fun upsert(profile: ProfileEntity)
}

@Dao
interface CallLogDao {
    @Query("SELECT * FROM call_log ORDER BY startedAt DESC LIMIT 500")
    fun observeAll(): Flow<List<CallLogEntity>>

    @Insert
    suspend fun insert(entry: CallLogEntity)

    @Query("DELETE FROM call_log")
    suspend fun clear()
}

@Dao
interface ManualPeerDao {
    @Query("SELECT * FROM manual_peer ORDER BY addedAt")
    fun observeAll(): Flow<List<ManualPeerEntity>>

    @Query("SELECT * FROM manual_peer")
    suspend fun getAll(): List<ManualPeerEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(peer: ManualPeerEntity)

    @Query("DELETE FROM manual_peer WHERE ip = :ip")
    suspend fun delete(ip: String)
}

@Dao
interface ServerConfigDao {
    @Query("SELECT * FROM server_config WHERE id = 1")
    fun observe(): Flow<ServerConfigEntity?>

    @Query("SELECT * FROM server_config WHERE id = 1")
    suspend fun get(): ServerConfigEntity?

    @Upsert
    suspend fun upsert(cfg: ServerConfigEntity)
}

@Database(
    entities = [ProfileEntity::class, CallLogEntity::class, ManualPeerEntity::class, ServerConfigEntity::class],
    version = 2,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun profileDao(): ProfileDao
    abstract fun callLogDao(): CallLogDao
    abstract fun manualPeerDao(): ManualPeerDao
    abstract fun serverConfigDao(): ServerConfigDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `server_config` (`id` INTEGER NOT NULL, `url` TEXT NOT NULL, " +
                        "`employeeCode` TEXT NOT NULL, `pin` TEXT NOT NULL, `enabled` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "nq_callptt.db")
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}
