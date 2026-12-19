package com.health.openscale.sync.core.sync

import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date

class DriveArchiveTest {
    private val utc = ZoneOffset.UTC

    @Test
    fun split_separatesUsersCategoriesAndYears() {
        val archives = DriveArchive.split(
            listOf(
                measurement(1, 7, "2024-12-31", body()),
                measurement(2, 7, "2025-01-01", body()),
                measurement(3, 7, "2025-01-02", clinical()),
                measurement(4, 8, "2025-01-03", body())
            ),
            utc
        )

        assertEquals(8, archives.size)
        assertEquals(
            setOf(
                "openscale-u7-builtin.weight-2024.json.gz",
                "openscale-u7-builtin.body_fat-2024.json.gz",
                "openscale-u7-builtin.weight-2025.json.gz",
                "openscale-u7-builtin.body_fat-2025.json.gz",
                "openscale-u7-builtin.systolic_pressure-2025.json.gz",
                "openscale-u7-builtin.diastolic_pressure-2025.json.gz",
                "openscale-u8-builtin.weight-2025.json.gz",
                "openscale-u8-builtin.body_fat-2025.json.gz"
            ),
            archives.mapTo(mutableSetOf()) { it.fileName }
        )
    }

    @Test
    fun encode_isDeterministicAndCompressed() {
        val entries = (1..50).map {
            DriveArchive.Entry(it, 1_700_000_000_000L + it, body())
        }
        val key = DriveArchive.Key(1, "builtin.body", 2025)
        val first = DriveArchive.encode(key, entries.reversed())
        val second = DriveArchive.encode(key, entries)

        assertEquals(first.contentHash, second.contentHash)
        assertTrue(first.compressed.size < entries.size * 100)
        assertTrue(DriveArchive.decode(first.compressed).entries.map { it.id } == (1..50).toList())
    }

    @Test
    fun changedArchiveGetsDifferentHash() {
        val key = DriveArchive.Key(1, "builtin.body", 2025)
        val original = DriveArchive.encode(key, listOf(DriveArchive.Entry(1, 1L, body())))
        val changed = DriveArchive.encode(
            key,
            listOf(DriveArchive.Entry(1, 1L, listOf(value("builtin.weight", 81f, "kg"))))
        )

        assertNotEquals(original.contentHash, changed.contentHash)
    }

    @Test
    fun mergeFragments_reassemblesOneMeasurementPerTimestamp() {
        val time = LocalDate.parse("2025-03-04").atStartOfDay(utc).toInstant().toEpochMilli()
        val fragments = listOf(
            OpenScaleMeasurement.fromValues(9, 3, Date(time), "", body()),
            OpenScaleMeasurement.fromValues(9, 3, Date(time), "", clinical())
        )

        val merged = DriveArchive.mergeFragments(fragments)

        assertEquals(1, merged.size)
        assertEquals(4, merged.single().values.size)
        assertEquals(80f, merged.single().weight)
    }

    @Test
    fun decode_restoresMeasurements() {
        val original = measurement(9, 3, "2025-03-04", body())
        val archives = DriveArchive.split(listOf(original), utc)
        val restored = DriveArchive.mergeFragments(
            archives.flatMap { DriveArchive.toMeasurements(DriveArchive.decode(it.compressed)) }
        ).single()

        assertEquals(original.id, restored.id)
        assertEquals(original.userId, restored.userId)
        assertEquals(original.date.time, restored.date.time)
        assertEquals(original.weight, restored.weight)
        assertEquals(original.values, restored.values)
    }

    private fun measurement(id: Int, userId: Int, date: String, values: List<OpenScaleMeasurementValue>) =
        OpenScaleMeasurement.fromValues(
            id,
            userId,
            Date(LocalDate.parse(date).atStartOfDay(utc).toInstant().toEpochMilli()),
            "",
            values
        )

    private fun body() = listOf(
        value("builtin.weight", 80f, "kg"),
        value("builtin.body_fat", 20f, "%")
    )

    private fun clinical() = listOf(
        value("builtin.systolic_pressure", 120f, "mm[Hg]"),
        value("builtin.diastolic_pressure", 80f, "mm[Hg]")
    )

    private fun value(identity: String, number: Float, unit: String) =
        OpenScaleMeasurementValue(identity, identity.substringAfter('.'), unit, false, number)
}
