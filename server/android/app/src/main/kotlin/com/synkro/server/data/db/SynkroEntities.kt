package com.synkro.server.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "paired_clients")
data class PairedClientEntity(
    @PrimaryKey
    @ColumnInfo(name = "client_id")
    val clientId: String,
    @ColumnInfo(name = "client_name")
    val clientName: String,
    @ColumnInfo(name = "client_os")
    val clientOs: String,
    @ColumnInfo(name = "client_public_key")
    val clientPublicKeyB64Url: String,
    @ColumnInfo(name = "scopes_csv")
    val scopesCsv: String,
    @ColumnInfo(name = "created_at_epoch_ms")
    val createdAtEpochMs: Long,
    @ColumnInfo(name = "revoked_at_epoch_ms")
    val revokedAtEpochMs: Long?,
    @ColumnInfo(name = "last_seen_at_epoch_ms")
    val lastSeenAtEpochMs: Long?,
)

@Entity(
    tableName = "refresh_token_families",
    indices = [
        Index(value = ["client_id"]),
        Index(value = ["current_token_hash_hex"], unique = true),
        Index(value = ["previous_token_hash_hex"]),
    ],
)
data class RefreshTokenFamilyEntity(
    @PrimaryKey
    @ColumnInfo(name = "family_id")
    val familyId: String,
    @ColumnInfo(name = "client_id")
    val clientId: String,
    @ColumnInfo(name = "current_token_hash_hex")
    val currentTokenHashHex: String,
    @ColumnInfo(name = "previous_token_hash_hex")
    val previousTokenHashHex: String?,
    @ColumnInfo(name = "issued_at_epoch_ms")
    val issuedAtEpochMs: Long,
    @ColumnInfo(name = "expires_at_epoch_ms")
    val expiresAtEpochMs: Long,
    @ColumnInfo(name = "revoked")
    val revoked: Boolean,
)

@Entity(
    tableName = "audit_logs",
    indices = [
        Index(value = ["timestamp_epoch_ms"]),
        Index(value = ["client_id"]),
    ],
)
data class AuditLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "timestamp_utc")
    val timestampUtc: String,
    @ColumnInfo(name = "timestamp_epoch_ms")
    val timestampEpochMs: Long,
    @ColumnInfo(name = "client_id")
    val clientId: String?,
    @ColumnInfo(name = "client_name")
    val clientName: String?,
    @ColumnInfo(name = "source_ip")
    val sourceIp: String?,
    @ColumnInfo(name = "category")
    val category: String,
    @ColumnInfo(name = "action")
    val action: String,
    @ColumnInfo(name = "target_summary")
    val targetSummary: String,
    @ColumnInfo(name = "outcome")
    val outcome: String,
)
