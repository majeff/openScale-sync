package com.health.openscale.sync.core.sync

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

object DriveArchive {
    const val MIME_TYPE = "application/gzip"
    private const val FORMAT_VERSION = 1
    private val gson = Gson()

    data class Key(val userId: Int, val category: String, val year: Int) {
        fun fileName(): String = "openscale-u${userId}-${safeCategory()}-$year.json.gz"
        private fun safeCategory(): String = category.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    data class Entry(
        @SerializedName("id") val id: Int,
        @SerializedName("timeMs") val timeMs: Long,
        @SerializedName("values") val values: List<OpenScaleMeasurementValue>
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
                .groupBy { it.identity.substringBefore('.') }
                .forEach { (namespace, values) ->
                    val categories = values.groupBy(::categoryOf)
                    categories.forEach { (category, categoryValues) ->
                        val key = Key(measurement.userId, "$namespace.$category", year)
                        partitions.getOrPut(key) { mutableListOf() }
                            .add(Entry(measurement.id, measurement.date.time, categoryValues))
                    }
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
            ?: throw IllegalArgumentException("Drive archive is empty")
        require(payload.formatVersion == FORMAT_VERSION) { "Unsupported Drive archive format" }
        require(payload.entries.all { it.timeMs >= 0L && it.values.isNotEmpty() }) {
            "Invalid Drive archive entry"
        }
        return payload
    }

    fun toMeasurements(payload: Payload): List<OpenScaleMeasurement> = payload.entries.map { entry ->
        OpenScaleMeasurement.fromValues(entry.id, payload.userId, Date(entry.timeMs), "", entry.values)
    }

    fun mergeFragments(measurements: List<OpenScaleMeasurement>): List<OpenScaleMeasurement> =
        measurements.groupBy { it.userId to it.date.time }.map { (key, fragments) ->
            val values = fragments.flatMap { it.values }.distinctBy { it.identity }
            OpenScaleMeasurement.fromValues(fragments.first().id, key.first, Date(key.second), "", values)
        }.sortedWith(compareBy<OpenScaleMeasurement> { it.userId }.thenBy { it.date.time })

    private fun categoryOf(value: OpenScaleMeasurementValue): String = when (value.identity) {
        "builtin.weight", "builtin.body_fat", "builtin.water", "builtin.muscle", "builtin.bone",
        "builtin.lbm", "builtin.bmi", "builtin.bmr", "builtin.tdee" -> "body"
        "builtin.systolic_pressure", "builtin.diastolic_pressure" -> "blood-pressure"
        "builtin.blood_glucose", "builtin.glucose_meal_context" -> "blood-glucose"
        else -> "other"
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
