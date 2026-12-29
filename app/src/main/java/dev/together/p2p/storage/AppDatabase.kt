package dev.together.p2p.storage

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.together.p2p.diagnostics.DiagnosticComponent
import dev.together.p2p.diagnostics.DiagnosticEventId
import dev.together.p2p.diagnostics.DiagnosticLevel
import dev.together.p2p.diagnostics.DiagnosticLogger
import dev.together.p2p.diagnostics.DiagnosticPrivacyFilter
import dev.together.p2p.diagnostics.DiagnosticResult
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        PartnerStateEntity::class,
        OutboxEntity::class,
        MovementPointEntity::class,
        HistorySyncStateEntity::class,
        SharedPlaceEntity::class,
    ],
    version = 4,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun partnerDao(): PartnerDao
    abstract fun outboxDao(): OutboxDao
    abstract fun movementHistoryDao(): MovementHistoryDao
    abstract fun historySyncDao(): HistorySyncDao
    abstract fun sharedPlaceDao(): SharedPlaceDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `partner_state` ADD COLUMN `speedMps` REAL NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE `partner_state` ADD COLUMN `bearingDeg` REAL NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "ALTER TABLE `partner_state` ADD COLUMN `activityState` TEXT NOT NULL DEFAULT 'STILL'",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `movement_points` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `owner` TEXT NOT NULL,
                        `sourceSeqId` INTEGER NOT NULL,
                        `lat` REAL NOT NULL,
                        `lng` REAL NOT NULL,
                        `accuracyMeters` REAL NOT NULL,
                        `speedMps` REAL NOT NULL,
                        `bearingDeg` REAL NOT NULL,
                        `activityState` TEXT NOT NULL,
                        `timestampUtcMs` INTEGER NOT NULL,
                        `receivedAtUtcMs` INTEGER NOT NULL,
                        `isGapBreak` INTEGER NOT NULL,
                        `syncState` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_movement_points_owner_timestampUtcMs` ON `movement_points` (`owner`, `timestampUtcMs`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_movement_points_owner_syncState_timestampUtcMs` ON `movement_points` (`owner`, `syncState`, `timestampUtcMs`)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_movement_points_owner_timestampUtcMs_sourceSeqId` ON `movement_points` (`owner`, `timestampUtcMs`, `sourceSeqId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `history_sync_state` (
                        `id` INTEGER NOT NULL,
                        `ackedByPartnerUpToTsMs` INTEGER NOT NULL,
                        `partnerLastSyncedTsMs` INTEGER NOT NULL,
                        `lastPrunedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `partner_state` ADD COLUMN `lastLocationUtcMs` INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `partner_state` ADD COLUMN `moodEmoji` TEXT")
                db.execSQL("ALTER TABLE `partner_state` ADD COLUMN `moodText` TEXT")
                db.execSQL("ALTER TABLE `partner_state` ADD COLUMN `moodUpdatedAtUtcMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `partner_state` ADD COLUMN `moodExpiresAtUtcMs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `partner_state` ADD COLUMN `currentPlaceId` TEXT")
                db.execSQL("ALTER TABLE `partner_state` ADD COLUMN `currentPlaceName` TEXT")
                db.execSQL("ALTER TABLE `partner_state` ADD COLUMN `currentPlaceEmoji` TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `shared_places` (
                        `placeId` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `emoji` TEXT NOT NULL,
                        `lat` REAL NOT NULL,
                        `lng` REAL NOT NULL,
                        `radiusMeters` REAL NOT NULL,
                        `updatedAtUtcMs` INTEGER NOT NULL,
                        `isDeleted` INTEGER NOT NULL,
                        PRIMARY KEY(`placeId`)
                    )
                    """.trimIndent(),
                )
            }
        }

        const val DB_NAME = "together_encrypted.db"

        fun createEncrypted(
            context: Context,
            passphraseBytes: ByteArray,
            diagnosticLogger: DiagnosticLogger? = null,
        ): AppDatabase {
            try {
                System.loadLibrary("sqlcipher")
            } catch (err: Throwable) {
                diagnosticLogger?.updateStates(databaseState = "SQLCIPHER_LOAD_ERROR")
                diagnosticLogger?.record(
                    level = DiagnosticLevel.ERROR,
                    component = DiagnosticComponent.STORAGE,
                    eventId = DiagnosticEventId.SQLCIPHER_ERROR,
                    operation = "LOAD_SQLCIPHER",
                    result = DiagnosticResult.FAILURE,
                    errorCode = DiagnosticPrivacyFilter.sanitizeToken(err.javaClass.simpleName),
                )
                throw err
            }
            val factory = SupportOpenHelperFactory(passphraseBytes)
            return Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                DB_NAME,
            )
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .addCallback(
                    object : Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            runCatching { db.query("PRAGMA secure_delete = ON").close() }
                            runCatching { db.query("PRAGMA cipher_memory_security = ON").close() }
                            diagnosticLogger?.updateStates(databaseState = "SQLCIPHER_OPEN")
                            diagnosticLogger?.record(
                                level = DiagnosticLevel.INFO,
                                component = DiagnosticComponent.STORAGE,
                                eventId = DiagnosticEventId.DATABASE_STATE_CHANGED,
                                operation = "OPEN_ENCRYPTED_DB",
                                result = DiagnosticResult.SUCCESS,
                            )
                        }
                    }
                )
                .build()
        }

        fun createInMemory(context: Context): AppDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
