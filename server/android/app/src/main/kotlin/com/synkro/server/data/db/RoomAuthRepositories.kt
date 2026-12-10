package com.synkro.server.data.db

import com.synkro.server.core.server.auth.AuditLogEntry
import com.synkro.server.core.server.auth.AuditLogRedactor
import com.synkro.server.core.server.auth.AuditLogRepository
import com.synkro.server.core.server.auth.AuditOutcome
import com.synkro.server.core.server.auth.PairedClientRecord
import com.synkro.server.core.server.auth.PairedClientRepository
import com.synkro.server.core.server.auth.RefreshTokenFamilyRecord
import com.synkro.server.core.server.auth.RefreshTokenRepository
import com.synkro.server.core.server.contract.ClientOs
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomPairedClientRepository @Inject constructor(
    private val dao: PairedClientDao,
) : PairedClientRepository {
    override suspend fun findById(clientId: String): PairedClientRecord? =
        dao.findById(clientId)?.toDomain()

    override suspend fun listActive(): List<PairedClientRecord> =
        dao.listActive().map { it.toDomain() }

    override suspend fun insert(record: PairedClientRecord) {
        dao.insert(record.toEntity())
    }

    override suspend fun markRevoked(clientId: String, revokedAtEpochMs: Long) {
        dao.markRevoked(clientId, revokedAtEpochMs)
    }

    override suspend fun updateLastSeen(clientId: String, lastSeenAtEpochMs: Long) {
        dao.updateLastSeen(clientId, lastSeenAtEpochMs)
    }

    private fun PairedClientEntity.toDomain(): PairedClientRecord = PairedClientRecord(
        clientId = clientId,
        clientName = clientName,
        clientOs = if (clientOs.equals("windows", ignoreCase = true)) ClientOs.WINDOWS else ClientOs.LINUX,
        clientPublicKeyB64Url = clientPublicKeyB64Url,
        scopes = scopesCsv.split(',').filter { it.isNotBlank() },
        createdAtEpochMs = createdAtEpochMs,
        revokedAtEpochMs = revokedAtEpochMs,
        lastSeenAtEpochMs = lastSeenAtEpochMs,
    )

    private fun PairedClientRecord.toEntity(): PairedClientEntity = PairedClientEntity(
        clientId = clientId,
        clientName = clientName,
        clientOs = clientOs.name.lowercase(),
        clientPublicKeyB64Url = clientPublicKeyB64Url,
        scopesCsv = scopes.joinToString(","),
        createdAtEpochMs = createdAtEpochMs,
        revokedAtEpochMs = revokedAtEpochMs,
        lastSeenAtEpochMs = lastSeenAtEpochMs,
    )
}

@Singleton
class RoomRefreshTokenRepository @Inject constructor(
    private val dao: RefreshTokenFamilyDao,
) : RefreshTokenRepository {
    override suspend fun findByCurrentHash(tokenHashHex: String): RefreshTokenFamilyRecord? =
        dao.findByCurrentHash(tokenHashHex)?.toDomain()

    override suspend fun findByPreviousHash(tokenHashHex: String): RefreshTokenFamilyRecord? =
        dao.findByPreviousHash(tokenHashHex)?.toDomain()

    override suspend fun insert(record: RefreshTokenFamilyRecord) {
        dao.insert(record.toEntity())
    }

    override suspend fun rotate(
        familyId: String,
        newCurrentHashHex: String,
        previousHashHex: String,
        issuedAtEpochMs: Long,
        expiresAtEpochMs: Long,
    ) {
        dao.rotate(
            familyId = familyId,
            newCurrentHashHex = newCurrentHashHex,
            previousHashHex = previousHashHex,
            issuedAtEpochMs = issuedAtEpochMs,
            expiresAtEpochMs = expiresAtEpochMs,
        )
    }

    override suspend fun revokeFamily(familyId: String) {
        dao.revokeFamily(familyId)
    }

    override suspend fun revokeAllForClient(clientId: String) {
        dao.revokeAllForClient(clientId)
    }

    private fun RefreshTokenFamilyEntity.toDomain(): RefreshTokenFamilyRecord = RefreshTokenFamilyRecord(
        familyId = familyId,
        clientId = clientId,
        currentTokenHashHex = currentTokenHashHex,
        previousTokenHashHex = previousTokenHashHex,
        issuedAtEpochMs = issuedAtEpochMs,
        expiresAtEpochMs = expiresAtEpochMs,
        revoked = revoked,
    )

    private fun RefreshTokenFamilyRecord.toEntity(): RefreshTokenFamilyEntity = RefreshTokenFamilyEntity(
        familyId = familyId,
        clientId = clientId,
        currentTokenHashHex = currentTokenHashHex,
        previousTokenHashHex = previousTokenHashHex,
        issuedAtEpochMs = issuedAtEpochMs,
        expiresAtEpochMs = expiresAtEpochMs,
        revoked = revoked,
    )
}

@Singleton
class RoomAuditLogRepository @Inject constructor(
    private val dao: AuditLogDao,
) : AuditLogRepository {
    override suspend fun record(entry: AuditLogEntry) {
        val sanitized = AuditLogRedactor.sanitize(entry.targetSummary)
        dao.insert(
            AuditLogEntity(
                timestampUtc = entry.timestampUtc,
                timestampEpochMs = entry.timestampEpochMs,
                clientId = entry.clientId,
                clientName = entry.clientName,
                sourceIp = entry.sourceIp,
                category = entry.category,
                action = entry.action,
                targetSummary = sanitized,
                outcome = entry.outcome.wireValue,
            ),
        )
        // Enforce 30-day rolling retention window.
        val cutoff = entry.timestampEpochMs - RETENTION_WINDOW_MS
        if (cutoff > 0L) {
            dao.pruneOlderThan(cutoff)
        }
    }

    override suspend fun recent(limit: Int): List<AuditLogEntry> =
        dao.recent(limit).map { entity ->
            AuditLogEntry(
                id = entity.id,
                timestampUtc = entity.timestampUtc,
                timestampEpochMs = entity.timestampEpochMs,
                clientId = entity.clientId,
                clientName = entity.clientName,
                sourceIp = entity.sourceIp,
                category = entity.category,
                action = entity.action,
                targetSummary = entity.targetSummary,
                outcome = AuditOutcome.entries.firstOrNull { it.wireValue == entity.outcome }
                    ?: AuditOutcome.FAILED,
            )
        }

    override suspend fun pruneOlderThan(cutoffEpochMs: Long): Int =
        dao.pruneOlderThan(cutoffEpochMs)

    companion object {
        const val RETENTION_WINDOW_MS: Long = 30L * 24L * 60L * 60L * 1000L
    }
}
