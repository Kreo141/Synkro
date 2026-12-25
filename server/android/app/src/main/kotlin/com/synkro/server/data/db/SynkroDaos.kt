package com.synkro.server.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface PairedClientDao {
    @Query("SELECT * FROM paired_clients WHERE client_id = :clientId LIMIT 1")
    suspend fun findById(clientId: String): PairedClientEntity?

    @Query("SELECT * FROM paired_clients WHERE revoked_at_epoch_ms IS NULL ORDER BY created_at_epoch_ms DESC")
    suspend fun listActive(): List<PairedClientEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: PairedClientEntity)

    @Query("UPDATE paired_clients SET revoked_at_epoch_ms = :revokedAtEpochMs WHERE client_id = :clientId")
    suspend fun markRevoked(clientId: String, revokedAtEpochMs: Long)

    @Query("UPDATE paired_clients SET last_seen_at_epoch_ms = :lastSeenAtEpochMs WHERE client_id = :clientId")
    suspend fun updateLastSeen(clientId: String, lastSeenAtEpochMs: Long)
}

@Dao
interface RefreshTokenFamilyDao {
    @Query("SELECT * FROM refresh_token_families WHERE current_token_hash_hex = :tokenHashHex LIMIT 1")
    suspend fun findByCurrentHash(tokenHashHex: String): RefreshTokenFamilyEntity?

    @Query("SELECT * FROM refresh_token_families WHERE previous_token_hash_hex = :tokenHashHex LIMIT 1")
    suspend fun findByPreviousHash(tokenHashHex: String): RefreshTokenFamilyEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: RefreshTokenFamilyEntity)

    @Query(
        """
        UPDATE refresh_token_families
        SET current_token_hash_hex = :newCurrentHashHex,
            previous_token_hash_hex = :previousHashHex,
            issued_at_epoch_ms = :issuedAtEpochMs,
            expires_at_epoch_ms = :expiresAtEpochMs
        WHERE family_id = :familyId
          AND current_token_hash_hex = :previousHashHex
          AND revoked = 0
        """,
    )
    suspend fun rotate(
        familyId: String,
        newCurrentHashHex: String,
        previousHashHex: String,
        issuedAtEpochMs: Long,
        expiresAtEpochMs: Long,
    ): Int

    @Query("UPDATE refresh_token_families SET revoked = 1 WHERE family_id = :familyId")
    suspend fun revokeFamily(familyId: String)

    @Query("UPDATE refresh_token_families SET revoked = 1 WHERE client_id = :clientId")
    suspend fun revokeAllForClient(clientId: String)
}

@Dao
interface AuditLogDao {
    @Insert
    suspend fun insert(entity: AuditLogEntity)

    @Query("SELECT * FROM audit_logs ORDER BY timestamp_epoch_ms DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<AuditLogEntity>

    @Query("DELETE FROM audit_logs WHERE timestamp_epoch_ms < :cutoffEpochMs")
    suspend fun pruneOlderThan(cutoffEpochMs: Long): Int
}
