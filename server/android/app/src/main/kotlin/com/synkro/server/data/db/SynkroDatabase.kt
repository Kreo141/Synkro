package com.synkro.server.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Local SQLite Room persistence for paired desktop clients, hashed refresh token families,
 * immutable 30-day security audit logs (Task S-04), and location history (Task S-17).
 */
@Database(
    entities = [
        PairedClientEntity::class,
        RefreshTokenFamilyEntity::class,
        AuditLogEntity::class,
        LocationFixEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class SynkroDatabase : RoomDatabase() {
    abstract fun pairedClientDao(): PairedClientDao
    abstract fun refreshTokenFamilyDao(): RefreshTokenFamilyDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun locationHistoryDao(): LocationHistoryDao

    companion object {
        const val DATABASE_NAME: String = "synkro_server.db"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `location_fixes` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `latitude` REAL NOT NULL,
                        `longitude` REAL NOT NULL,
                        `accuracy_meters` REAL NOT NULL,
                        `altitude_meters` REAL,
                        `speed_mps` REAL,
                        `bearing_deg` REAL,
                        `provider` TEXT NOT NULL,
                        `is_mock` INTEGER NOT NULL,
                        `acquired_at` TEXT NOT NULL,
                        `acquired_at_epoch_ms` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_location_fixes_acquired_at_epoch_ms` ON `location_fixes` (`acquired_at_epoch_ms`)",
                )
            }
        }
    }
}
