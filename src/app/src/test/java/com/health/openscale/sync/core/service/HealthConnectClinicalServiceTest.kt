/*
 * Copyright (C) 2026 openScale contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.health.openscale.sync.core.service

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Pressure
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.model.SyncDirection
import com.health.openscale.sync.core.sync.HealthConnectSyncTest
import com.health.openscale.sync.core.work.PeriodicSyncWorker
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HealthConnectClinicalServiceTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var client: HealthConnectSyncTest.FakeHealthConnectClient
    private lateinit var provider: FakeDataProvider
    private lateinit var pressure: HealthConnectClinicalService
    private lateinit var glucose: HealthConnectClinicalService
    private val time = Instant.parse("2020-01-01T10:00:00Z")

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("clinical_service_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        for (name in listOf("Health Connect Blood Pressure", "Health Connect Blood Glucose")) {
            for (prefix in listOf("export_ledger_", "retry_queue_", "inbound_origin_")) {
                context.getSharedPreferences(prefix + name, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }
        context.getSharedPreferences("health_connect_clinical_versions", Context.MODE_PRIVATE).edit().clear().commit()
        client = HealthConnectSyncTest.FakeHealthConnectClient()
        provider = FakeDataProvider(context, prefs).apply { providerApiVersion = 7 }
        pressure = service(ClinicalCategory.BLOOD_PRESSURE)
        pressure.viewModel().setSyncDirection(SyncDirection.BOTH)
        glucose = service(ClinicalCategory.BLOOD_GLUCOSE)
    }

    private fun service(category: ClinicalCategory) =
        object : HealthConnectClinicalService(context, prefs, client, category) {
            @Composable override fun ComposeSettings(activity: ComponentActivity) {}
        }.apply {
            openScaleDataService = provider
            viewModel().setSelectedUserId(1)
        }

    private fun number(identity: String, value: Float, unit: String) =
        OpenScaleMeasurementValue(identity, "", unit, false, value)

    private fun mixed(id: Int = 7, weight: Float = 70f, includePressure: Boolean = true) =
        OpenScaleMeasurement.fromValues(
            id, 1, Date.from(time), "",
            listOf(number("builtin.weight", weight, "kg"), number("builtin.blood_glucose", 100f, "mg/dL")) +
                if (includePressure) listOf(
                    number("builtin.systolic_pressure", 120f, "mm[Hg]"),
                    number("builtin.diastolic_pressure", 80f, "mm[Hg]")
                ) else emptyList(),
            "manual"
        )

    @Test
    fun permissionAndWritesAreIndependentAcrossCategories() = runTest {
        client.grantedPermissions = setOf(HealthPermission.getWritePermission(BloodGlucoseRecord::class))
        val reading = mixed()
        val denied = pressure.submit(pressure.pendingOp("insert", reading)) as SyncResult.Failure
        assertEquals(SyncResult.ErrorType.PERMISSION_DENIED, denied.errorType)
        assertTrue(glucose.submit(glucose.pendingOp("insert", reading)) is SyncResult.Success)
        assertTrue(client.written.single().single() is BloodGlucoseRecord)
        assertEquals(1, pressure.pendingRetryCount())
        assertEquals(0, glucose.pendingRetryCount())

        assertEquals(
            setOf(HealthPermission.getReadPermission(BloodPressureRecord::class),
                HealthPermission.getWritePermission(BloodPressureRecord::class)),
            pressure.requiredPermissions()
        )
        pressure.viewModel().setSyncDirection(SyncDirection.IMPORT)
        assertEquals(setOf(HealthPermission.getReadPermission(BloodPressureRecord::class)), pressure.requiredPermissions())
        assertEquals(setOf(HealthPermission.getWritePermission(BloodGlucoseRecord::class)), glucose.requiredPermissions())
        assertTrue(glucose.supportsInbound)
        glucose.viewModel().setSyncDirection(SyncDirection.BOTH)
        assertEquals(setOf(
            HealthPermission.getReadPermission(BloodGlucoseRecord::class),
            HealthPermission.getWritePermission(BloodGlucoseRecord::class)
        ), glucose.requiredPermissions())
    }

    @Test
    fun registeredGlucoseServiceExportsWithOnlyGlucosePermission() = runTest {
        val services = BackendRegistry.create(context, prefs)
        assertEquals(1, services.count { it is HealthConnectGlucoseService })
        assertEquals(1, services.count { it is HealthConnectPressureService })
        val service = HealthConnectGlucoseService(context, prefs, client).apply {
            openScaleDataService = provider
            viewModel().setSelectedUserId(1)
        }
        provider.put(mixed())
        client.grantedPermissions = setOf(HealthPermission.getWritePermission(BloodGlucoseRecord::class))

        service.init()
        assertTrue(service.viewModel().connectAvailable.value)
        assertTrue(service.viewModel().allPermissionsGranted.value)
        assertFalse(service.importEnabled())
        assertTrue(service.runFullSync() != null)
        assertTrue(client.written.single().single() is BloodGlucoseRecord)
    }

    @Test
    fun registeredGlucoseServiceDoesNotWriteWithoutPermission() = runTest {
        val service = HealthConnectGlucoseService(context, prefs, client).apply {
            openScaleDataService = provider
            viewModel().setSelectedUserId(1)
        }
        provider.put(mixed())
        client.grantedPermissions = emptySet()

        service.init()
        assertFalse(service.viewModel().allPermissionsGranted.value)
        assertTrue(service.runFullSync() == null)
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun registeredPressureUsesDirectionSpecificPermissionsAndOptionalHistory() = runTest {
        val service = HealthConnectPressureService(context, prefs, client).apply {
            openScaleDataService = provider
            viewModel().setSelectedUserId(1)
        }

        val read = HealthPermission.getReadPermission(BloodPressureRecord::class)
        val write = HealthPermission.getWritePermission(BloodPressureRecord::class)
        val history = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
        service.viewModel().setSyncDirection(SyncDirection.IMPORT)
        client.grantedPermissions = setOf(read)
        service.init()
        assertTrue(service.viewModel().allPermissionsGranted.value)
        assertEquals(setOf(read), service.requiredPermissions())
        assertEquals(setOf(read, history), service.permissionsToRequest())

        service.viewModel().setSyncDirection(SyncDirection.EXPORT)
        client.grantedPermissions = setOf(write)
        service.init()
        assertTrue(service.viewModel().allPermissionsGranted.value)
        assertEquals(setOf(write), service.permissionsToRequest())

        service.viewModel().setSyncDirection(SyncDirection.BOTH)
        service.init()
        assertFalse(service.viewModel().allPermissionsGranted.value)
        assertEquals(setOf(read, write, history), service.permissionsToRequest())
    }

    @Test
    fun pressureDefaultsToImportWithoutRequestingWritePermission() {
        val freshPrefs = context.getSharedPreferences("pressure_default_direction", Context.MODE_PRIVATE)
        freshPrefs.edit().clear().commit()
        val service = HealthConnectPressureService(context, freshPrefs, client)
        assertEquals(SyncDirection.IMPORT, service.viewModel().syncDirection.value)
        assertEquals(setOf(HealthPermission.getReadPermission(BloodPressureRecord::class)),
            service.requiredPermissions())
    }

    @Test
    fun registeredPressureFullSyncImportsAndExportsWithoutEchoingTheImport() = runTest {
        val service = HealthConnectPressureService(context, prefs, client).apply {
            openScaleDataService = provider
            viewModel().setSelectedUserId(1)
            viewModel().setSyncDirection(SyncDirection.BOTH)
        }
        client.grantedPermissions = setOf(
            HealthPermission.getReadPermission(BloodPressureRecord::class),
            HealthPermission.getWritePermission(BloodPressureRecord::class)
        )
        client.readsRejected = false
        client.stored += BloodPressureRecord(
            time, null, client.metadataFrom("foreign.app"),
            Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
        )
        provider.put(
            OpenScaleMeasurement.fromValues(
                7, 1, Date.from(time), "", listOf(number("builtin.weight", 70f, "kg")), "manual"
            ),
            mixed(id = 8).copy(date = Date.from(time.plusSeconds(60)))
        )
        service.init()

        assertTrue(service.runFullSync() != null)
        assertEquals(1, provider.inboundWrites.size)
        assertEquals(1, client.written.size)
        val exported = client.written.single().single() as BloodPressureRecord
        assertEquals("8_blood_pressure", exported.metadata.clientRecordId)
    }

    @Test
    fun importOnlyKeepsFailedExportsQueuedUntilExportIsEnabled() = runTest {
        val reading = mixed()
        provider.put(reading)
        client.grantedPermissions = emptySet()
        assertTrue(pressure.submit(pressure.pendingOp("insert", reading)) is SyncResult.Failure)
        assertEquals(1, pressure.pendingRetryCount())
        pressure.viewModel().setSyncDirection(SyncDirection.IMPORT)
        client.grantedPermissions = setOf(HealthPermission.getWritePermission(BloodPressureRecord::class))

        pressure.init()
        pressure.retryPending()
        assertEquals(1, pressure.pendingRetryCount())
        assertTrue(client.written.isEmpty())

        pressure.viewModel().setSyncDirection(SyncDirection.EXPORT)
        pressure.retryPending()
        assertEquals(0, pressure.pendingRetryCount())
        assertEquals(1, client.written.size)
    }

    @Test
    fun backgroundReadPermissionIsOptionalAndRequestedOnlyForEnabledPeriodicImport() = runTest {
        val service = HealthConnectPressureService(context, prefs, client).apply {
            openScaleDataService = provider
            viewModel().setSelectedUserId(1)
            viewModel().setSyncDirection(SyncDirection.IMPORT)
        }
        val read = HealthPermission.getReadPermission(BloodPressureRecord::class)
        val background = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        client.backgroundAvailable = true
        client.grantedPermissions = setOf(read)
        service.init()
        assertFalse(background in service.permissionsToRequest())

        prefs.edit().putBoolean(PeriodicSyncWorker.PREF_KEY, true).commit()
        service.init()
        assertTrue(background in service.permissionsToRequest())
        assertTrue(service.viewModel().allPermissionsGranted.value)

        service.viewModel().setSyncDirection(SyncDirection.EXPORT)
        service.init()
        assertFalse(background in service.permissionsToRequest())
    }

    @Test
    fun unrelatedChangesDoNotResendAndPartialCategoryDoesNotDelete() = runTest {
        client.grantedPermissions = setOf(HealthPermission.getWritePermission(BloodPressureRecord::class))
        val reading = mixed()
        assertTrue(pressure.submit(pressure.pendingOp("insert", reading)) is SyncResult.Success)
        assertTrue(pressure.submit(pressure.pendingOp("update", mixed(weight = 72f))) is SyncResult.Success)
        assertEquals(1, client.written.size)

        val partial = reading.copy(values = reading.values.filterNot { it.identity == "builtin.diastolic_pressure" })
        assertTrue(pressure.submit(pressure.pendingOp("update", partial)) is SyncResult.Failure)
        assertTrue(client.deletedClientIds.isEmpty())
    }

    @Test
    fun categoryDeletionAndClearUseOnlyOwnedCategoryRecordIds() = runTest {
        client.grantedPermissions = setOf(
            HealthPermission.getWritePermission(BloodPressureRecord::class),
            HealthPermission.getWritePermission(BloodGlucoseRecord::class)
        )
        val reading = mixed()
        provider.put(reading)
        pressure.submit(pressure.pendingOp("insert", reading))
        glucose.submit(glucose.pendingOp("insert", reading))
        val withoutPressure = mixed(includePressure = false)
        provider.put(withoutPressure)
        assertTrue(pressure.submit(pressure.pendingOp("update", withoutPressure)) is SyncResult.Success)
        assertEquals(listOf(BloodPressureRecord::class to listOf("7_blood_pressure")), client.deletedClientIds)

        assertTrue(glucose.submit(PendingOp("clear", userId = 1)) is SyncResult.Success)
        assertEquals(
            listOf(BloodPressureRecord::class to listOf("7_blood_pressure"),
                BloodGlucoseRecord::class to listOf("7_blood_glucose")),
            client.deletedClientIds
        )
    }

    @Test
    fun failedClearRemainsRetryableAfterServiceRecreation() = runTest {
        val glucoseWrite = HealthPermission.getWritePermission(BloodGlucoseRecord::class)
        client.grantedPermissions = setOf(glucoseWrite)
        glucose.submit(glucose.pendingOp("insert", mixed(id = 7)))
        glucose.submit(glucose.pendingOp("insert", mixed(id = 8)))
        provider.emptyUsers += 1
        client.grantedPermissions = emptySet()

        assertTrue(glucose.submit(PendingOp("clear", userId = 1)) is SyncResult.Failure)
        assertEquals(2, glucose.pendingRetryCount())
        assertTrue(client.deletedClientIds.isEmpty())

        client.grantedPermissions = setOf(glucoseWrite)
        val recreated = service(ClinicalCategory.BLOOD_GLUCOSE)
        recreated.retryPending()
        assertEquals(0, recreated.pendingRetryCount())
        assertEquals(
            setOf(BloodGlucoseRecord::class to listOf("7_blood_glucose"),
                BloodGlucoseRecord::class to listOf("8_blood_glucose")),
            client.deletedClientIds.toSet()
        )
    }

    @Test
    fun pressureImportNeedsReadPermissionButNotWritePermission() = runTest {
        pressure.viewModel().setSyncDirection(SyncDirection.IMPORT)
        val denied = pressure.runInbound(1) as SyncResult.Failure
        assertEquals(SyncResult.ErrorType.PERMISSION_DENIED, denied.errorType)

        client.readsRejected = false
        client.grantedPermissions = setOf(HealthPermission.getReadPermission(BloodPressureRecord::class))
        client.stored += BloodPressureRecord(
            time, null, client.metadataFrom("foreign.app"),
            Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
        )
        assertTrue(pressure.runInbound(1) is SyncResult.Success)
        assertEquals(1, provider.inboundWrites.size)
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun pressureImportCollapsesDuplicateHealthConnectTimes() = runTest {
        pressure.viewModel().setSyncDirection(SyncDirection.IMPORT)
        client.readsRejected = false
        client.grantedPermissions = setOf(HealthPermission.getReadPermission(BloodPressureRecord::class))
        client.stored += listOf(
            BloodPressureRecord(
                time, null, client.metadataFrom("first.app"),
                Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
            ),
            BloodPressureRecord(
                time, null, client.metadataFrom("second.app"),
                Pressure.millimetersOfMercury(130.0), Pressure.millimetersOfMercury(90.0)
            )
        )

        assertTrue(pressure.runInbound(1) is SyncResult.Success)
        assertEquals(1, provider.inboundWrites.size)
        val saved = provider.measurements.values.single()
        assertEquals(120f, saved.values.single { it.identity == "builtin.systolic_pressure" }.value)
        assertEquals(80f, saved.values.single { it.identity == "builtin.diastolic_pressure" }.value)
    }

    @Test
    fun glucoseImportStoresReadingAndMealContext() = runTest {
        glucose.viewModel().setSyncDirection(SyncDirection.IMPORT)
        client.readsRejected = false
        client.grantedPermissions = setOf(HealthPermission.getReadPermission(BloodGlucoseRecord::class))
        client.stored += BloodGlucoseRecord(
            time = time,
            zoneOffset = null,
            metadata = client.metadataFrom("foreign.app"),
            level = BloodGlucose.milligramsPerDeciliter(105.0),
            relationToMeal = BloodGlucoseRecord.RELATION_TO_MEAL_AFTER_MEAL
        )

        assertTrue(glucose.runInbound(1) is SyncResult.Success)
        val saved = provider.measurements.values.single()
        assertEquals(105f, saved.values.single { it.identity == "builtin.blood_glucose" }.value)
        assertEquals("after_meal", saved.values.single { it.identity == "builtin.glucose_meal_context" }.text)
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun pressureImportDoesNotEchoWhenUnrelatedWeightChanges() = runTest {
        client.readsRejected = false
        client.grantedPermissions = setOf(
            HealthPermission.getReadPermission(BloodPressureRecord::class),
            HealthPermission.getWritePermission(BloodPressureRecord::class)
        )
        client.stored += BloodPressureRecord(
            time, null, client.metadataFrom("foreign.app"),
            Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
        )
        val weightOnly = OpenScaleMeasurement.fromValues(
            7, 1, Date.from(time), "", listOf(number("builtin.weight", 70f, "kg")), "manual"
        )
        provider.put(weightOnly)

        assertTrue(pressure.runInbound(1) is SyncResult.Success)
        val imported = provider.measurements.getValue(7)
        provider.put(OpenScaleMeasurement.fromValues(
            7, 1, imported.date, "", imported.values.filterNot { it.isBuiltin("WEIGHT") } +
                number("builtin.weight", 72f, "kg"), imported.source
        ))
        assertTrue(pressure.reconcileFromProvider() is SyncResult.Success)
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun pressureMergedIntoManualMeasurementDoesNotEchoAfterSyncDataIsCleared() = runTest {
        client.readsRejected = false
        client.grantedPermissions = setOf(
            HealthPermission.getReadPermission(BloodPressureRecord::class),
            HealthPermission.getWritePermission(BloodPressureRecord::class)
        )
        client.stored += BloodPressureRecord(
            time, null, client.metadataFrom("foreign.app"),
            Pressure.millimetersOfMercury(120.0), Pressure.millimetersOfMercury(80.0)
        )
        provider.put(OpenScaleMeasurement.fromValues(
            7, 1, Date.from(time), "", listOf(number("builtin.weight", 70f, "kg")), "manual"
        ))
        assertTrue(pressure.runInbound(1) is SyncResult.Success)
        val saved = provider.measurements.getValue(7)
        assertEquals("manual", saved.source)
        assertTrue(saved.values.filter { it.identity.contains("pressure") }.all {
            it.source?.startsWith("provider:${context.packageName}/Health Connect Blood Pressure") == true &&
                it.source?.endsWith("(foreign.app)") == true
        })

        context.getSharedPreferences("inbound_origin_Health Connect Blood Pressure", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val recreated = service(ClinicalCategory.BLOOD_PRESSURE)
        assertTrue(recreated.reconcileFromProvider() is SyncResult.Success)
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun pressureSyncRejectsProvidersWithoutDurableFieldOrigins() = runTest {
        provider.providerApiVersion = 6
        client.grantedPermissions = setOf(
            HealthPermission.getReadPermission(BloodPressureRecord::class),
            HealthPermission.getWritePermission(BloodPressureRecord::class)
        )
        val reading = mixed()
        provider.put(reading)
        assertTrue(pressure.runInbound(1) is SyncResult.Failure)
        assertTrue(pressure.submit(pressure.pendingOp("insert", reading)) is SyncResult.Failure)
        assertTrue(provider.inboundWrites.isEmpty())
        assertTrue(client.written.isEmpty())
    }

    @Test
    fun editedImportedPressureCanExportAfterSyncDataIsCleared() = runTest {
        client.grantedPermissions = setOf(HealthPermission.getWritePermission(BloodPressureRecord::class))
        val edited = mixed().copy(source = "provider:${context.packageName}/Health Connect Blood Pressure")
        provider.put(edited)

        assertTrue(pressure.reconcileFromProvider() is SyncResult.Success)
        assertTrue(client.written.single().single() is BloodPressureRecord)
    }
}
