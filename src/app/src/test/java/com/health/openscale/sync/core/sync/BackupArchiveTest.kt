package com.health.openscale.sync.core.sync

import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.datatypes.RecordKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date

class BackupArchiveTest {
    private val utc = ZoneOffset.UTC

    @Test
    fun split_separatesUsersCategoriesAndYears() {
        val archives = BackupArchive.split(
            listOf(
                measurement(1, 7, "2024-12-31", body()),
                measurement(2, 7, "2025-01-01", body()),
                measurement(3, 7, "2025-01-02", clinical()),
                measurement(4, 8, "2025-01-03", body())
            ),
            utc
        )

        assertEquals(4, archives.size)
        assertEquals(
            setOf(
                "openscale-u7-2024-body.json.gz",
                "openscale-u7-2025-body.json.gz",
                "openscale-u7-2025-vitals.json.gz",
                "openscale-u8-2025-body.json.gz"
            ),
            archives.mapTo(mutableSetOf()) { it.fileName }
        )
    }

    @Test
    fun groupClassificationKeepsFutureClinicalAndLifestyleCategoriesDistinct() {
        assertEquals(BackupArchive.GROUP_BODY, BackupArchive.groupOf("builtin.weight"))
        assertEquals(BackupArchive.GROUP_VITALS, BackupArchive.groupOf("builtin.blood_glucose"))
        assertEquals(BackupArchive.GROUP_VITALS, BackupArchive.groupOf("user.heart_rate"))
        assertEquals(BackupArchive.GROUP_ACTIVITY, BackupArchive.groupOf("user.daily_steps"))
        assertEquals(BackupArchive.GROUP_ACTIVITY, BackupArchive.groupOf("builtin.distance"))
        assertEquals(BackupArchive.GROUP_ACTIVITY, BackupArchive.groupOf("builtin.active_calories"))
        assertEquals(BackupArchive.GROUP_ACTIVITY, BackupArchive.groupOf("builtin.total_calories"))
        assertEquals(BackupArchive.GROUP_SLEEP, BackupArchive.groupOf("user.sleep_duration"))
    }

    @Test
    fun timedEntriesRestoreEndTimeAndRecordKindThroughFragments() {
        val start = LocalDate.parse("2025-03-04").atTime(23, 0).atZone(utc).toInstant().toEpochMilli()
        val end = start + 8 * 60 * 60 * 1000L
        val original = OpenScaleMeasurement.fromValues(
            10, 3, Date(start), "",
            listOf(value("builtin.sleep_duration", 480f, "min")),
            source = "provider:sleep.app?recordType=SleepSessionRecord&externalId=session-7",
            endDate = Date(end), recordKind = RecordKind.SESSION
        )
        val restored = BackupArchive.mergeFragments(
            BackupArchive.split(listOf(original), utc).flatMap {
                BackupArchive.toMeasurements(BackupArchive.decode(it.compressed))
            }
        ).single()

        assertEquals(start, restored.date.time)
        assertEquals(end, restored.endDate?.time)
        assertEquals(RecordKind.SESSION, restored.recordKind)
        assertEquals(original.values, restored.values)
        assertEquals(original.source, restored.source)
    }

    @Test
    fun encodedSourceMetadataSurvivesBackupRestoreIdentity() {
        val metadata = com.health.openscale.sync.core.service.HealthSourceMetadata(
            platform = "google-health-connect",
            sourceAppPackage = "com.example.health",
            recordType = "SleepSessionRecord",
            externalId = "client id/7"
        )

        assertEquals(metadata, com.health.openscale.sync.core.service.HealthSourceMetadata.decodeService(
            metadata.encodeService("provider:com.health.openscale.sync/Folder Backup")
        ))
    }

    @Test
    fun encode_isDeterministicAndCompressed() {
        val entries = (1..50).map {
            BackupArchive.Entry(it, 1_700_000_000_000L + it, body())
        }
        val key = BackupArchive.Key(1, "builtin.body", 2025)
        val first = BackupArchive.encode(key, entries.reversed())
        val second = BackupArchive.encode(key, entries)

        assertEquals(first.contentHash, second.contentHash)
        assertTrue(first.compressed.size < entries.size * 100)
        assertTrue(BackupArchive.decode(first.compressed).entries.map { it.id } == (1..50).toList())
    }

    @Test
    fun changedArchiveGetsDifferentHash() {
        val key = BackupArchive.Key(1, "builtin.body", 2025)
        val original = BackupArchive.encode(key, listOf(BackupArchive.Entry(1, 1L, body())))
        val changed = BackupArchive.encode(
            key,
            listOf(BackupArchive.Entry(1, 1L, listOf(value("builtin.weight", 81f, "kg"))))
        )

        assertNotEquals(original.contentHash, changed.contentHash)
    }

    @Test
    fun mergeFragments_reassemblesOneMeasurementPerIdAndPreservesSameTimeSources() {
        val time = LocalDate.parse("2025-03-04").atStartOfDay(utc).toInstant().toEpochMilli()
        val fragments = listOf(
            OpenScaleMeasurement.fromValues(9, 3, Date(time), "", body(), "provider:first.app?externalId=one"),
            OpenScaleMeasurement.fromValues(9, 3, Date(time), "", clinical(), "provider:first.app?externalId=one"),
            OpenScaleMeasurement.fromValues(10, 3, Date(time), "", body(), "provider:second.app?externalId=two"),
        )

        val merged = BackupArchive.mergeFragments(fragments)

        assertEquals(2, merged.size)
        val first = merged.single { it.id == 9 }
        assertEquals(4, first.values.size)
        assertEquals(80f, first.weight)
        assertEquals("provider:first.app?externalId=one", first.source)
        assertEquals("provider:second.app?externalId=two", merged.single { it.id == 10 }.source)
    }

    @Test
    fun decode_restoresMeasurements() {
        val original = measurement(9, 3, "2025-03-04", body())
        val archives = BackupArchive.split(listOf(original), utc)
        val restored = BackupArchive.mergeFragments(
            archives.flatMap { BackupArchive.toMeasurements(BackupArchive.decode(it.compressed)) }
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
