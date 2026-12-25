package com.health.openscale.sync.core.sync

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.datatypes.RecordKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

object BackupArchive {
    const val MIME_TYPE = "application/gzip"
    private const val FORMAT_VERSION = 2
    private val gson = Gson()

    data class Key(val userId: Int, val category: String, val year: Int) {
        fun fileName(): String = "openscale-u$userId-$year-${safeCategory()}.json.gz"
        private fun safeCategory(): String = category.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    data class Entry(
        @SerializedName("id") val id: Int,
        @SerializedName("timeMs") val timeMs: Long,
        @SerializedName("values") val values: List<OpenScaleMeasurementValue>,
        @SerializedName("endMs") val endMs: Long? = null,
        @SerializedName("recordKind") val recordKind: RecordKind? = RecordKind.INSTANT,
        @SerializedName("source") val source: String? = null,
    )

    data class Payload(
        @SerializedName("formatVersion") val formatVersion: Int = FORMAT_VERSION,
        @SerializedName("userId") val userId: Int,
        @SerializedName("category") val category: String,
        @SerializedName("year") val year: Int,
        @SerializedName("entries") val entries: List<Entry>
    )

    data class Encoded(
        val key: Key,
        val fileName: String,
        val compressed: ByteArray,
        val contentHash: String,
        val entryCount: Int
    )

    fun split(measurements: List<OpenScaleMeasurement>, zone: ZoneId = ZoneId.systemDefault()): List<Encoded> {
        val partitions = linkedMapOf<Key, MutableList<Entry>>()
        measurements.sortedBy { it.date.time }.forEach { measurement ->
            val year = Instant.ofEpochMilli(measurement.date.time).atZone(zone).year
            measurement.values.filter { it.value != null || it.text != null }
                .groupBy { groupOf(it.identity) }
                .forEach { (category, categoryValues) ->
                    val key = Key(measurement.userId, category, year)
                    partitions.getOrPut(key) { mutableListOf() }
                        .add(Entry(
                            measurement.id,
                            measurement.date.time,
                            categoryValues,
                            measurement.endDate?.time,
                            measurement.recordKind,
                            measurement.source,
                        ))
                }
        }
        return partitions.map { (key, entries) -> encode(key, entries) }
    }

    fun encode(key: Key, entries: List<Entry>): Encoded {
        val sorted = entries.sortedWith(compareBy<Entry> { it.timeMs }.thenBy { it.id })
        val json = gson.toJson(Payload(FORMAT_VERSION, key.userId, key.category, key.year, sorted))
        val compressed = ByteArrayOutputStream().use { raw ->
            GZIPOutputStream(raw).use { gzip -> gzip.write(json.toByteArray(Charsets.UTF_8)) }
            raw.toByteArray()
        }
        return Encoded(key, key.fileName(), compressed, sha256(compressed), sorted.size)
    }

    fun decode(bytes: ByteArray): Payload {
        val json = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes().toString(Charsets.UTF_8) }
        val payload = gson.fromJson(json, Payload::class.java)
            ?: throw IllegalArgumentException("Backup archive is empty")
        require(payload.formatVersion == FORMAT_VERSION) { "Unsupported backup archive format" }
        require(payload.entries.all {
            it.timeMs >= 0L && it.values.isNotEmpty() && (it.endMs == null || it.endMs >= it.timeMs)
        }) {
            "Invalid backup archive entry"
        }
        return payload
    }

    fun toMeasurements(payload: Payload): List<OpenScaleMeasurement> = payload.entries.map { entry ->
        OpenScaleMeasurement.fromValues(
            entry.id,
            payload.userId,
            Date(entry.timeMs),
            "",
            entry.values,
            source = entry.source,
            endDate = entry.endMs?.let(::Date),
            recordKind = entry.recordKind ?: RecordKind.INSTANT,
        )
    }

    fun mergeFragments(measurements: List<OpenScaleMeasurement>): List<OpenScaleMeasurement> =
        measurements.groupBy { Triple(it.userId, it.date.time, it.id) }.map { (_, fragments) ->
            val first = fragments.first()
            val values = fragments.flatMap { it.values }.distinctBy { it.identity }
            val timed = fragments.firstOrNull { it.endDate != null || it.recordKind != RecordKind.INSTANT }
            OpenScaleMeasurement.fromValues(
                first.id,
                first.userId,
                first.date,
                "",
                values,
                source = fragments.firstNotNullOfOrNull { it.source },
                endDate = timed?.endDate,
                recordKind = timed?.recordKind ?: RecordKind.INSTANT,
            )
        }.sortedWith(compareBy<OpenScaleMeasurement> { it.userId }.thenBy { it.date.time }.thenBy { it.id })

    internal fun groupOf(identity: String): String = when {
        identity in VITAL_IDENTITIES || identity.contains("blood_pressure") ||
            identity.contains("blood_glucose") || identity.contains("heart_rate") ||
            identity.contains("uric_acid") || identity.contains("spo2") ||
            identity.contains("oxygen_saturation") || identity.contains("temperature") -> GROUP_VITALS
        identity.contains("step") || identity.contains("distance") ||
            identity.contains("active_minute") || identity.contains("exercise") ||
            identity.contains("activity") || identity.contains("active_calories") ||
            identity.contains("total_calories") || identity.contains("calories_burned") -> GROUP_ACTIVITY
        identity.contains("sleep") -> GROUP_SLEEP
        else -> GROUP_BODY
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private val VITAL_IDENTITIES = setOf(
        "builtin.systolic_pressure",
        "builtin.diastolic_pressure",
        "builtin.blood_glucose",
        "builtin.glucose_meal_context",
        "builtin.uric_acid"
    )
    internal const val GROUP_BODY = "body"
    internal const val GROUP_VITALS = "vitals"
    internal const val GROUP_ACTIVITY = "activity"
    internal const val GROUP_SLEEP = "sleep"
}
