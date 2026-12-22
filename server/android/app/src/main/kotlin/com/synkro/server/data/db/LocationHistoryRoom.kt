package com.synkro.server.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.synkro.server.core.server.contract.LocationFix
import com.synkro.server.core.server.contract.LocationProvider
import com.synkro.server.feature.location.LocationHistoryPage
import com.synkro.server.feature.location.LocationHistoryRepository
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room table persisting recent location fixes for `GET /api/v1/location/history` (Task S-17).
 */
@Entity(
    tableName = "location_fixes",
    indices = [Index(value = ["acquired_at_epoch_ms"])],
)
data class LocationFixEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val latitude: Double,
    val longitude: Double,
    @ColumnInfo(name = "accuracy_meters")
    val accuracyMeters: Double,
    @ColumnInfo(name = "altitude_meters")
    val altitudeMeters: Double?,
    @ColumnInfo(name = "speed_mps")
    val speedMps: Double?,
    @ColumnInfo(name = "bearing_deg")
    val bearingDeg: Double?,
    val provider: String,
    @ColumnInfo(name = "is_mock")
    val isMock: Boolean,
    @ColumnInfo(name = "acquired_at")
    val acquiredAt: String,
    @ColumnInfo(name = "acquired_at_epoch_ms")
    val acquiredAtEpochMs: Long,
)

@Dao
interface LocationHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: LocationFixEntity): Long

    @Query(
        """
        SELECT * FROM location_fixes
        WHERE (:sinceEpochMs IS NULL OR acquired_at_epoch_ms >= :sinceEpochMs)
        ORDER BY acquired_at_epoch_ms DESC, id DESC
        LIMIT :limit OFFSET :offset
        """,
    )
    suspend fun listHistory(
        sinceEpochMs: Long?,
        limit: Int,
        offset: Int,
    ): List<LocationFixEntity>

    @Query("DELETE FROM location_fixes WHERE acquired_at_epoch_ms < :cutoffEpochMs")
    suspend fun pruneOlderThan(cutoffEpochMs: Long): Int
}

@Singleton
class RoomLocationHistoryRepository @Inject constructor(
    private val dao: LocationHistoryDao,
) : LocationHistoryRepository {

    override suspend fun saveFix(fix: LocationFix) {
        val epochMs = runCatching { Instant.parse(fix.acquiredAt).toEpochMilli() }
            .getOrDefault(System.currentTimeMillis())
        dao.insert(
            LocationFixEntity(
                latitude = fix.latitude,
                longitude = fix.longitude,
                accuracyMeters = fix.accuracyMeters,
                altitudeMeters = fix.altitudeMeters,
                speedMps = fix.speedMps,
                bearingDeg = fix.bearingDeg,
                provider = fix.provider.name,
                isMock = fix.isMock,
                acquiredAt = fix.acquiredAt,
                acquiredAtEpochMs = epochMs,
            ),
        )
    }

    override suspend fun listHistory(
        sinceEpochMs: Long?,
        limit: Int,
        offset: Int,
    ): LocationHistoryPage {
        val rows = dao.listHistory(
            sinceEpochMs = sinceEpochMs,
            limit = limit + 1,
            offset = offset,
        )
        val hasMore = rows.size > limit
        val pageRows = if (hasMore) rows.subList(0, limit) else rows
        val items = pageRows.map { row ->
            LocationFix(
                latitude = row.latitude,
                longitude = row.longitude,
                accuracyMeters = row.accuracyMeters,
                altitudeMeters = row.altitudeMeters,
                speedMps = row.speedMps,
                bearingDeg = row.bearingDeg,
                provider = runCatching { LocationProvider.valueOf(row.provider) }
                    .getOrDefault(LocationProvider.UNKNOWN),
                isMock = row.isMock,
                acquiredAt = row.acquiredAt,
            )
        }
        return LocationHistoryPage(items = items, hasMore = hasMore)
    }

    override suspend fun pruneOlderThan(cutoffEpochMs: Long) {
        dao.pruneOlderThan(cutoffEpochMs)
    }
}
