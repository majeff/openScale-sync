package com.health.openscale.sync.core.source

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.health.openscale.sync.core.service.CloudHealthRecordType
import com.health.openscale.sync.core.service.CloudSourceRecord

class XiaomiJsonParser {
    fun parseChanges(json: String): XiaomiParsedPage {
        val root = JsonParser.parseString(json).asJsonObject
        val records = root.requiredArray("records").mapIndexed(::parseRecord)
        return XiaomiParsedPage(
            records = records,
            nextCursor = root.string("nextCursor", "next_cursor"),
            watermarkEpochMs = root.long("watermarkEpochMs", "watermark_epoch_ms", "updatedAtEpochMs")
        )
    }

    private fun parseRecord(index: Int, element: JsonElement): CloudSourceRecord {
        val objectValue = element.asJsonObject
        val type = CloudHealthRecordType.valueOf(
            objectValue.requiredString("type").uppercase()
        )
        val id = objectValue.requiredString("id", "sourceId")
        val updated = objectValue.requiredTimestamp("updatedAtEpochMs", "updated_at")
        val deleted = objectValue.boolean("deleted") ?: false
        if (deleted) return DeletedXiaomiRecord(id, updated, type = type)
        return when (type) {
            CloudHealthRecordType.WORKOUT -> XiaomiWorkout(
                sourceId = id,
                updatedAtEpochMs = updated,
                startEpochMs = objectValue.requiredTimestamp("startEpochMs", "start_time"),
                endEpochMs = objectValue.requiredTimestamp("endEpochMs", "end_time"),
                workoutType = objectValue.requiredString("workoutType", "workout_type"),
                durationSeconds = objectValue.requiredLong("durationSeconds", "duration"),
                distanceMeters = objectValue.double("distanceMeters", "distance_meters"),
                caloriesKcal = objectValue.double("caloriesKcal", "calories_kcal"),
                averageHeartRateBpm = objectValue.double("averageHeartRateBpm", "average_heart_rate"),
                maxHeartRateBpm = objectValue.double("maxHeartRateBpm", "max_heart_rate"),
                steps = objectValue.long("steps")
            )
            CloudHealthRecordType.WORKOUT_DETAIL -> XiaomiWorkoutDetail(
                sourceId = id,
                updatedAtEpochMs = updated,
                workoutId = objectValue.requiredString("workoutId", "workout_id"),
                points = (objectValue.array("points") ?: JsonArray())
                    .map { it.asJsonObject }
                    .map { point ->
                        XiaomiWorkoutPoint(
                            offsetSeconds = point.requiredLong("offsetSeconds", "offset_seconds"),
                            heartRateBpm = point.double("heartRateBpm", "heart_rate"),
                            paceSecondsPerKm = point.double("paceSecondsPerKm", "pace_seconds_per_km"),
                            latitude = point.double("latitude"),
                            longitude = point.double("longitude"),
                            altitudeMeters = point.double("altitudeMeters", "altitude_meters")
                        )
                    }
            )
            CloudHealthRecordType.WEIGHT,
            CloudHealthRecordType.BODY_COMPOSITION -> XiaomiBodyMeasurement(
                sourceId = id,
                updatedAtEpochMs = updated,
                timeEpochMs = objectValue.requiredTimestamp("timeEpochMs", "time"),
                weightKg = objectValue.requiredDouble("weightKg", "weight"),
                bodyFatPercent = objectValue.double("bodyFatPercent", "body_fat"),
                bodyWaterKg = objectValue.double("bodyWaterKg", "body_water"),
                boneMassKg = objectValue.double("boneMassKg", "bone_mass"),
                basalMetabolicRateKcal = objectValue.double(
                    "basalMetabolicRateKcal",
                    "basal_metabolic_rate"
                ),
                leanBodyMassKg = objectValue.double("leanBodyMassKg", "lean_body_mass"),
                raw = objectValue.objectValue("raw")?.entrySet()?.mapNotNull { (key, value) ->
                    value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.let { key to it.asDouble }
                }?.toMap().orEmpty()
            )
        }.also {
            require(!it.sourceId.isBlank()) { "records[$index].id 不可為空" }
        }
    }

    private fun JsonObject.requiredArray(vararg names: String): JsonArray =
        requireNotNull(array(*names)) { "缺少必要陣列 ${names.joinToString()}" }

    private fun JsonObject.requiredString(vararg names: String): String =
        requireNotNull(string(*names)) { "缺少必要字串 ${names.joinToString()}" }

    private fun JsonObject.requiredLong(vararg names: String): Long =
        requireNotNull(long(*names)) { "缺少必要整數 ${names.joinToString()}" }

    private fun JsonObject.requiredDouble(vararg names: String): Double =
        requireNotNull(double(*names)) { "缺少必要數值 ${names.joinToString()}" }

    private fun JsonObject.requiredTimestamp(vararg names: String): Long {
        val value = requiredLong(*names)
        return if (value in 1..9_999_999_999) value * 1_000 else value
    }

    private fun JsonObject.string(vararg names: String): String? =
        first(*names)?.takeIf { !it.isJsonNull }?.asString

    private fun JsonObject.long(vararg names: String): Long? =
        first(*names)?.takeIf { !it.isJsonNull }?.asLong

    private fun JsonObject.double(vararg names: String): Double? =
        first(*names)?.takeIf { !it.isJsonNull }?.asDouble

    private fun JsonObject.boolean(vararg names: String): Boolean? =
        first(*names)?.takeIf { !it.isJsonNull }?.asBoolean

    private fun JsonObject.array(vararg names: String): JsonArray? =
        first(*names)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonObject.objectValue(vararg names: String): JsonObject? =
        first(*names)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.first(vararg names: String): JsonElement? =
        names.firstNotNullOfOrNull(::get)
}

data class XiaomiParsedPage(
    val records: List<CloudSourceRecord>,
    val nextCursor: String?,
    val watermarkEpochMs: Long?
)
