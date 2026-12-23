package com.health.openscale.sync.core.source

import com.health.openscale.sync.core.service.CloudHealthRecordType
import com.health.openscale.sync.core.service.CloudSourceRecord

data class DeletedXiaomiRecord(
    override val sourceId: String,
    override val updatedAtEpochMs: Long,
    override val deleted: Boolean = true,
    val type: CloudHealthRecordType
) : CloudSourceRecord

data class XiaomiWorkout(
    override val sourceId: String,
    override val updatedAtEpochMs: Long,
    override val deleted: Boolean = false,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val workoutType: String,
    val durationSeconds: Long,
    val distanceMeters: Double? = null,
    val caloriesKcal: Double? = null,
    val averageHeartRateBpm: Double? = null,
    val maxHeartRateBpm: Double? = null,
    val steps: Long? = null
) : CloudSourceRecord

data class XiaomiWorkoutPoint(
    val offsetSeconds: Long,
    val heartRateBpm: Double? = null,
    val paceSecondsPerKm: Double? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitudeMeters: Double? = null
)

data class XiaomiWorkoutDetail(
    override val sourceId: String,
    override val updatedAtEpochMs: Long,
    override val deleted: Boolean = false,
    val workoutId: String,
    val points: List<XiaomiWorkoutPoint>
) : CloudSourceRecord

data class XiaomiBodyMeasurement(
    override val sourceId: String,
    override val updatedAtEpochMs: Long,
    override val deleted: Boolean = false,
    val timeEpochMs: Long,
    val weightKg: Double,
    val bodyFatPercent: Double? = null,
    val bodyWaterKg: Double? = null,
    val boneMassKg: Double? = null,
    val basalMetabolicRateKcal: Double? = null,
    val leanBodyMassKg: Double? = null,
    val raw: Map<String, Double> = emptyMap()
) : CloudSourceRecord

internal fun String.toStableClientRecordId(kind: String): String =
    "xiaomi-health:$kind:$this"
