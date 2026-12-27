package com.health.openscale.sync.core.sync

import android.app.Application
import android.content.Context
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Pressure
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.service.SyncResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HealthConnectClinicalSyncTest {
    private val client = HealthConnectSyncTest.FakeHealthConnectClient()
    private val versionPreferences = RuntimeEnvironment.getApplication()
        .getSharedPreferences("clinical-versions-test", Context.MODE_PRIVATE)
        .also { it.edit().clear().commit() }
    private val sync = HealthConnectClinicalSync(client, versionPreferences)
    private val time = Instant.parse("2020-01-01T10:00:00Z")

    private fun value(identity: String, number: Float, unit: String) =
        OpenScaleMeasurementValue(identity, "", unit, false, number)

    private fun measurement(vararg values: OpenScaleMeasurementValue) =
        OpenScaleMeasurement.fromValues(42, 1, Date.from(time), "", values.toList())

    private fun pressure(systolic: Float = 120f, diastolic: Float = 80f) = measurement(
        value("builtin.systolic_pressure", systolic, "mm[Hg]"),
        value("builtin.diastolic_pressure", diastolic, "mm[Hg]")
    )

    @Test
    fun writesBloodPressureWithoutCreatingAWeightRecord() = runTest {
        assertTrue(sync.writeBloodPressure(pressure()) is SyncResult.Success)

        val record = client.written.single().single() as BloodPressureRecord
        assertEquals(120.0, record.systolic.inMillimetersOfMercury, 0.001)
        assertEquals(80.0, record.diastolic.inMillimetersOfMercury, 0.001)
        assertEquals(time, record.time)
        assertEquals("42_blood_pressure", record.metadata.clientRecordId)
        assertTrue(client.reads.isEmpty())
    }

    @Test
    fun writesBloodGlucoseInCanonicalUnitsWithoutCreatingAWeightRecord() = runTest {
        val reading = measurement(value("builtin.blood_glucose", 108f, "mg/dL"))

        assertTrue(sync.writeBloodGlucose(reading) is SyncResult.Success)

        val record = client.written.single().single() as BloodGlucoseRecord
        assertEquals(108.0, record.level.inMilligramsPerDeciliter, 0.001)
        assertEquals("42_blood_glucose", record.metadata.clientRecordId)
        assertEquals(BloodGlucoseRecord.RELATION_TO_MEAL_UNKNOWN, record.relationToMeal)
    }

    @Test
    fun writesRecognizedGlucoseMealContexts() = runTest {
        val expected = mapOf(
            "fasting" to BloodGlucoseRecord.RELATION_TO_MEAL_FASTING,
            "before_meal" to BloodGlucoseRecord.RELATION_TO_MEAL_BEFORE_MEAL,
            "after_meal" to BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL,
            "general" to BloodGlucoseRecord.RELATION_TO_MEAL_GENERAL,
        )
        for ((text, relation) in expected) {
            val meal = OpenScaleMeasurementValue("builtin.glucose_meal_context", "", "", false, text = text)
            assertTrue(sync.writeBloodGlucose(measurement(value("builtin.blood_glucose", 108f, "mg/dL"), meal)) is SyncResult.Success)
            assertEquals(relation, (client.written.last().single() as BloodGlucoseRecord).relationToMeal)
        }
    }

    @Test
    fun rejectsUnknownOrAmbiguousGlucoseMealContexts() = runTest {
        val glucose = value("builtin.blood_glucose", 108f, "mg/dL")
        val unknown = OpenScaleMeasurementValue("builtin.glucose_meal_context", "", "", false, text = "future_value")
        val known = unknown.copy(text = "before_meal")
        val failures = listOf(
            sync.writeBloodGlucose(measurement(glucose, unknown)),
            sync.writeBloodGlucose(measurement(glucose, known, known)),
            sync.writeBloodGlucose(measurement(glucose, known.copy(isDerived = true))),
            sync.writeBloodGlucose(measurement(glucose, known.copy(text = null))),
        )
        assertTrue(failures.all { it is SyncResult.Failure && it.errorType == SyncResult.ErrorType.INVALID_DATA })
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun repeatedWritesUseIncreasingVersionsEvenAfterRecreatingTheAdapter() = runTest {
        assertTrue(sync.writeBloodPressure(pressure()) is SyncResult.Success)
        val recreated = HealthConnectClinicalSync(client, versionPreferences)
        assertTrue(recreated.writeBloodPressure(pressure()) is SyncResult.Success)

        val first = client.written[0].single().metadata
        val second = client.written[1].single().metadata
        assertEquals(first.clientRecordId, second.clientRecordId)
        assertTrue(second.clientRecordVersion > first.clientRecordVersion)
    }

    @Test
    fun recordsManualEntryOnlyWhenSourceIsKnownToBeManual() = runTest {
        val sources = listOf("manual", "ble:example.device", "csv", "provider:other.app", null)
        for (source in sources) {
            assertTrue(sync.writeBloodPressure(pressure().copy(source = source)) is SyncResult.Success)
        }

        assertEquals(
            listOf(
                Metadata.RECORDING_METHOD_MANUAL_ENTRY,
                Metadata.RECORDING_METHOD_UNKNOWN,
                Metadata.RECORDING_METHOD_UNKNOWN,
                Metadata.RECORDING_METHOD_UNKNOWN,
                Metadata.RECORDING_METHOD_UNKNOWN,
            ),
            client.written.map { it.single().metadata.recordingMethod }
        )
    }

    @Test
    fun deletingPressureOnlyRemovesOwnMatchingRecordWithoutReading() = runTest {
        client.deleteOwnedPackage = "own.app"
        fun record(pkg: String, id: String) = BloodPressureRecord(
            time, null, client.metadataFrom(pkg, id),
            Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
        )
        val own = record("own.app", "42_blood_pressure")
        val otherId = record("own.app", "43_blood_pressure")
        val foreign = record("other.app", "42_blood_pressure")
        val glucose = BloodGlucoseRecord(
            time, null, client.metadataFrom("own.app", "42_blood_glucose"),
            BloodGlucose.milligramsPerDeciliter(100.0)
        )
        client.stored += listOf<Record>(own, otherId, foreign, glucose)

        assertTrue(sync.deleteBloodPressure(42) is SyncResult.Success)

        assertEquals(listOf(BloodPressureRecord::class to listOf("42_blood_pressure")), client.deletedClientIds)
        assertEquals(listOf<Record>(otherId, foreign, glucose), client.stored)
        assertTrue(client.reads.isEmpty())
        assertTrue(client.deleted.isEmpty())
    }

    @Test
    fun deletingGlucoseUsesItsOwnRecordIdAndReportsFailures() = runTest {
        assertTrue(sync.deleteBloodGlucose(42) is SyncResult.Success)
        assertEquals(listOf(BloodGlucoseRecord::class to listOf("42_blood_glucose")), client.deletedClientIds)
        assertTrue(sync.deleteBloodGlucose(0) is SyncResult.Failure)
        assertEquals(1, client.deletedClientIds.size)

        client.clientIdDeleteFailure = SecurityException("permission denied")
        val failure = sync.deleteBloodGlucose(42) as SyncResult.Failure
        assertEquals(SyncResult.ErrorType.API_ERROR, failure.errorType)
        assertTrue(failure.cause is SecurityException)

        client.clientIdDeleteFailure = CancellationException("cancelled")
        try {
            sync.deleteBloodGlucose(42)
            org.junit.Assert.fail("Expected cancellation")
        } catch (_: CancellationException) {}
    }

    @Test
    fun writeReportsInvalidIdsAndVersionPersistenceFailures() = runTest {
        val invalidId = pressure().copy(id = 0)
        assertEquals(SyncResult.ErrorType.INVALID_DATA, (sync.writeBloodPressure(invalidId) as SyncResult.Failure).errorType)

        versionPreferences.edit().putLong("clinical_record_version", Long.MAX_VALUE).commit()
        val failure = sync.writeBloodPressure(pressure()) as SyncResult.Failure
        assertEquals(SyncResult.ErrorType.API_ERROR, failure.errorType)
        assertTrue(failure.cause is IllegalStateException)
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun invalidClinicalValuesAreRejectedBeforeWriting() = runTest {
        val incomplete = measurement(value("builtin.systolic_pressure", 120f, "mm[Hg]"))
        val wrongUnit = measurement(value("builtin.blood_glucose", 6f, "mmol/L"))
        val duplicate = measurement(
            value("builtin.blood_glucose", 108f, "mg/dL"),
            value("builtin.blood_glucose", 110f, "mg/dL")
        )
        val failures = listOf(
            sync.writeBloodPressure(incomplete),
            sync.writeBloodPressure(pressure(systolic = Float.NaN)),
            sync.writeBloodPressure(pressure(diastolic = -1f)),
            sync.writeBloodPressure(pressure(systolic = 1000f)),
            sync.writeBloodGlucose(wrongUnit),
            sync.writeBloodGlucose(duplicate)
        )

        assertTrue(failures.all { it is SyncResult.Failure && it.errorType == SyncResult.ErrorType.INVALID_DATA })
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun readsEveryPressurePageExcludingOwnRecordsAndKeepsCanonicalUnits() = runTest {
        client.readsRejected = false
        client.pageSize = 1
        client.stored += BloodPressureRecord(
            time, null, client.metadataFrom("own.app"),
            Pressure.millimetersOfMercury(140.0), Pressure.millimetersOfMercury(90.0)
        )
        client.stored += BloodPressureRecord(
            time.plusSeconds(5), null, client.metadataFrom("other.app"),
            Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
        )

        val reading = sync.readBloodPressure("own.app", time.minusSeconds(1).toEpochMilli()).single()
        val values = OpenScaleMeasurementValue.parseList(reading.valuesJson).associateBy { it.identity }

        assertNull(reading.weightKg)
        assertEquals(time.plusSeconds(5).toEpochMilli(), reading.timeMs)
        assertEquals(120f, values.getValue("builtin.systolic_pressure").value!!, 0.001f)
        assertEquals(80f, values.getValue("builtin.diastolic_pressure").value!!, 0.001f)
        assertTrue(values.values.all { it.unit == "mm[Hg]" })
        assertEquals(listOf(null, "cursor:1"), client.reads.map { it.pageToken })
    }

    @Test
    fun readsBloodGlucoseFromMmolPerLiterAsCanonicalMilligramsPerDeciliter() = runTest {
        client.readsRejected = false
        client.stored += BloodGlucoseRecord(
            time, null, client.metadataFrom("other.app"), BloodGlucose.millimolesPerLiter(6.0),
            relationToMeal = BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL
        )

        val reading = sync.readBloodGlucose("own.app", 0).single()
        val values = OpenScaleMeasurementValue.parseList(reading.valuesJson).associateBy { it.identity }
        val value = values.getValue("builtin.blood_glucose")

        assertNull(reading.weightKg)
        assertEquals("mg/dL", value.unit)
        assertEquals(BloodGlucose.millimolesPerLiter(6.0).inMilligramsPerDeciliter, value.value!!.toDouble(), 0.001)
        assertEquals("after_meal", values.getValue("builtin.glucose_meal_context").text)
        assertEquals("Google Health Connect", reading.source?.platform)
        assertEquals("other.app", reading.source?.sourceAppPackage)
        assertEquals("BloodGlucoseRecord", reading.source?.recordType)
    }

    @Test
    fun failedLaterPageDoesNotReturnPartialReadings() = runTest {
        client.readsRejected = false
        client.pageSize = 1
        client.failingPageToken = "cursor:1"
        repeat(2) { index ->
            client.stored += BloodPressureRecord(
                time.plusSeconds(index.toLong()), null, client.metadataFrom("other.app"),
                Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
            )
        }

        try {
            sync.readBloodPressure("own.app", 0)
            org.junit.Assert.fail("Expected the page error")
        } catch (e: IllegalStateException) {
            assertEquals("scripted page failure", e.message)
        }
        assertFalse(client.reads.isEmpty())
    }
}
