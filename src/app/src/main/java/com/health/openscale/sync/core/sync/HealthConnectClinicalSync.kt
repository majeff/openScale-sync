/*
 * Copyright (C) 2026 openScale contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.health.openscale.sync.core.sync

import android.content.SharedPreferences
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Pressure
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.service.HealthSourceMetadata
import com.health.openscale.sync.core.service.InboundMeasurement
import com.health.openscale.sync.core.service.SyncResult
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.reflect.KClass

/**
 * 臨床紀錄不依賴體重資料；權限與同步方向由呼叫端決定。
 */
internal class HealthConnectClinicalSync(
    private val client: HealthConnectClient,
    private val versionPreferences: SharedPreferences
) {
    suspend fun readBloodPressure(ownPackage: String, sinceMs: Long): List<InboundMeasurement> =
        collapseDuplicateTimes(readForeign(BloodPressureRecord::class, ownPackage, sinceMs) { record ->
            InboundMeasurement(
                timeMs = record.time.toEpochMilli(),
                weightKg = null,
                valuesJson = clinicalJson(
                    SYSTOLIC to record.systolic.inMillimetersOfMercury,
                    DIASTOLIC to record.diastolic.inMillimetersOfMercury,
                    unit = PRESSURE_UNIT
                ),
                source = record.sourceMetadata(BloodPressureRecord::class.simpleName)
            )
        })

    suspend fun readBloodGlucose(ownPackage: String, sinceMs: Long): List<InboundMeasurement> =
        collapseDuplicateTimes(readForeign(BloodGlucoseRecord::class, ownPackage, sinceMs) { record ->
            InboundMeasurement(
                timeMs = record.time.toEpochMilli(),
                weightKg = null,
                valuesJson = glucoseJson(record.level.inMilligramsPerDeciliter, record.relationToMeal),
                source = record.sourceMetadata(BloodGlucoseRecord::class.simpleName)
            )
        })

    private fun Record.sourceMetadata(recordType: String?): HealthSourceMetadata =
        HealthSourceMetadata(
            platform = "Google Health Connect",
            sourceAppPackage = metadata.dataOrigin.packageName,
            recordType = recordType ?: this::class.simpleName.orEmpty(),
            externalId = metadata.clientRecordId
        )

    /** 同一毫秒只匯入一筆；衝突欄位保留 Health Connect 讀取順序中的第一筆。 */
    private fun collapseDuplicateTimes(readings: List<InboundMeasurement>): List<InboundMeasurement> =
        readings.groupBy { it.timeMs }.map { (_, duplicates) ->
            val merged = JSONArray()
            val identities = HashSet<String>()
            duplicates.forEach { reading ->
                reading.valuesJson?.let { payload ->
                    val values = JSONArray(payload)
                    for (index in 0 until values.length()) {
                        val value = values.getJSONObject(index)
                        val identity = value.getString("identity")
                        if (identities.add(identity)) merged.put(value)
                    }
                }
            }
            duplicates.first().copy(valuesJson = merged.toString())
        }

    private suspend fun <T : Record> readForeign(
        type: KClass<T>,
        ownPackage: String,
        sinceMs: Long,
        convert: (T) -> InboundMeasurement
    ): List<InboundMeasurement> {
        val result = mutableListOf<InboundMeasurement>()
        var pageToken: String? = null
        do {
            val response = client.readRecords(
                ReadRecordsRequest(type, TimeRangeFilter.after(Instant.ofEpochMilli(sinceMs)), pageToken = pageToken)
            )
            result += response.records.filter { it.metadata.dataOrigin.packageName != ownPackage }.map(convert)
            pageToken = response.pageToken
        } while (!pageToken.isNullOrEmpty())
        return result
    }

    suspend fun writeBloodPressure(measurement: OpenScaleMeasurement): SyncResult<Unit> =
        write(measurement) {
            BloodPressureRecord(
                time = measurement.date.toInstant(),
                zoneOffset = zoneOffset(measurement),
                systolic = Pressure.millimetersOfMercury(value(measurement, SYSTOLIC, PRESSURE_UNIT)),
                diastolic = Pressure.millimetersOfMercury(value(measurement, DIASTOLIC, PRESSURE_UNIT)),
                metadata = metadata(measurement, "blood_pressure")
            )
        }

    suspend fun writeBloodGlucose(measurement: OpenScaleMeasurement): SyncResult<Unit> =
        write(measurement) {
            BloodGlucoseRecord(
                time = measurement.date.toInstant(),
                zoneOffset = zoneOffset(measurement),
                level = BloodGlucose.milligramsPerDeciliter(value(measurement, GLUCOSE, GLUCOSE_UNIT)),
                relationToMeal = glucoseRelationToMeal(measurement),
                metadata = metadata(measurement, "blood_glucose")
            )
        }

    suspend fun deleteBloodPressure(measurementId: Int): SyncResult<Unit> =
        delete(BloodPressureRecord::class, measurementId, "blood_pressure")

    suspend fun deleteBloodGlucose(measurementId: Int): SyncResult<Unit> =
        delete(BloodGlucoseRecord::class, measurementId, "blood_glucose")

    private suspend fun delete(
        type: KClass<out Record>,
        measurementId: Int,
        suffix: String
    ): SyncResult<Unit> {
        if (measurementId <= 0) {
            return SyncResult.Failure(SyncResult.ErrorType.INVALID_DATA, "Invalid measurement ID")
        }
        return try {
            client.deleteRecords(type, emptyList(), listOf(clientRecordId(measurementId, suffix)))
            SyncResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "Health Connect delete failed", e)
        }
    }

    private suspend fun write(measurement: OpenScaleMeasurement, build: () -> Record): SyncResult<Unit> {
        val record = try {
            require(measurement.id > 0) { "Invalid measurement ID" }
            require(!measurement.date.toInstant().isAfter(Instant.now())) { "Measurement time is in the future" }
            build()
        } catch (e: IllegalArgumentException) {
            return SyncResult.Failure(SyncResult.ErrorType.INVALID_DATA, e.message, e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "Cannot prepare Health Connect record", e)
        }
        return try {
            client.insertRecords(listOf(record))
            SyncResult.Success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "Health Connect write failed", e)
        }
    }

    private fun value(measurement: OpenScaleMeasurement, identity: String, unit: String): Double {
        val matches = measurement.values.filter { it.identity == identity }
        require(matches.size == 1) { "Expected exactly one $identity value" }
        val entry = matches.single()
        require(entry.unit == unit && !entry.isDerived) { "$identity requires measured values in $unit" }
        val number = entry.value
        require(number != null && number.isFinite() && number > 0f) { "$identity must be a finite positive value" }
        return number.toDouble()
    }

    private fun glucoseRelationToMeal(measurement: OpenScaleMeasurement): Int {
        val entries = measurement.values.filter { it.identity == GLUCOSE_MEAL_CONTEXT }
        require(entries.size <= 1) { "Expected at most one glucose meal context" }
        val entry = entries.singleOrNull() ?: return BloodGlucoseRecord.RELATION_TO_MEAL_UNKNOWN
        require(!entry.isDerived && entry.unit.isEmpty() && entry.value == null) {
            "Invalid glucose meal context"
        }
        return when (entry.text) {
            "fasting" -> BloodGlucoseRecord.RELATION_TO_MEAL_FASTING
            "before_meal" -> BloodGlucoseRecord.RELATION_TO_MEAL_BEFORE_MEAL
            "after_meal" -> BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL
            "general" -> BloodGlucoseRecord.RELATION_TO_MEAL_GENERAL
            else -> throw IllegalArgumentException("Unknown glucose meal context")
        }
    }

    private fun metadata(measurement: OpenScaleMeasurement, type: String): Metadata {
        val id = clientRecordId(measurement.id, type)
        val version = nextClientRecordVersion()
        return if (measurement.source == "manual") {
            Metadata.manualEntry(clientRecordId = id, clientRecordVersion = version)
        } else {
            Metadata.unknownRecordingMethod(clientRecordId = id, clientRecordVersion = version)
        }
    }

    private fun clientRecordId(measurementId: Int, type: String) = "${measurementId}_$type"

    private fun nextClientRecordVersion(): Long = synchronized(versionLock) {
        val previous = versionPreferences.getLong(VERSION_KEY, 0)
        check(previous < Long.MAX_VALUE) { "Health Connect record version exhausted" }
        val next = maxOf(Instant.now().toEpochMilli(), previous + 1)
        check(versionPreferences.edit().putLong(VERSION_KEY, next).commit()) {
            "Cannot persist Health Connect record version"
        }
        next
    }

    private fun zoneOffset(measurement: OpenScaleMeasurement) =
        ZoneId.systemDefault().rules.getOffset(measurement.date.toInstant())

    private fun clinicalJson(vararg values: Pair<String, Double>, unit: String): String =
        JSONArray().apply {
            values.forEach { (identity, value) ->
                put(JSONObject().put("identity", identity).put("unit", unit).put("value", value))
            }
        }.toString()

    private fun glucoseJson(value: Double, relationToMeal: Int): String = JSONArray().apply {
        put(JSONObject().put("identity", GLUCOSE).put("unit", GLUCOSE_UNIT).put("value", value))
        glucoseMealContext(relationToMeal)?.let {
            put(JSONObject().put("identity", GLUCOSE_MEAL_CONTEXT).put("unit", "").put("text", it))
        }
    }.toString()

    private fun glucoseMealContext(relationToMeal: Int): String? = when (relationToMeal) {
        BloodGlucoseRecord.RELATION_TO_MEAL_FASTING -> "fasting"
        BloodGlucoseRecord.RELATION_TO_MEAL_BEFORE_MEAL -> "before_meal"
        BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL -> "after_meal"
        BloodGlucoseRecord.RELATION_TO_MEAL_GENERAL -> "general"
        else -> null
    }

    companion object {
        private const val SYSTOLIC = "builtin.systolic_pressure"
        private const val DIASTOLIC = "builtin.diastolic_pressure"
        private const val GLUCOSE = "builtin.blood_glucose"
        private const val GLUCOSE_MEAL_CONTEXT = "builtin.glucose_meal_context"
        private const val PRESSURE_UNIT = "mm[Hg]"
        private const val GLUCOSE_UNIT = "mg/dL"
        private const val VERSION_KEY = "clinical_record_version"
        private val versionLock = Any()
    }
}
