package com.synkro.server.data.db

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Local SQLite Room persistence for paired desktop clients, hashed refresh token families,
 * and immutable 30-day security audit logs (Task S-04).
 */
@Database(
    entities = [
        PairedClientEntity::class,
        RefreshTokenFamilyEntity::class,
        AuditLogEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class SynkroDatabase : RoomDatabase() {
    abstract fun pairedClientDao(): PairedClientDao
    abstract fun refreshTokenFamilyDao(): RefreshTokenFamilyDao
    abstract fun auditLogDao(): AuditLogDao

    companion object {
        const val DATABASE_NAME: String = "synkro_server.db"
    }
}
