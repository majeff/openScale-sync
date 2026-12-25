/*
 *  Copyright (C) 2025  olie.xdev <olie.xdev@googlemail.com>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>
 *
 */
package com.health.openscale.sync.core.sync

import androidx.annotation.VisibleForTesting
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyTemperatureMeasurementLocation
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Temperature
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.RecordKind
import com.health.openscale.sync.core.service.HealthSourceMetadata
import com.health.openscale.sync.core.service.InboundMeasurement
import com.health.openscale.sync.core.service.SyncResult
import timber.log.Timber
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import kotlin.math.abs
import kotlin.reflect.KClass

class HealthConnectSync(private var healthConnectClient: HealthConnectClient) : SyncInterface(){
    /**
     * Why Health Connect would reject [measurement], or null when it is writable.
     *
     * This has to run BEFORE [buildRecords]: the androidx record constructors validate in their init
     * block and THROW, and the platform rejects a record timed in the future the same way — so an
     * out-of-range value never reached [writeRecords]' try/catch but tore down the whole caller
     * instead (issues #34 and #35). Filtering here also keeps one bad measurement from failing the
     * entire batch, since insertRecords() is all-or-nothing.
     *
     * These limits are Health Connect's, not openScale's: no other backend validates values
     * client-side, so none of them get a check like this.
     *
     * The returned text is for the log, not the UI — the user only ever sees the skipped count.
     */
    @VisibleForTesting
    internal fun rejectionReason(measurement: OpenScaleMeasurement, now: Instant = Instant.now()): String? {
        val start = measurement.date.toInstant()
        if (start.isAfter(now)) return "date $start is in the future"
        val end = measurement.endDate?.toInstant()
        if (measurement.recordKind != RecordKind.INSTANT && end == null) {
            return "${measurement.recordKind} record is missing end date"
        }
        if (end != null && end.isBefore(start)) return "end date $end is before $start"
        if (end?.isAfter(now) == true) return "end date $end is in the future"

        val isBodyMeasurement = measurement.weight > 0f || measurement.values.any { it.isBuiltin("WEIGHT") }
        if (measurement.weight <= 0f && !hasTimedHealthValues(measurement)) return "weight is ${measurement.weight}"

        if (isBodyMeasurement) outOfRange("weight", measurement.weight, MAX_WEIGHT_KG)?.let { return it }
        // Optional values are only built when present and > 0 (see buildRecords), so only those
        // need checking.
        fat(measurement)?.let { outOfRange("body fat", it, MAX_PERCENT) }?.let { return it }
        water(measurement)?.let { outOfRange("water", it, MAX_PERCENT) }?.let { return it }
        lbm(measurement)?.let { outOfRange("lean body mass", it, MAX_PERCENT) }?.let { return it }
        bone(measurement)?.let { outOfRange("bone", it, MAX_PERCENT) }?.let { return it }

        val bmr = builtinValue(measurement, "BMR") ?: 0f
        if (bmr > 0f) outOfRange("BMR", bmr, MAX_BMR_KCAL_PER_DAY)?.let { return it }
        builtinValue(measurement, "OXYGEN_SATURATION")?.let {
            outOfRange("oxygen saturation", it, MAX_PERCENT)?.let { reason -> return reason }
        }
        builtinValue(measurement, "HEART_RATE")?.let {
            outOfRange("heart rate", it, MAX_HEART_RATE_BPM)?.let { reason -> return reason }
        }
        builtinValue(measurement, "BODY_TEMPERATURE")?.let {
            outOfRange("body temperature", it, MAX_BODY_TEMPERATURE_C)?.let { reason -> return reason }
        }
        TIMED_VALUE_IDENTITIES.forEach { key ->
            builtinValue(measurement, key)?.let {
                outOfRange(key, it, Float.MAX_VALUE)?.let { reason -> return reason }
            }
        }

        return null
    }

    // The optional values a record is written for: present, and not a 0 a scale reports for "none".
    private fun fat(m: OpenScaleMeasurement) = m.body_fat?.takeIf { it > 0f }
    private fun water(m: OpenScaleMeasurement) = m.water?.takeIf { it > 0f }
    private fun lbm(m: OpenScaleMeasurement) = m.lbm?.takeIf { it > 0f }
    private fun bone(m: OpenScaleMeasurement) = m.bone?.takeIf { it > 0f }

    private fun builtinValue(m: OpenScaleMeasurement, key: String): Float? =
        m.values.firstOrNull { it.isBuiltin(key) }?.value

    private fun hasTimedHealthValues(m: OpenScaleMeasurement): Boolean =
        TIMED_VALUE_IDENTITIES.any { key -> builtinValue(m, key) != null }

    /** Health Connect's requireNonNegative is `value >= 0`, which NaN fails too — mirror that here. */
    private fun outOfRange(name: String, value: Float, max: Float): String? =
        if (!value.isFinite() || value < 0f || value > max) "$name is $value" else null

    /**
     * The record set one measurement maps to. Weight is always written; water, fat, lean body mass,
     * bone mass and BMR only when openScale actually has that value — a scale without body
     * composition must not put a 0 % body fat / 0 kg water weigh-in into Health Connect. Every
     * record carries a stable [buildMetadata] clientRecordId, which is what makes a re-insert an
     * upsert (see [insert]).
     *
     * Only call this for a measurement [rejectionReason] cleared — the constructors throw otherwise.
     */
    private fun buildRecords(measurement: OpenScaleMeasurement): List<Record> {
        val records = mutableListOf<Record>()

        if (measurement.weight > 0f) records.add(buildWeightRecord(measurement))
        water(measurement)?.let { records.add(buildWaterRecord(measurement, it)) }
        fat(measurement)?.let { records.add(buildFatRecord(measurement, it)) }
        lbm(measurement)?.let { records.add(buildLeanBodyMassRecord(measurement, it)) }
        bone(measurement)?.let { records.add(buildBoneMassRecord(measurement, it)) }

        val bmrValue = measurement.values.firstOrNull { it.isBuiltin("BMR") }?.value ?: 0f
        if (bmrValue > 0f) {
            records.add(buildBMRRecord(measurement))
        }
        buildStepsRecord(measurement)?.let(records::add)
        buildDistanceRecord(measurement)?.let(records::add)
        buildActiveCaloriesRecord(measurement)?.let(records::add)
        buildTotalCaloriesRecord(measurement)?.let(records::add)
        buildExerciseRecord(measurement)?.let(records::add)
        buildSleepRecord(measurement)?.let(records::add)
        buildHeartRateRecord(measurement)?.let(records::add)
        buildOxygenRecord(measurement)?.let(records::add)
        buildTemperatureRecord(measurement)?.let(records::add)

        return records
    }

    internal fun clientRecordIds(measurement: OpenScaleMeasurement): Set<String> =
        buildRecords(measurement).mapNotNullTo(linkedSetOf()) { it.metadata.clientRecordId }

    private suspend fun writeRecords(records: List<Record>) : SyncResult<Unit> {
        return try {
            healthConnectClient.insertRecords(records)
            SyncResult.Success(Unit)
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR,null ,e)
        }
    }

    suspend fun fullSync(measurements: List<OpenScaleMeasurement>) : SyncResult<Unit> =
        writeRecords(measurements.flatMap { buildRecords(it) })

    /**
     * Write one measurement. This is an UPSERT, not a blind add: every record carries a
     * clientRecordId derived from the openScale measurement id, and Health Connect replaces an
     * existing record of the same clientRecordId when the clientRecordVersion is higher (which
     * [buildMetadata] guarantees by stamping the current time). That is why [fullSync] can re-push
     * the whole history without duplicating it — and why [update] is the same operation.
     */
    suspend fun insert(measurement: OpenScaleMeasurement) : SyncResult<Unit> {
        rejectionReason(measurement)?.let { reason ->
            Timber.w("Health Connect: skipping measurement id=%d (%s)", measurement.id, reason)
            return SyncResult.Failure(SyncResult.ErrorType.INVALID_DATA, reason)
        }
        return writeRecords(buildRecords(measurement))
    }

    /**
     * 只刪除本程式在指定毫秒寫入的紀錄，避免誤刪同一秒內的其他量測。
     * 選填的資料類型不一定存在，因此不能直接以全部 clientRecordId 刪除。
     */
    suspend fun delete(date: Date) : SyncResult<Unit> = deleteRange(measurementWindow(date))

    private fun measurementWindow(date: Date): TimeRangeFilter {
        val instant = date.toInstant()
        return TimeRangeFilter.between(instant, instant.plusMillis(1))
    }

    suspend fun clear() : SyncResult<Unit> {
        val localDate = Date().toInstant().atZone(ZoneId.systemDefault()).toLocalDate()
        val startOfDay = localDate.minusYears(10).atStartOfDay(ZoneId.systemDefault()).toInstant()
        val endOfDay = localDate.plusYears(10).atStartOfDay(ZoneId.systemDefault()).toInstant()

        return deleteRange(TimeRangeFilter.between(startOfDay, endOfDay))
    }

    /**
     * Drop our records of [types] (default: every type we write) in [timeRange]. Health Connect
     * scopes deletes to the calling app, so this never reaches another app's data.
     */
    private suspend fun deleteRange(
        timeRange: TimeRangeFilter,
        types: Collection<KClass<out Record>> = RECORD_TYPES
    ) : SyncResult<Unit> {
        return try {
            types.forEach { healthConnectClient.deleteRecords(it, timeRange) }

            SyncResult.Success(Unit)
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.UNKNOWN_ERROR,null ,e)
        }
    }

    /**
     * Updating is writing: the clientRecordId upsert in [insert] already replaces the existing
     * records of this measurement in place.
     *
     * This deliberately does NOT read the current records back first. Doing so needed a dataOrigin
     * filter on our own package name, which is only correct for the Play build — the OSS and debug
     * flavors carry an applicationIdSuffix, so the filter named a foreign app there: with write-only
     * permissions Health Connect rejected the read outright (SecurityException, the op then stuck in
     * the retry queue forever), and with read permissions granted it silently matched nothing, so
     * every value except BMR was dropped from the update. Writing unconditionally is both correct on
     * every flavor and independent of the read permissions, which only the inbound path needs.
     *
     * It also fixes a second asymmetry: a value added in openScale after the first sync (say a fat
     * percentage) could never reach Health Connect, because the read found no record to update.
     *
     * The upsert cannot remove a value cleared in openScale, though (#55): its record is simply no
     * longer written. So every type this measurement no longer maps to is deleted in its window —
     * after the write, so a failed delete leaves a stale extra for the retry, never a gap.
     */
    suspend fun update(measurement: OpenScaleMeasurement) : SyncResult<Unit> {
        val written = insert(measurement)
        if (written is SyncResult.Failure) return written
        val cleared = RECORD_TYPES - buildRecords(measurement).map { it::class }.toSet()
        return deleteRange(measurementWindow(measurement.date), cleared)
    }

    /**
     * One inbound reading from Health Connect (foreign app): a weight plus whatever other metrics
     * the same weigh-in produced. [boneKg]/[leanKg] stay masses because that is openScale's own unit
     * for them, while fat and water are percentages of the weight.
     */
    data class InboundReading(
        val timeMs: Long,
        val weightKg: Float,
        val fatPct: Float? = null,
        val waterPct: Float? = null,
        val boneKg: Float? = null,
        val leanKg: Float? = null,
        val sourceAppPackage: String? = null
    )

    /**
     * Inbound (bidirectional): read the records written by OTHER apps since [sinceMillis], excluding
     * our own [ownPackage] writes (echo prevention via dataOrigin).
     *
     * The weight record is the anchor — Health Connect has no notion of "one weigh-in", so a reading
     * is a weight plus the other records closest to it within [INBOUND_GROUPING_TOLERANCE]. Matching
     * on the exact millisecond, as this did, silently dropped everything from apps that write their
     * records a moment apart or round to whole seconds. Each record is consumed once, by its nearest
     * weight, so two weigh-ins close together cannot both claim the same body-fat value.
     *
     * Basal metabolic rate is deliberately not imported: openScale derives it itself, so a foreign
     * value would be overwritten by its own calculation anyway.
     */
    suspend fun readInboundReadings(ownPackage: String, sinceMillis: Long): List<InboundReading> {
        // Health Connect applies the user's history-access permission to the requested range.
        val range = TimeRangeFilter.after(Instant.ofEpochMilli(sinceMillis))
        val weightSources = mutableMapOf<Long, String>()
        fun foreign(record: Record) = record.metadata.dataOrigin.packageName != ownPackage

        // The record types carry their instant on their own class (the shared interface is internal
        // to androidx), so each caller maps its record to (time, value) itself.
        suspend fun <T : Record> readForeign(type: KClass<T>, sample: (T) -> Pair<Long, Float>): List<Pair<Long, Float>> {
            val samples = mutableListOf<Pair<Long, Float>>()
            var pageToken: String? = null
            do {
                val response = healthConnectClient.readRecords(
                    ReadRecordsRequest(type, range, pageToken = pageToken)
                )
                samples += response.records.filter(::foreign).map { record ->
                    if (type == WeightRecord::class) {
                        val time = (record as WeightRecord).time.toEpochMilli()
                        weightSources.putIfAbsent(time, record.metadata.dataOrigin.packageName)
                    }
                    sample(record)
                }
                pageToken = response.pageToken
            } while (!pageToken.isNullOrEmpty())
            return samples
        }

        return groupInboundReadings(
            weights = readForeign(WeightRecord::class) {
                it.time.toEpochMilli() to it.weight.inKilograms.toFloat()
            },
            fatsPct = readForeign(BodyFatRecord::class) {
                it.time.toEpochMilli() to it.percentage.value.toFloat()
            },
            watersKg = readForeign(BodyWaterMassRecord::class) {
                it.time.toEpochMilli() to it.mass.inKilograms.toFloat()
            },
            bonesKg = readForeign(BoneMassRecord::class) {
                it.time.toEpochMilli() to it.mass.inKilograms.toFloat()
            },
            leansKg = readForeign(LeanBodyMassRecord::class) {
                it.time.toEpochMilli() to it.mass.inKilograms.toFloat()
            }
        ).map { it.copy(sourceAppPackage = weightSources[it.timeMs]) }
    }

    /** 讀取 activity、sleep 與 vitals 原始 record；不在同步層做日彙總。 */
    suspend fun readInboundTimedRecords(ownPackage: String, sinceMillis: Long): List<InboundMeasurement> {
        val startRange = TimeRangeFilter.after(Instant.ofEpochMilli(sinceMillis))
        suspend fun <T : Record> read(type: KClass<T>, convert: (T) -> List<InboundMeasurement>): List<InboundMeasurement> {
            val result = mutableListOf<InboundMeasurement>()
            var pageToken: String? = null
            do {
                val response = healthConnectClient.readRecords(ReadRecordsRequest(type, startRange, pageToken = pageToken))
                result += response.records.filter { it.metadata.dataOrigin.packageName != ownPackage }
                    .flatMap(convert)
                pageToken = response.pageToken
            } while (!pageToken.isNullOrEmpty())
            return result
        }
        fun metadata(record: Record, externalSuffix: String? = null): HealthSourceMetadata {
            val id = record.metadata.id.takeIf(String::isNotBlank)
                ?: record.metadata.clientRecordId
            return HealthSourceMetadata(
                platform = "Google Health Connect",
                sourceAppPackage = record.metadata.dataOrigin.packageName,
                recordType = record::class.simpleName.orEmpty(),
                externalId = externalSuffix?.let { suffix -> "$id:$suffix" } ?: id,
            )
        }
        fun value(identity: String, unit: String, number: Number): String =
            """[{"identity":"builtin.${identity.lowercase()}","unit":"$unit","value":$number}]"""
        fun interval(record: Record, start: Instant, end: Instant, json: String): InboundMeasurement =
            InboundMeasurement(
                timeMs = start.toEpochMilli(), weightKg = null, valuesJson = json,
                endMs = end.toEpochMilli(), recordKind = RecordKind.INTERVAL,
                source = metadata(record)
            )

        return buildList {
            addAll(read(StepsRecord::class) { record ->
                listOf(interval(record, record.startTime, record.endTime, value("STEPS", "count", record.count)))
            })
            addAll(read(DistanceRecord::class) { record ->
                listOf(interval(record, record.startTime, record.endTime, value("DISTANCE", "m", record.distance.inMeters)))
            })
            addAll(read(ActiveCaloriesBurnedRecord::class) { record ->
                listOf(interval(record, record.startTime, record.endTime, value("ACTIVE_CALORIES", "kcal", record.energy.inKilocalories)))
            })
            addAll(read(TotalCaloriesBurnedRecord::class) { record ->
                listOf(interval(record, record.startTime, record.endTime, value("TOTAL_CALORIES", "kcal", record.energy.inKilocalories)))
            })
            addAll(read(ExerciseSessionRecord::class) { record ->
                listOf(InboundMeasurement(
                    timeMs = record.startTime.toEpochMilli(), weightKg = null,
                    valuesJson = value("EXERCISE_DURATION", "min", java.time.Duration.between(record.startTime, record.endTime).toMinutes()),
                    endMs = record.endTime.toEpochMilli(), recordKind = RecordKind.SESSION,
                    source = metadata(record)
                ))
            })
            addAll(read(SleepSessionRecord::class) { record ->
                listOf(InboundMeasurement(
                    timeMs = record.startTime.toEpochMilli(), weightKg = null,
                    valuesJson = value("SLEEP_DURATION", "min", java.time.Duration.between(record.startTime, record.endTime).toMinutes()),
                    endMs = record.endTime.toEpochMilli(), recordKind = RecordKind.SESSION,
                    source = metadata(record)
                ))
            })
            addAll(read(HeartRateRecord::class) { record ->
                record.samples.mapIndexed { index, sample ->
                    InboundMeasurement(
                        timeMs = sample.time.toEpochMilli(), weightKg = null,
                        valuesJson = value("HEART_RATE", "/min", sample.beatsPerMinute),
                        source = metadata(record, "sample:$index")
                    )
                }
            })
            addAll(read(OxygenSaturationRecord::class) { record ->
                listOf(InboundMeasurement(
                    timeMs = record.time.toEpochMilli(), weightKg = null,
                    valuesJson = value("OXYGEN_SATURATION", "%", record.percentage.value),
                    source = metadata(record)
                ))
            })
            addAll(read(BodyTemperatureRecord::class) { record ->
                listOf(InboundMeasurement(
                    timeMs = record.time.toEpochMilli(), weightKg = null,
                    valuesJson = value("BODY_TEMPERATURE", "Cel", record.temperature.inCelsius),
                    source = metadata(record)
                ))
            })
        }
    }

    /**
     * Turn the per-type (timestamp, value) lists into one reading per weigh-in. Pure, so the
     * grouping rules are testable without a Health Connect client.
     */
    @VisibleForTesting
    internal fun groupInboundReadings(
        weights: List<Pair<Long, Float>>,
        fatsPct: List<Pair<Long, Float>> = emptyList(),
        watersKg: List<Pair<Long, Float>> = emptyList(),
        bonesKg: List<Pair<Long, Float>> = emptyList(),
        leansKg: List<Pair<Long, Float>> = emptyList()
    ): List<InboundReading> {
        if (weights.isEmpty()) return emptyList()
        val weightTimes = weights.map { it.first }

        /** Attach each candidate to its nearest weigh-in, closest candidate winning a contest. */
        fun near(candidates: List<Pair<Long, Float>>): Map<Long, Float> {
            val best = HashMap<Long, Pair<Long, Float>>()   // anchor -> (distance, value)
            for ((time, value) in candidates) {
                val anchor = weightTimes.minByOrNull { abs(it - time) } ?: continue
                val distance = abs(anchor - time)
                if (distance > INBOUND_GROUPING_TOLERANCE_MS) continue
                val held = best[anchor]
                if (held == null || distance < held.first) best[anchor] = distance to value
            }
            return best.mapValues { it.value.second }
        }

        val fatAt = near(fatsPct)
        val waterAt = near(watersKg)
        val boneAt = near(bonesKg)
        val leanAt = near(leansKg)

        return weights
            .map { (t, kg) ->
                InboundReading(
                    timeMs = t,
                    weightKg = kg,
                    fatPct = fatAt[t],
                    waterPct = waterAt[t]?.let { if (kg > 0f) it / kg * 100f else null },
                    boneKg = boneAt[t],
                    leanKg = leanAt[t]
                )
            }
            .groupBy { it.timeMs }
            .map { (_, readings) ->
                // 同一時間可能由不同 Health Connect 寫入者重複提供；只匯入一筆，
                // 欄位互補時補齊，值衝突時保留讀取順序的第一筆。
                val first = readings.first()
                first.copy(
                    fatPct = readings.firstNotNullOfOrNull { it.fatPct },
                    waterPct = readings.firstNotNullOfOrNull { it.waterPct },
                    boneKg = readings.firstNotNullOfOrNull { it.boneKg },
                    leanKg = readings.firstNotNullOfOrNull { it.leanKg }
                )
            }
    }

    private fun buildMetadata(measurement: OpenScaleMeasurement, type: String): Metadata {
        return Metadata.manualEntry(
            clientRecordId = measurement.id.toString() + "_" + type,
            clientRecordVersion = Instant.now().toEpochMilli()
        )
    }

    private fun offsetAt(instant: Instant) = ZoneId.systemDefault().rules.getOffset(instant)

    private fun buildStepsRecord(measurement: OpenScaleMeasurement): StepsRecord? {
        val count = builtinValue(measurement, "STEPS") ?: return null
        val start = measurement.date.toInstant()
        val end = measurement.endDate?.toInstant() ?: return null
        return StepsRecord(
            startTime = start, startZoneOffset = offsetAt(start),
            endTime = end, endZoneOffset = offsetAt(end),
            count = count.toLong(), metadata = buildMetadata(measurement, "steps")
        )
    }

    private fun buildDistanceRecord(measurement: OpenScaleMeasurement): DistanceRecord? {
        val value = builtinValue(measurement, "DISTANCE") ?: return null
        val start = measurement.date.toInstant()
        val end = measurement.endDate?.toInstant() ?: return null
        return DistanceRecord(
            startTime = start, startZoneOffset = offsetAt(start),
            endTime = end, endZoneOffset = offsetAt(end),
            distance = Length.meters(value.toDouble()), metadata = buildMetadata(measurement, "distance")
        )
    }

    private fun buildActiveCaloriesRecord(measurement: OpenScaleMeasurement): ActiveCaloriesBurnedRecord? {
        val value = builtinValue(measurement, "ACTIVE_CALORIES") ?: return null
        val start = measurement.date.toInstant()
        val end = measurement.endDate?.toInstant() ?: return null
        return ActiveCaloriesBurnedRecord(
            startTime = start, startZoneOffset = offsetAt(start),
            endTime = end, endZoneOffset = offsetAt(end),
            energy = Energy.kilocalories(value.toDouble()), metadata = buildMetadata(measurement, "active_calories")
        )
    }

    private fun buildTotalCaloriesRecord(measurement: OpenScaleMeasurement): TotalCaloriesBurnedRecord? {
        val value = builtinValue(measurement, "TOTAL_CALORIES") ?: return null
        val start = measurement.date.toInstant()
        val end = measurement.endDate?.toInstant() ?: return null
        return TotalCaloriesBurnedRecord(
            startTime = start, startZoneOffset = offsetAt(start),
            endTime = end, endZoneOffset = offsetAt(end),
            energy = Energy.kilocalories(value.toDouble()), metadata = buildMetadata(measurement, "total_calories")
        )
    }

    private fun buildExerciseRecord(measurement: OpenScaleMeasurement): ExerciseSessionRecord? {
        if (builtinValue(measurement, "EXERCISE_DURATION") == null) return null
        val start = measurement.date.toInstant()
        val end = measurement.endDate?.toInstant() ?: return null
        return ExerciseSessionRecord(
            startTime = start, startZoneOffset = offsetAt(start),
            endTime = end, endZoneOffset = offsetAt(end),
            metadata = buildMetadata(measurement, "exercise"),
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
        )
    }

    private fun buildSleepRecord(measurement: OpenScaleMeasurement): SleepSessionRecord? {
        if (builtinValue(measurement, "SLEEP_DURATION") == null) return null
        val start = measurement.date.toInstant()
        val end = measurement.endDate?.toInstant() ?: return null
        return SleepSessionRecord(
            startTime = start, startZoneOffset = offsetAt(start),
            endTime = end, endZoneOffset = offsetAt(end),
            metadata = buildMetadata(measurement, "sleep")
        )
    }

    private fun buildHeartRateRecord(measurement: OpenScaleMeasurement): HeartRateRecord? {
        val value = builtinValue(measurement, "HEART_RATE") ?: return null
        val start = measurement.date.toInstant()
        val end = measurement.endDate?.toInstant()?.takeIf { it > start } ?: start.plusMillis(1)
        return HeartRateRecord(
            startTime = start, startZoneOffset = offsetAt(start),
            endTime = end, endZoneOffset = offsetAt(end),
            samples = listOf(HeartRateRecord.Sample(start, value.toLong())),
            metadata = buildMetadata(measurement, "heart_rate")
        )
    }

    private fun buildOxygenRecord(measurement: OpenScaleMeasurement): OxygenSaturationRecord? {
        val value = builtinValue(measurement, "OXYGEN_SATURATION") ?: return null
        val time = measurement.date.toInstant()
        return OxygenSaturationRecord(
            time = time, zoneOffset = offsetAt(time),
            percentage = Percentage(value.toDouble()), metadata = buildMetadata(measurement, "oxygen_saturation")
        )
    }

    private fun buildTemperatureRecord(measurement: OpenScaleMeasurement): BodyTemperatureRecord? {
        val value = builtinValue(measurement, "BODY_TEMPERATURE") ?: return null
        val time = measurement.date.toInstant()
        return BodyTemperatureRecord(
            time = time, zoneOffset = offsetAt(time),
            temperature = Temperature.celsius(value.toDouble()),
            metadata = buildMetadata(measurement, "body_temperature"),
            measurementLocation = BodyTemperatureMeasurementLocation.MEASUREMENT_LOCATION_UNKNOWN
        )
    }

    private fun buildWeightRecord(measurement: OpenScaleMeasurement): WeightRecord {
        val measurementInstant = measurement.date.toInstant()
        val zoneOffset = ZoneId.systemDefault().rules.getOffset(measurementInstant)

        return WeightRecord(
            time = measurementInstant,
            zoneOffset = zoneOffset,
            weight = Mass.kilograms(measurement.weight.toDouble()),
            metadata = buildMetadata(measurement, "weight")
        )
    }

    private fun buildWaterRecord(measurement: OpenScaleMeasurement, waterPct: Float): BodyWaterMassRecord {
        val measurementInstant = measurement.date.toInstant()
        val zoneOffset = ZoneId.systemDefault().rules.getOffset(measurementInstant)

        return BodyWaterMassRecord(
            time = measurementInstant,
            zoneOffset = zoneOffset,
            mass = Mass.kilograms(measurement.weight.toDouble() * waterPct.toDouble() / 100),
            metadata = buildMetadata(measurement, "water")
        )
    }

    private fun buildFatRecord(measurement: OpenScaleMeasurement, fatPct: Float): BodyFatRecord {
        val measurementInstant = measurement.date.toInstant()
        val zoneOffset = ZoneId.systemDefault().rules.getOffset(measurementInstant)

        return BodyFatRecord(
            time = measurementInstant,
            zoneOffset = zoneOffset,
            percentage = Percentage(fatPct.toDouble()),
            metadata = buildMetadata(measurement, "fat")   // HC clientRecordId suffix — internal dedup key, kept stable
        )
    }

    private fun buildLeanBodyMassRecord(measurement: OpenScaleMeasurement, lbmPct: Float): LeanBodyMassRecord {
        val measurementInstant = measurement.date.toInstant()
        val zoneOffset = ZoneId.systemDefault().rules.getOffset(measurementInstant)

        return LeanBodyMassRecord(
            time = measurementInstant,
            zoneOffset = zoneOffset,
            mass = Mass.kilograms((measurement.weight * lbmPct / 100f).toDouble()),
            metadata = buildMetadata(measurement, "lbm")
        )
    }

    private fun buildBoneMassRecord(measurement: OpenScaleMeasurement, bonePct: Float): BoneMassRecord {
        val measurementInstant = measurement.date.toInstant()
        val zoneOffset = ZoneId.systemDefault().rules.getOffset(measurementInstant)

        return BoneMassRecord(
            time = measurementInstant,
            zoneOffset = zoneOffset,
            mass = Mass.kilograms((measurement.weight * bonePct / 100f).toDouble()),
            metadata = buildMetadata(measurement, "bone")
        )
    }

    private fun buildBMRRecord(measurement: OpenScaleMeasurement): BasalMetabolicRateRecord {
        val measurementInstant = measurement.date.toInstant()
        val zoneOffset = ZoneId.systemDefault().rules.getOffset(measurementInstant)
        val bmrKcalPerDay = (measurement.values.firstOrNull { it.isBuiltin("BMR") }?.value ?: 0f).toDouble()

        return BasalMetabolicRateRecord(
            time = measurementInstant,
            zoneOffset = zoneOffset,
            basalMetabolicRate = Power.kilocaloriesPerDay(bmrKcalPerDay),
            metadata = buildMetadata(measurement, "bmr")
        )
    }

    companion object {
        /** Every record type [buildRecords] can produce. */
        private val RECORD_TYPES: Set<KClass<out Record>> = setOf(
            WeightRecord::class,
            BodyFatRecord::class,
            BodyWaterMassRecord::class,
            LeanBodyMassRecord::class,
            BasalMetabolicRateRecord::class,
            BoneMassRecord::class,
            StepsRecord::class,
            DistanceRecord::class,
            ActiveCaloriesBurnedRecord::class,
            TotalCaloriesBurnedRecord::class,
            ExerciseSessionRecord::class,
            SleepSessionRecord::class,
            HeartRateRecord::class,
            OxygenSaturationRecord::class,
            BodyTemperatureRecord::class,
        )

        /**
         * How far from the weight record a body-composition record may sit and still count as the
         * same weigh-in. Wide enough for apps that write their records sequentially or round to
         * whole seconds, far too narrow to reach a neighbouring weigh-in.
         */
        private const val INBOUND_GROUPING_TOLERANCE_MS = 2_000L

        // The limits the androidx record constructors enforce (connect-client 1.1.0): WeightRecord
        // and the mass records take 0..1000 kg, BodyFatRecord 0..100 %, BasalMetabolicRateRecord
        // 0..10000 kcal/day. Exceeding any of them throws out of the constructor, hence
        // [rejectionReason].
        private const val MAX_WEIGHT_KG = 1_000f
        private const val MAX_PERCENT = 100f
        private const val MAX_BMR_KCAL_PER_DAY = 10_000f
        private const val MAX_HEART_RATE_BPM = 300f
        private const val MAX_BODY_TEMPERATURE_C = 100f
        private val TIMED_VALUE_IDENTITIES = setOf(
            "STEPS", "DISTANCE", "EXERCISE_DURATION", "ACTIVE_CALORIES", "TOTAL_CALORIES",
            "SLEEP_DURATION", "HEART_RATE", "OXYGEN_SATURATION", "BODY_TEMPERATURE",
        )
    }
}
