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
package com.health.openscale.sync.core.service

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.datatypes.OpenScaleUser
import com.health.openscale.sync.core.model.SyncDirection
import com.health.openscale.sync.core.provider.CapturingMeasurementProvider
import com.health.openscale.sync.core.provider.OpenScaleDataProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.Date

/**
 * Exercises the reliability core of [ServiceInterface] (real-time dispatch incl. moves, the export
 * ledger, the retry queue, reconcile diffing, and the bulk operators) through a programmable
 * [FakeBackend]. Robolectric supplies a real Context/SharedPreferences for the ledger + queue;
 * SDK 34 sidesteps Robolectric's lag behind compileSdk 36.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ServiceInterfaceTest {

    private lateinit var ctx: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var backend: FakeBackend
    private lateinit var openScale: FakeDataProvider

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        prefs = ctx.getSharedPreferences("test_settings", Context.MODE_PRIVATE)
        // Start every test with an empty ledger + outstanding set for the "Fake" backend.
        ctx.getSharedPreferences("export_ledger_Fake", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("retry_queue_Fake", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("inbound_origin_Fake", Context.MODE_PRIVATE).edit().clear().commit()
        backend = FakeBackend(ctx, prefs)
        // The drain re-derives outstanding ids from openScale, so the provider is part of the setup.
        openScale = FakeDataProvider(ctx, prefs)
        backend.openScaleDataService = openScale
    }

    // Build like the real pipeline: the generic value set is the source of truth (weight is derived),
    // so it round-trips through PendingOp.toMeasurement() and the content hash stays stable.
    private fun m(id: Int, timeMs: Long, weight: Float = 80f, user: Int = 1) =
        OpenScaleMeasurement.fromValues(
            id, user, Date(timeMs), "",
            listOf(OpenScaleMeasurementValue("builtin.weight", "Weight", "kg", false, weight))
        )

    /** A row openScale can hold but no backend can send: a value set with no `builtin.weight`, so
     *  [OpenScaleMeasurement.fromValues] derives weight 0f. */
    private fun mNoWeight(id: Int, timeMs: Long, user: Int = 1) =
        OpenScaleMeasurement.fromValues(
            id, user, Date(timeMs), "",
            listOf(OpenScaleMeasurementValue("builtin.blood_glucose", "Blood glucose", "mg/dL", false, 100f))
        )

    private fun mPressure(id: Int, timeMs: Long) =
        OpenScaleMeasurement.fromValues(
            id, 1, Date(timeMs), "",
            listOf(
                OpenScaleMeasurementValue("builtin.systolic_pressure", "Systolic", "mm[Hg]", false, 120f),
                OpenScaleMeasurementValue("builtin.diastolic_pressure", "Diastolic", "mm[Hg]", false, 80f),
            )
        )

    private fun mGlucose(id: Int, timeMs: Long, glucose: Float? = 100f) =
        OpenScaleMeasurement.fromValues(
            id, 1, Date(timeMs), "",
            listOf(
                OpenScaleMeasurementValue("builtin.weight", "Weight", "kg", false, 80f),
                OpenScaleMeasurementValue("builtin.blood_glucose", "Glucose", "mg/dL", false, glucose)
            )
        )

    private fun FakeBackend.useGlucoseCategory() {
        categoryAbsent = { measurement -> measurement.values.none { it.isBuiltin("BLOOD_GLUCOSE") } }
    }

    @Test
    fun successfulExportPersistsStableRemoteRecordIds() = runTest {
        backend.recordIds = { setOf("${it.id}_weight", "${it.id}_fat") }
        val measurement = m(7, 1000)

        assertTrue(backend.submit(backend.pendingOp("insert", measurement)) is SyncResult.Success)
        assertEquals(setOf("7_weight", "7_fat"), backend.persistedOutboundRecordIds(7))
    }

    @Test
    fun bodyDailyEndpointDoesNotSelectLaterWeightlessRecord() = runTest {
        val body = m(1, 1000)
        openScale.put(body, mNoWeight(2, 3000))

        assertEquals(body.id, backend.bodyDayValue(body).id)
        assertTrue(backend.bodyDayValue(body).hasValidWeight())
    }

    @Test
    fun categoryAbsenceDeletesOnlyPreviouslyExportedCategoryInBothPaths() = runTest {
        backend.useGlucoseCategory()
        openScale.providerApiVersion = 6
        backend.submit(backend.pendingOp("insert", mGlucose(7, 1000)))
        backend.submit(backend.pendingOp("insert", mGlucose(8, 2000)))
        openScale.put(m(7, 1000), m(8, 2000), m(9, 3000))
        backend.wire.clear()

        assertTrue(backend.submit(backend.pendingOp("update", m(7, 1000))) is SyncResult.Success)
        val result = backend.reconcile(listOf(m(7, 1000), m(8, 2000), m(9, 3000)))

        assertEquals(listOf("delete@1000/u1", "delete@2000/u1"), backend.wire)
        assertEquals(listOf(7, 8), backend.deletedMeasurementIds)
        assertEquals(1, (result as SyncResult.Success).data.deleted)
        assertTrue(openScale.measurements.values.all { it.hasValidWeight() })
    }

    @Test
    fun categoryAbsenceRequiresCompleteSnapshotCapabilityAndKeepsRetry() = runTest {
        backend.useGlucoseCategory()
        backend.submit(backend.pendingOp("insert", mGlucose(7, 1000)))
        openScale.put(m(7, 1000))
        backend.wire.clear()

        for (version in listOf(5, null)) {
            openScale.providerApiVersion = version
            assertTrue(backend.submit(backend.pendingOp("update", m(7, 1000))) is SyncResult.Failure)
            assertTrue(backend.wire.isEmpty())
            assertEquals(1, backend.pendingRetryCount())
        }
        openScale.providerApiVersion = 6
        backend.retryPending()
        assertEquals(listOf("delete@1000/u1"), backend.wire)
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun categoryDeleteFailureSurvivesRestartAndRechecksRestoredValues() = runTest {
        backend.useGlucoseCategory()
        openScale.providerApiVersion = 6
        backend.submit(backend.pendingOp("insert", mGlucose(7, 1000)))
        openScale.put(m(7, 1000))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("update", m(7, 1000)))
        assertEquals(1, backend.pendingRetryCount())

        openScale.put(mGlucose(7, 1000, 110f))
        val restarted = FakeBackend(ctx, prefs).apply {
            useGlucoseCategory()
            openScaleDataService = openScale
        }
        restarted.retryPending()
        assertEquals(listOf("update#7@1000"), restarted.wire)
        assertEquals(0, restarted.pendingRetryCount())
    }

    @Test
    fun categoryDeleteRetriesAfterRestartWithoutAffectingOtherBackend() = runTest {
        backend.useGlucoseCategory()
        openScale.providerApiVersion = 6
        val weightBackend = FakeBackend(ctx, prefs, name = "WeightCategory").apply {
            openScaleDataService = openScale
        }
        ctx.getSharedPreferences("export_ledger_WeightCategory", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("retry_queue_WeightCategory", Context.MODE_PRIVATE).edit().clear().commit()
        backend.submit(backend.pendingOp("insert", mGlucose(7, 1000)))
        weightBackend.submit(weightBackend.pendingOp("insert", mGlucose(7, 1000)))
        openScale.put(m(7, 1000))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("update", m(7, 1000)))
        assertEquals(1, backend.pendingRetryCount())

        val restarted = FakeBackend(ctx, prefs).apply {
            useGlucoseCategory()
            openScaleDataService = openScale
        }
        openScale.readFails = true
        restarted.retryPending()
        assertTrue(restarted.wire.isEmpty())
        assertEquals(1, restarted.pendingRetryCount())
        openScale.readFails = false
        restarted.retryPending()
        assertEquals(listOf("delete@1000/u1"), restarted.wire)
        assertEquals(0, restarted.pendingRetryCount())

        weightBackend.wire.clear()
        weightBackend.reconcile(listOf(m(7, 1000)))
        assertTrue(weightBackend.deletedMeasurementIds.isEmpty())
        assertEquals(listOf("update#7@1000"), weightBackend.wire)
    }

    @Test
    fun categoryRemovalAfterPartiallyCompletedMoveDoesNotDeleteTwice() = runTest {
        backend.useGlucoseCategory()
        openScale.providerApiVersion = 6
        backend.submit(backend.pendingOp("insert", mGlucose(7, 1000)))
        backend.scripted.addLast(SyncResult.Success(Unit))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("update", mGlucose(7, 2000)))
        openScale.put(m(7, 2000))
        backend.wire.clear()

        val result = backend.reconcile(listOf(m(7, 2000))) as SyncResult.Success
        assertTrue(backend.wire.isEmpty())
        assertEquals(0, result.data.deleted)
        assertEquals(1, result.data.unchanged)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun categoryDeleteAndUpdateAreSerializedAcrossBackendInstances() = runTest {
        backend.useGlucoseCategory()
        openScale.providerApiVersion = 6
        backend.submit(backend.pendingOp("insert", mGlucose(7, 1000)))
        openScale.put(m(7, 1000))
        val deleteEntered = CompletableDeferred<Unit>()
        val finishDelete = CompletableDeferred<Unit>()
        backend.beforeDelete = { deleteEntered.complete(Unit); finishDelete.await() }
        val other = FakeBackend(ctx, prefs).apply {
            useGlucoseCategory()
            openScaleDataService = openScale
        }

        val deletion = async { backend.submit(backend.pendingOp("update", m(7, 1000))) }
        deleteEntered.await()
        openScale.put(mGlucose(7, 1000, 110f))
        val update = async { other.submit(other.pendingOp("update", mGlucose(7, 1000, 110f))) }
        runCurrent()
        assertTrue(other.wire.isEmpty())
        finishDelete.complete(Unit)
        assertTrue(deletion.await() is SyncResult.Success)
        assertTrue(update.await() is SyncResult.Success)
        assertEquals(listOf("update#7@1000"), other.wire)
        assertEquals(1, (other.reconcile(listOf(mGlucose(7, 1000, 110f))) as SyncResult.Success).data.unchanged)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun failedConcurrentSubmissionsKeepBothRetryEntries() = runTest {
        val other = FakeBackend(ctx, prefs)
        val writeEntered = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        backend.beforeWrite = { writeEntered.complete(Unit); finishWrite.await() }
        backend.failAll = true
        other.failAll = true
        val first = async { backend.submit(backend.pendingOp("insert", m(7, 1000))) }
        writeEntered.await()
        val second = async { other.submit(other.pendingOp("insert", m(8, 2000))) }
        runCurrent()
        assertTrue(other.wire.isEmpty())
        finishWrite.complete(Unit)
        assertTrue(first.await() is SyncResult.Failure)
        assertTrue(second.await() is SyncResult.Failure)
        assertEquals(2, backend.pendingRetryCount())
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun retryCompletionDoesNotForgetANewerFailedUpdate() = runTest {
        openScale.put(m(7, 1000))
        backend.failAll = true
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        backend.failAll = false
        val retryEntered = CompletableDeferred<Unit>()
        val finishRetry = CompletableDeferred<Unit>()
        backend.beforeWrite = { retryEntered.complete(Unit); finishRetry.await() }
        val other = FakeBackend(ctx, prefs).apply { failAll = true }

        val retry = async { backend.retryPending() }
        retryEntered.await()
        val update = async { other.submit(other.pendingOp("update", m(7, 1000, 81f))) }
        runCurrent()
        assertTrue(other.wire.isEmpty())
        finishRetry.complete(Unit)
        retry.await()
        assertTrue(update.await() is SyncResult.Failure)
        assertEquals(1, other.pendingRetryCount())
    }

    @Test
    fun differentBackendsCanStillSyncIndependently() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        backend.beforeWrite = { entered.complete(Unit); release.await() }
        val other = FakeBackend(ctx, prefs, name = "Independent")
        val first = async { backend.submit(backend.pendingOp("insert", m(7, 1000))) }
        entered.await()
        val second = async { other.submit(other.pendingOp("insert", m(8, 2000))) }
        assertTrue(second.await() is SyncResult.Success)
        release.complete(Unit)
        assertTrue(first.await() is SyncResult.Success)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun reconcileRejectsSnapshotWhenConcurrentExportChangesLedger() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        backend.beforeWrite = { entered.complete(Unit); release.await() }
        val other = FakeBackend(ctx, prefs)
        val insert = async { backend.submit(backend.pendingOp("insert", m(7, 1000))) }
        entered.await()
        val reconcile = async { other.reconcile(emptyList()) }
        runCurrent()
        release.complete(Unit)
        assertTrue(insert.await() is SyncResult.Success)
        assertTrue(reconcile.await() is SyncResult.Failure)
        assertTrue(other.wire.isEmpty())
        assertEquals(1, (other.reconcile(listOf(m(7, 1000))) as SyncResult.Success).data.unchanged)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun providerReconcileReadsAfterAnInFlightExportCompletes() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        backend.beforeWrite = { entered.complete(Unit); release.await() }
        val other = FakeBackend(ctx, prefs).apply {
            openScaleDataService = openScale
            viewModel().setSelectedUserId(1)
        }
        val insert = async { backend.submit(backend.pendingOp("insert", m(7, 1000))) }
        entered.await()
        val reconcile = async { other.reconcileFromProvider() }
        runCurrent()
        openScale.put(m(7, 1000))
        release.complete(Unit)
        assertTrue(insert.await() is SyncResult.Success)
        assertEquals(1, (reconcile.await() as SyncResult.Success).data.unchanged)
        assertTrue(other.wire.isEmpty())
    }

    @Test
    fun providerReconcileRejectsReadFailureWithoutDeleting() = runTest {
        backend.viewModel().setSelectedUserId(1)
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        openScale.readFails = true
        backend.wire.clear()

        assertTrue(backend.reconcileFromProvider() is SyncResult.Failure)
        assertTrue(backend.wire.isEmpty())
        assertTrue(backend.deletedMeasurementIds.isEmpty())
    }

    @Test
    fun providerReconcileRespectsSingleAndMultiUserScope() = runTest {
        openScale.put(m(7, 1000, user = 1), m(8, 2000, user = 2))
        backend.viewModel().setSelectedUserId(1)
        assertTrue(backend.reconcileFromProvider() is SyncResult.Success)
        assertEquals(listOf("insert#7@1000"), backend.wire)

        val multi = FakeBackend(ctx, prefs, name = "MultiUserSnapshot", multiUser = true).apply {
            openScaleDataService = openScale
        }
        ctx.getSharedPreferences("export_ledger_MultiUserSnapshot", Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue(multi.reconcileFromProvider() is SyncResult.Success)
        assertEquals(listOf("insert#7@1000", "insert#8@2000"), multi.wire)
    }

    @Test
    fun providerReconcileDoesNotDeleteOtherUsersWhenSelectionChanges() = runTest {
        openScale.put(m(7, 1000, user = 1), m(8, 2000, user = 2))
        backend.viewModel().setSelectedUserId(1)
        backend.reconcileFromProvider()
        backend.wire.clear()

        backend.viewModel().setSelectedUserId(2)
        assertTrue(backend.reconcileFromProvider() is SyncResult.Success)
        assertEquals(listOf("insert#8@2000"), backend.wire)
        assertTrue(backend.deletedMeasurementIds.isEmpty())
    }

    @Test
    fun providerReconcileDistinguishesMissingSelectedUserFromEmptyHistory() = runTest {
        backend.viewModel().setSelectedUserId(1)
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        backend.wire.clear()
        assertTrue(backend.reconcileFromProvider() is SyncResult.Failure)
        assertTrue(backend.wire.isEmpty())

        openScale.emptyUsers += 1
        assertTrue(backend.reconcileFromProvider() is SyncResult.Success)
        assertEquals(listOf("delete@1000/u1"), backend.wire)
    }

    @Test
    fun providerReconcileAbortsAllUsersWhenAnySnapshotFails() = runTest {
        val multi = FakeBackend(ctx, prefs, name = "PartialSnapshot", multiUser = true).apply {
            openScaleDataService = object : OpenScaleDataProvider(ctx, prefs) {
                override fun getUsers() = listOf(OpenScaleUser(1, "Alice"), OpenScaleUser(2, "Bob"))
                override fun getMeasurements(openScaleUser: OpenScaleUser): List<OpenScaleMeasurement> =
                    if (openScaleUser.id == 1) listOf(m(7, 1000))
                    else throw IllegalStateException("snapshot unavailable")
            }
        }
        ctx.getSharedPreferences("export_ledger_PartialSnapshot", Context.MODE_PRIVATE).edit().clear().commit()
        multi.submit(multi.pendingOp("insert", m(7, 1000)))
        multi.submit(multi.pendingOp("insert", m(8, 2000, user = 2)))
        multi.wire.clear()

        assertTrue(multi.reconcileFromProvider() is SyncResult.Failure)
        assertTrue(multi.wire.isEmpty())
        assertTrue(multi.deletedMeasurementIds.isEmpty())
    }

    @Test
    fun staleCategoryAbsenceAndInvalidPresentValueNeverDelete() = runTest {
        backend.useGlucoseCategory()
        openScale.providerApiVersion = 6
        backend.submit(backend.pendingOp("insert", mGlucose(7, 1000)))
        openScale.put(mGlucose(7, 1000))
        backend.wire.clear()
        assertTrue(backend.submit(backend.pendingOp("update", m(7, 1000))) is SyncResult.Success)
        assertTrue(backend.wire.isEmpty())

        backend.invalidIds += 7
        openScale.put(mGlucose(7, 1000, null))
        assertTrue(backend.submit(backend.pendingOp("update", mGlucose(7, 1000, null))) is SyncResult.Failure)
        assertTrue(backend.deletedMeasurementIds.isEmpty())
    }

    @Test
    fun weightlessInboundPropagatesCancellationDuringProviderVersionCheck() = runTest {
        val b = inboundBackend()
        openScale.cancelApiVersionCheck = true
        b.inboundReadings += InboundMeasurement(
            timeMs = 1000, weightKg = null,
            valuesJson = """[{"identity":"builtin.blood_glucose","value":100}]"""
        )

        try {
            b.runInbound(1)
            org.junit.Assert.fail("Expected cancellation")
        } catch (e: CancellationException) {
            assertEquals("provider check cancelled", e.message)
        }
    }

    // --- Real-time dispatch ---------------------------------------------------------------

    @Test
    fun insert_callsBackend_andRecordsLedger() = runTest {
        val r = backend.submit(backend.pendingOp("insert", m(7, 1000)))
        assertTrue(r is SyncResult.Success)
        assertEquals(listOf("insert#7@1000"), backend.wire)

        // The ledger now knows id 7 → a reconcile of the same state is a no-op.
        backend.wire.clear()
        assertTrue(backend.reconcile(listOf(m(7, 1000))) is SyncResult.Success)
        assertEquals(emptyList<String>(), backend.wire)
    }

    @Test
    fun update_sameTimestamp_isPlainUpdate() = runTest {
        backend.submit(backend.pendingOp("insert", m(7, 1000, weight = 80f)))
        backend.wire.clear()
        backend.submit(backend.pendingOp("update", m(7, 1000, weight = 81f)))
        assertEquals(listOf("update#7@1000"), backend.wire)
    }

    @Test
    fun update_changedTimestamp_isMove_deleteOldThenInsertNew() = runTest {
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        backend.wire.clear()
        backend.submit(backend.pendingOp("update", m(7, 2000)))   // same id, new time
        assertEquals(listOf("delete@1000/u1", "insert#7@2000"), backend.wire)
        assertEquals(listOf(7), backend.deletedMeasurementIds)

        // After the move the ledger sits at the new time → editing the value there is a plain update.
        backend.wire.clear()
        backend.submit(backend.pendingOp("update", m(7, 2000, weight = 90f)))
        assertEquals(listOf("update#7@2000"), backend.wire)
    }

    @Test
    fun delete_forgetsLedgerEntry() = runTest {
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        backend.submit(PendingOp("delete", id = 7, userId = 1, dateMs = 1000))
        assertEquals(listOf(7), backend.deletedMeasurementIds)
        backend.wire.clear()
        // id 7 is gone from the ledger → reconciling against an empty openScale issues no delete.
        assertTrue(backend.reconcile(emptyList()) is SyncResult.Success)
        assertEquals(emptyList<String>(), backend.wire)
    }

    // --- Retry queue ----------------------------------------------------------------------

    @Test
    fun failedOp_isQueued_andReplayedOnInit() = runTest {
        openScale.put(m(7, 1000))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "boom"))
        val r = backend.submit(backend.pendingOp("insert", m(7, 1000)))
        assertTrue(r is SyncResult.Failure)
        assertEquals(1, backend.pendingRetryCount())

        backend.wire.clear()
        backend.init()   // connect + drain → replays the insert (now succeeds)
        assertEquals(listOf("connect", "insert#7@1000"), backend.wire)
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun drain_replaysCurrentValues_notTheSnapshotOfTheFailedOp() = runTest {
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))

        // The user corrects the measurement in openScale before the replay gets its chance.
        openScale.put(m(7, 2000, weight = 77f))

        backend.wire.clear()
        backend.retryPending()
        assertEquals(listOf("insert#7@2000"), backend.wire)
        assertEquals(0, backend.pendingRetryCount())

        // And the ledger holds the corrected state, so a reconcile over it is a no-op.
        val r = backend.reconcile(listOf(m(7, 2000, weight = 77f)))
        assertEquals(1, (r as SyncResult.Success).data.unchanged)
    }

    @Test
    fun drain_pushesADelete_whenTheMeasurementIsGoneFromOpenScale() = runTest {
        openScale.put(m(7, 1000))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))       // exported → in the ledger
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("update", m(7, 1000)))       // fails → outstanding

        openScale.measurements.remove(7)                              // deleted in openScale meanwhile

        backend.wire.clear()
        backend.retryPending()
        // The stale op would have resurrected it; re-deriving turns it into the delete that never
        // made it out.
        assertEquals(listOf("delete@1000/u1"), backend.wire)
        assertEquals(listOf(7), backend.deletedMeasurementIds)
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun drain_dropsWhatNeitherOpenScaleNorTheLedgerKnows() = runTest {
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))       // never exported, then removed

        backend.wire.clear()
        backend.retryPending()
        assertEquals(emptyList<String>(), backend.wire)
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun drain_isolatesAPermanentlyFailingMeasurement() = runTest {
        openScale.put(m(1, 1000), m(2, 2000))
        backend.failAll = true
        backend.submit(backend.pendingOp("insert", m(1, 1000)))
        backend.submit(backend.pendingOp("insert", m(2, 2000)))
        assertEquals(2, backend.pendingRetryCount())

        // id 1 keeps failing, id 2 would work — the old drain stopped at the head and never tried it.
        backend.failAll = false
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.wire.clear()
        backend.retryPending()

        assertEquals(listOf("insert#1@1000", "insert#2@2000"), backend.wire)
        assertEquals(1, backend.pendingRetryCount())
    }

    @Test
    fun drain_givesUpAfterConsecutiveFailures_andKeepsEverythingOutstanding() = runTest {
        val all = (1..5).map { m(it, it * 1000L) }
        all.forEach { openScale.put(it) }
        backend.failAll = true
        backend.reconcile(all)
        assertEquals(5, backend.pendingRetryCount())

        backend.wire.clear()
        backend.retryPending()

        // Three failures in a row read as "backend down": stop, waste no more battery, lose nothing.
        assertEquals(3, backend.wire.size)
        assertEquals(5, backend.pendingRetryCount())
    }

    @Test
    fun outstandingSet_countsMeasurements_notRetries() = runTest {
        openScale.put(m(7, 1000))
        backend.failAll = true
        repeat(5) { backend.submit(backend.pendingOp("update", m(7, 1000))) }

        // The old per-op queue grew by one entry per attempt and reported "5 measurements pending".
        assertEquals(1, backend.pendingRetryCount())
    }

    @Test
    fun drain_keepsTheSetWhenOpenScaleCannotBeRead() = runTest {
        openScale.put(m(7, 1000))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))

        openScale.readFails = true
        backend.wire.clear()
        backend.retryPending()

        assertEquals(emptyList<String>(), backend.wire)
        assertEquals(1, backend.pendingRetryCount())
    }

    @Test
    fun drain_rejectsCorruptProviderSnapshotWithoutDeletingExportedRecord() = runTest {
        val receiver = Robolectric.buildContentProvider(CapturingMeasurementProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal("com.health.openscale.provider", receiver)
        backend.openScaleDataService = object : OpenScaleDataProvider(ctx, prefs, "com.health.openscale") {
            override fun getUsers() = listOf(OpenScaleUser(1, "Alice"))
        }
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("update", m(7, 1000)))

        receiver.rows = listOf(arrayOf(7, 1000L, "[{}]"))
        backend.wire.clear()
        backend.retryPending()
        assertTrue(backend.wire.isEmpty())
        assertEquals(1, backend.pendingRetryCount())

        receiver.rows = listOf(arrayOf(7, 1000L, """[{"identity":"builtin.weight","value":80}]"""))
        backend.retryPending()
        assertEquals(listOf("update#7@1000"), backend.wire)
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun legacyQueue_isUpgradedToTheOutstandingSet() = runTest {
        // A backlog written by an older version: two ops for the same measurement plus one for
        // another. The old drain could never work these off once one of them failed permanently.
        ctx.getSharedPreferences("retry_queue_Fake", Context.MODE_PRIVATE).edit().putString(
            "queue",
            """[{"type":"insert","id":7,"userId":1,"dateMs":1000,"username":"","values":[]},
                {"type":"update","id":7,"userId":1,"dateMs":1000,"username":"","values":[]},
                {"type":"insert","id":8,"userId":1,"dateMs":2000,"username":"","values":[]}]"""
        ).commit()

        assertEquals(2, backend.pendingRetryCount())

        openScale.put(m(7, 1000), m(8, 2000))
        backend.wire.clear()
        backend.retryPending()
        assertEquals(listOf("insert#7@1000", "insert#8@2000"), backend.wire)
        assertEquals(0, backend.pendingRetryCount())
    }

    // --- Reconcile ------------------------------------------------------------------------

    @Test
    fun reconcile_classifiesInsertUpdateMove_andSkipsUnchanged() = runTest {
        backend.reconcile(listOf(m(1, 1000), m(2, 2000), m(3, 3000)))   // seed ledger
        backend.wire.clear()

        // 1 unchanged · 2 value-changed (update) · 3 time-changed (move) · 4 new (insert)
        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000, weight = 99f), m(3, 3500), m(4, 4000)))
        assertTrue(r is SyncResult.Success)

        assertTrue(backend.wire.contains("update#2@2000"))
        assertTrue(backend.wire.contains("delete@3000/u1"))   // move: old time removed
        assertTrue(backend.wire.contains("insert#3@3500"))    // move: new time inserted
        assertTrue(backend.wire.contains("insert#4@4000"))
        assertFalse(backend.wire.any { it.contains("#1") })   // 1 untouched
    }

    @Test
    fun reconcile_deletesIdsGoneFromOpenScale() = runTest {
        backend.reconcile(listOf(m(1, 1000), m(2, 2000)))
        backend.wire.clear()
        backend.reconcile(listOf(m(1, 1000)))                 // id 2 removed in openScale
        assertEquals(listOf("delete@2000/u1"), backend.wire)
    }

    @Test
    fun reconcile_isIdempotent() = runTest {
        val state = listOf(m(1, 1000), m(2, 2000))
        backend.reconcile(state)
        backend.wire.clear()
        backend.reconcile(state)
        assertEquals(emptyList<String>(), backend.wire)
    }

    /** The issue-32 case: the receiver lost data, so the manual (forced) sync must re-push even
     *  though the ledger considers everything up to date — as updates, not duplicate inserts. */
    @Test
    fun reconcile_force_rePushesLedgerKnownMeasurements_asUpdates() = runTest {
        val state = listOf(m(1, 1000), m(2, 2000))
        backend.reconcile(state)
        backend.wire.clear()

        val r = backend.reconcile(state, force = true)
        assertTrue(r is SyncResult.Success)
        assertEquals(listOf("update#1@1000", "update#2@2000"), backend.wire)
    }

    // --- Reconcile statistics -------------------------------------------------------------

    @Test
    fun reconcileStats_countAcknowledgedOpsOnly() = runTest {
        backend.reconcile(listOf(m(1, 1000), m(2, 2000), m(3, 3000)))   // seed ledger

        // 1 unchanged · 2 value-changed (update) · 3 time-changed (move) · 4 new (insert)
        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000, weight = 99f), m(3, 3500), m(4, 4000)))
        assertTrue(r is SyncResult.Success)
        val stats = (r as SyncResult.Success).data
        assertEquals(1, stats.inserted)
        assertEquals(1, stats.updated)
        assertEquals(1, stats.moved)
        assertEquals(1, stats.unchanged)
        assertEquals(3, stats.sent)                 // unchanged is NOT part of sent
    }

    @Test
    fun reconcileStats_noOpRunSendsNothing() = runTest {
        val state = listOf(m(1, 1000), m(2, 2000))
        backend.reconcile(state)
        val r = backend.reconcile(state)
        assertEquals(0, (r as SyncResult.Success).data.sent)
        assertEquals(2, r.data.unchanged)
    }

    @Test
    fun reconcileStats_countsDeletes() = runTest {
        backend.reconcile(listOf(m(1, 1000), m(2, 2000)))
        val r = backend.reconcile(listOf(m(1, 1000)))       // id 2 removed in openScale
        assertEquals(1, (r as SyncResult.Success).data.deleted)
        assertEquals(1, r.data.sent)
    }

    /** A failed op must not be counted as sent — the ledger doesn't record it either. */
    @Test
    fun reconcileStats_partialBulkFailure_countsOnlyApplied() = runTest {
        backend.batch = true
        backend.batchSucceed = { ms -> ms.filter { it.id != 2 } }   // id 2 fails in the batch

        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000), m(3, 3000)))
        assertTrue(r is SyncResult.Failure)                 // failure still wins the return value
        assertEquals(1, backend.pendingRetryCount())        // id 2 queued, not counted anywhere
    }

    // --- Bulk operators -------------------------------------------------------------------

    @Test
    fun reconcile_usesBulkInsert_forBatchingBackend() = runTest {
        backend.batch = true
        backend.reconcile(listOf(m(1, 1000), m(2, 2000), m(3, 3000)))
        // one batched call, not three single inserts
        assertEquals(listOf("insertAll(3)"), backend.wire)
    }

    @Test
    fun bulkPartialFailure_recordsApplied_andQueuesTheRest() = runTest {
        backend.batch = true
        backend.batchSucceed = { ms -> ms.filter { it.id != 2 } }   // id 2 fails in the batch

        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000), m(3, 3000)))
        assertTrue(r is SyncResult.Failure)
        assertEquals(1, backend.pendingRetryCount())               // only id 2 queued

        // 1 and 3 are in the ledger now → a re-reconcile only retries the still-missing id 2.
        backend.batch = false
        backend.wire.clear()
        backend.reconcile(listOf(m(1, 1000), m(2, 2000), m(3, 3000)))
        assertEquals(listOf("insert#2@2000"), backend.wire)
    }

    // --- Inbound (external source → openScale) --------------------------------------------

    /** An inbound-capable backend set to import, with openScale already holding [existing]. */
    private fun inboundBackend(vararg existing: OpenScaleMeasurement): FakeBackend {
        val b = FakeBackend(ctx, prefs, name = "Fake", inbound = true)
        b.openScaleDataService = openScale
        b.viewModel().setSyncDirection(SyncDirection.BOTH)
        existing.forEach { openScale.put(it) }
        return b
    }

    @Test
    fun inbound_keepsDistinctExternalRecordsAtSameTimestamp() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(
            timeMs = 5000,
            weightKg = null,
            valuesJson = """[{"identity":"builtin.heart_rate","value":70}]""",
            source = HealthSourceMetadata("Test Health", "other.app", "HeartRateRecord", "record-a:1")
        )
        b.inboundReadings += InboundMeasurement(
            timeMs = 5000,
            weightKg = null,
            valuesJson = """[{"identity":"builtin.heart_rate","value":72}]""",
            source = HealthSourceMetadata("Test Health", "other.app", "HeartRateRecord", "record-a:2")
        )

        assertEquals(InboundStats(imported = 2), (b.runInbound(1) as SyncResult.Success).data)
        assertEquals(2, openScale.measurements.size)
        assertEquals(setOf("record-a:1", "record-a:2"),
            openScale.measurements.values.mapNotNull { b.externalIdFromSource(it.source) }.toSet())
    }

    @Test
    fun inbound_addsUnknownTimestamps_andEnrichesTheOnesOpenScaleAlreadyHas() = runTest {
        val b = inboundBackend(m(1, 1000))
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 80f, fatPct = 21f)  // known
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)                // new

        val r = b.runInbound(1)

        // The old pipeline blind-inserted both; openScale ignored the duplicate, so the fat value
        // that reading carried was dropped without a trace.
        assertEquals(listOf("update@1000/u1", "insert@5000/u1"), openScale.inboundWrites)
        assertEquals(InboundStats(imported = 1, updated = 1), (r as SyncResult.Success).data)
    }

    @Test
    fun inbound_insertNamesTheBackendAsSource() = runTest {
        val b = inboundBackend(m(1, 1000))
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 80f, fatPct = 21f)  // known
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)                // new

        b.runInbound(1)

        // Only the new reading is created in openScale, so only it carries the backend as source.
        assertEquals(listOf<String?>(b.viewModel().getName()), openScale.insertSources)
    }

    @Test
    fun inbound_doesNotCountAnUpdateThatChangedNothing() = runTest {
        val b = inboundBackend(m(1, 1000))
        openScale.updateChangesNothing += 1000L
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 80f)

        val r = b.runInbound(1)

        // openScale reports 0 rows when every value already matched — that is not an import.
        assertEquals(InboundStats(), (r as SyncResult.Success).data)
    }

    @Test
    fun inbound_reportsUnchangedResultWhenRequestedValuesWereNotStored() = runTest {
        val b = inboundBackend(m(1, 1000))
        openScale.updateChangesNothing += 1000L
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 81f)

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertEquals(80f, openScale.measurements.getValue(1).weight)

        openScale.updateChangesNothing.clear()
        assertEquals(InboundStats(updated = 1), (b.runInbound(1) as SyncResult.Success).data)
        assertEquals(81f, openScale.measurements.getValue(1).weight)
    }

    @Test
    fun inbound_reportsUnchangedResultWhenClinicalValuesWereNotStored() = runTest {
        val b = inboundBackend(m(1, 1000))
        openScale.updateChangesNothing += 1000L
        b.inboundReadings += InboundMeasurement(
            timeMs = 1000, weightKg = null,
            valuesJson = """[{"identity":"builtin.systolic_pressure","value":120},{"identity":"builtin.diastolic_pressure","value":80}]"""
        )

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertTrue(openScale.measurements.getValue(1).values.none { it.isBuiltin("SYSTOLIC_PRESSURE") })
    }

    @Test
    fun inbound_reportsInsertsOpenScaleDidNotStore() = runTest {
        val b = inboundBackend()
        openScale.insertRejects += 5000L                       // provider drops it, reports nothing
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)
        b.inboundReadings += InboundMeasurement(timeMs = 6000, weightKg = 82f)

        val r = b.runInbound(1)

        assertTrue(r is SyncResult.Failure)
        assertEquals(listOf(6000L), openScale.measurements.values.map { it.date.time })
        openScale.insertRejects.clear()
        openScale.updateChangesNothing += 6000L
        assertEquals(InboundStats(imported = 1), (b.runInbound(1) as SyncResult.Success).data)
    }

    @Test
    fun inbound_partialClinicalInsertIsNotConfirmedOrMarkedAsEdited() = runTest {
        val b = inboundBackend()
        val pressure = """[{"identity":"builtin.systolic_pressure","value":120},{"identity":"builtin.diastolic_pressure","value":80}]"""
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = null, valuesJson = pressure)
        openScale.dropGenericValues += 5000L

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertFalse(ctx.getSharedPreferences("inbound_origin_Fake", Context.MODE_PRIVATE).contains("1:5000"))

        openScale.dropGenericValues.clear()
        assertEquals(InboundStats(updated = 1), (b.runInbound(1) as SyncResult.Success).data)
        val saved = openScale.measurements.values.single()
        assertEquals(120f, saved.values.single { it.isBuiltin("SYSTOLIC_PRESSURE") }.value!!, 0f)
        assertEquals(80f, saved.values.single { it.isBuiltin("DIASTOLIC_PRESSURE") }.value!!, 0f)
    }

    @Test
    fun inbound_partialClinicalUpdateIsNotConfirmedAndCanBeRetried() = runTest {
        val b = inboundBackend(m(1, 1000))
        val pressure = """[{"identity":"builtin.systolic_pressure","value":120},{"identity":"builtin.diastolic_pressure","value":80}]"""
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 81f, valuesJson = pressure)
        openScale.dropGenericValues += 1000L

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertFalse(ctx.getSharedPreferences("inbound_origin_Fake", Context.MODE_PRIVATE).contains("1:1000"))
        assertEquals(81f, openScale.measurements.getValue(1).weight, 0f)

        openScale.dropGenericValues.clear()
        assertEquals(InboundStats(updated = 1), (b.runInbound(1) as SyncResult.Success).data)
        assertEquals(2, openScale.measurements.getValue(1).values.count {
            it.isBuiltin("SYSTOLIC_PRESSURE") || it.isBuiltin("DIASTOLIC_PRESSURE")
        })
    }

    @Test
    fun inbound_partialUpdateOfAnExistingImportCanRetryAfterRestart() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 80f)
        assertTrue(b.runInbound(1) is SyncResult.Success)
        val pressure = """[{"identity":"builtin.systolic_pressure","value":120},{"identity":"builtin.diastolic_pressure","value":80}]"""
        b.inboundReadings.clear()
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 81f, valuesJson = pressure)
        openScale.dropGenericValues += 1000L
        assertTrue(b.runInbound(1) is SyncResult.Failure)

        openScale.dropGenericValues.clear()
        val restarted = inboundBackend()
        restarted.inboundReadings += b.inboundReadings
        assertEquals(InboundStats(updated = 1), (restarted.runInbound(1) as SyncResult.Success).data)
        assertEquals(2, openScale.measurements.values.single().values.count {
            it.isBuiltin("SYSTOLIC_PRESSURE") || it.isBuiltin("DIASTOLIC_PRESSURE")
        })
    }

    @Test
    fun inbound_userEditAfterPartialUpdateIsNotOverwritten() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 80f)
        b.runInbound(1)
        val pressure = """[{"identity":"builtin.systolic_pressure","value":120}]"""
        b.inboundReadings.clear()
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 81f, valuesJson = pressure)
        openScale.dropGenericValues += 1000L
        assertTrue(b.runInbound(1) is SyncResult.Failure)
        val saved = openScale.measurements.values.single()
        openScale.put(OpenScaleMeasurement.fromValues(
            saved.id, saved.userId, saved.date, saved.username,
            saved.values.map { if (it.isBuiltin("WEIGHT")) it.copy(value = 79f) else it }, saved.source
        ))
        openScale.dropGenericValues.clear()

        assertEquals(InboundStats(), (b.runInbound(1) as SyncResult.Success).data)
        assertEquals(79f, openScale.measurements.values.single().weight, 0f)
        assertTrue(openScale.measurements.values.single().values.none { it.isBuiltin("SYSTOLIC_PRESSURE") })
    }

    @Test
    fun inbound_userDeletionAfterPartialInsertIsRespectedUntilImportsAreCleared() = runTest {
        val b = inboundBackend()
        val glucose = """[{"identity":"builtin.blood_glucose","value":100}]"""
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = null, valuesJson = glucose)
        openScale.dropGenericValues += 5000L
        assertTrue(b.runInbound(1) is SyncResult.Failure)
        openScale.measurements.clear()
        openScale.dropGenericValues.clear()

        assertEquals(InboundStats(), (b.runInbound(1) as SyncResult.Success).data)
        assertTrue(openScale.measurements.isEmpty())
        b.forgetImports(1)
        assertEquals(InboundStats(imported = 1), (b.runInbound(1) as SyncResult.Success).data)
    }

    @Test
    fun inbound_clinicalInsertRaceDoesNotClaimAnotherSourcesRecord() = runTest {
        val b = inboundBackend()
        val glucose = """[{"identity":"builtin.blood_glucose","value":100}]"""
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = null, valuesJson = glucose)
        openScale.insertRaces[5000] = OpenScaleMeasurement.fromValues(
            3, 1, Date(5000), "", OpenScaleMeasurementValue.parseList(glucose), source = "manual"
        )

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertFalse(ctx.getSharedPreferences("inbound_origin_Fake", Context.MODE_PRIVATE).contains("1:5000"))
        assertEquals("manual", openScale.measurements.getValue(3).source)

        openScale.updateChangesNothing += 5000L
        assertEquals(InboundStats(), (b.runInbound(1) as SyncResult.Success).data)
        assertFalse(ctx.getSharedPreferences("inbound_origin_Fake", Context.MODE_PRIVATE).contains("1:5000"))
    }

    @Test
    fun inbound_surfacesProviderInsertAndUpdateExceptions() = runTest {
        val b = inboundBackend(m(1, 1000))
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 81f)
        openScale.updateThrows = true
        val updateFailure = b.runInbound(1)
        assertTrue(updateFailure is SyncResult.Failure)
        assertEquals("provider update failed", (updateFailure as SyncResult.Failure).cause?.message)

        openScale.updateThrows = false
        openScale.insertThrows = true
        b.inboundReadings.clear()
        b.inboundReadings += InboundMeasurement(timeMs = 2000, weightKg = 82f)
        val insertFailure = b.runInbound(1)
        assertTrue(insertFailure is SyncResult.Failure)
        assertEquals("provider insert failed", (insertFailure as SyncResult.Failure).cause?.message)
    }

    @Test
    fun inbound_dropsAZeroWeightReading_insteadOfCorruptingTheExistingMeasurement() = runTest {
        val b = inboundBackend(m(1, 1000))
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 0f, fatPct = 0f)

        val r = b.runInbound(1)

        assertEquals(emptyList<String>(), openScale.inboundWrites)
        assertEquals(InboundStats(), (r as SyncResult.Success).data)
    }

    @Test
    fun inbound_genericOnlyReadingsAreInsertedAndDoNotOverwriteExistingWeight() = runTest {
        val b = inboundBackend(m(1, 1000))
        val pressure = """[{"identity":"builtin.systolic_pressure","value":120},{"identity":"builtin.diastolic_pressure","value":80}]"""
        val glucose = """[{"identity":"builtin.blood_glucose","value":100}]"""
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = null, valuesJson = pressure)
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = null, valuesJson = glucose)

        val result = b.runInbound(1)

        assertEquals(InboundStats(imported = 1, updated = 1), (result as SyncResult.Success).data)
        val updated = openScale.measurements.values.first { it.date.time == 1000L }
        val inserted = openScale.measurements.values.first { it.date.time == 5000L }
        assertEquals(80f, updated.weight, 0f)
        assertEquals(120f, updated.values.first { it.isBuiltin("SYSTOLIC_PRESSURE") }.value!!, 0f)
        assertFalse(inserted.hasValidWeight())
        assertEquals(100f, inserted.values.first { it.isBuiltin("BLOOD_GLUCOSE") }.value!!, 0f)
    }

    @Test
    fun inbound_genericOnlyReadingRequiresKnownCompatibleProvider() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(
            timeMs = 5000, weightKg = null,
            valuesJson = """[{"identity":"builtin.blood_glucose","value":100}]"""
        )
        for (version in listOf(4, null)) {
            openScale.providerApiVersion = version
            assertTrue(b.runInbound(1) is SyncResult.Failure)
            assertTrue(openScale.inboundWrites.isEmpty())
        }
    }

    @Test
    fun inbound_rejectsWeightlessEmptyAndFixedCompositionReadings() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = null, valuesJson = "[]")
        b.inboundReadings += InboundMeasurement(
            timeMs = 2000, weightKg = null, fatPct = 20f,
            valuesJson = """[{"identity":"builtin.blood_glucose","value":100}]"""
        )

        assertEquals(InboundStats(), (b.runInbound(1) as SyncResult.Success).data)
        assertTrue(openScale.inboundWrites.isEmpty())
    }

    @Test
    fun inbound_oldProviderStillImportsWeightButReportsUnsupportedClinicalData() = runTest {
        val b = inboundBackend()
        openScale.providerApiVersion = 4
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = 80f)
        b.inboundReadings += InboundMeasurement(
            timeMs = 2000, weightKg = null,
            valuesJson = """[{"identity":"builtin.blood_glucose","value":100}]"""
        )

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertEquals(listOf("insert@1000/u1"), openScale.inboundWrites)
    }

    @Test
    fun inbound_conflictingClinicalValueDoesNotOverwriteExistingReading() = runTest {
        val prior = OpenScaleMeasurement.fromValues(
            1, 1, Date(1000), "",
            listOf(OpenScaleMeasurementValue("builtin.blood_glucose", "Glucose", "mg/dL", false, 90f))
        )
        val b = inboundBackend(prior)
        b.inboundReadings += InboundMeasurement(
            timeMs = 1000, weightKg = null,
            valuesJson = """[{"identity":"builtin.blood_glucose","value":100}]"""
        )

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertTrue(openScale.inboundWrites.isEmpty())
        assertEquals(90f, openScale.measurements[1]!!.values.single().value!!, 0f)
    }

    @Test
    fun inbound_duplicateTimestampsAreReportedWithoutDiscardingUnrelatedReadings() = runTest {
        val b = inboundBackend()
        val glucose = """[{"identity":"builtin.blood_glucose","value":100}]"""
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = null, valuesJson = glucose)
        b.inboundReadings += InboundMeasurement(timeMs = 1000, weightKg = null, valuesJson = glucose)
        b.inboundReadings += InboundMeasurement(timeMs = 2000, weightKg = 80f)

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertEquals(listOf("insert@2000/u1"), openScale.inboundWrites)
    }

    @Test
    fun inbound_isSkipped_whenTheBackendIsExportOnly() = runTest {
        val b = inboundBackend()
        b.viewModel().setSyncDirection(SyncDirection.EXPORT)
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)

        assertTrue(b.runInbound(1) is SyncResult.Failure)
        assertEquals(emptyList<String>(), openScale.inboundWrites)
    }

    // --- No write-back to the source (issue #51) -------------------------------------------

    @Test
    fun imported_isNotExportedBackToItsSource_byForcedFullSyncOrRealTime() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f, fatPct = 20f)
        b.runInbound(1)
        val imported = openScale.measurements.values.single()

        val r = b.reconcile(openScale.measurements.values.toList(), force = true)
        // A real-time op for it, e.g. after the user edited it in openScale.
        assertTrue(b.submit(b.pendingOp("insert", imported)) is SyncResult.Success)

        assertEquals(emptyList<OpenScaleMeasurement>(), b.written)
        assertEquals(ReconcileStats(unchanged = 1), (r as SyncResult.Success).data)
        assertEquals(0, b.pendingRetryCount())
    }

    @Test
    fun categoryFingerprintIgnoresUnrelatedChangesForOriginAndExportLedger() = runTest {
        val b = inboundBackend(m(1, 1000))
        b.acceptsWeightless = true
        b.fingerprintProjection = { measurement ->
            OpenScaleMeasurement.fromValues(
                measurement.id, measurement.userId, measurement.date, measurement.username,
                measurement.values.filter { it.isBuiltin("SYSTOLIC_PRESSURE") || it.isBuiltin("DIASTOLIC_PRESSURE") },
                measurement.source
            )
        }
        b.inboundReadings += InboundMeasurement(
            timeMs = 1000, weightKg = null,
            valuesJson = """[{"identity":"builtin.systolic_pressure","value":120},{"identity":"builtin.diastolic_pressure","value":80}]"""
        )
        assertTrue(b.runInbound(1) is SyncResult.Success)
        val imported = openScale.measurements.getValue(1)
        fun change(measurement: OpenScaleMeasurement, key: String, value: Float) =
            OpenScaleMeasurement.fromValues(
                measurement.id, measurement.userId, measurement.date, measurement.username,
                measurement.values.map { if (it.isBuiltin(key)) it.copy(value = value) else it },
                measurement.source
            )

        val weightChanged = change(imported, "WEIGHT", 81f)
        openScale.put(weightChanged)
        assertEquals(1, (b.reconcile(listOf(weightChanged)) as SyncResult.Success).data.unchanged)
        assertTrue(b.written.isEmpty())

        val pressureChanged = change(weightChanged, "SYSTOLIC_PRESSURE", 125f)
        assertEquals(1, (b.reconcile(listOf(pressureChanged)) as SyncResult.Success).data.inserted)
        b.written.clear()
        val weightChangedAgain = change(pressureChanged, "WEIGHT", 82f)
        assertEquals(1, (b.reconcile(listOf(weightChangedAgain)) as SyncResult.Success).data.unchanged)
        assertTrue(b.written.isEmpty())
    }

    @Test
    fun editedImport_goesOutAsOurs() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f, fatPct = 20f)
        b.runInbound(1)
        val imported = openScale.measurements.values.single()
        // The user corrects the weight in openScale: new data of theirs, not a copy of the
        // source's — on Health Connect its source priority then decides which record wins.
        val edited = OpenScaleMeasurement.fromValues(imported.id, 1, imported.date, "",
            imported.values.map { if (it.isBuiltin("WEIGHT")) it.copy(value = 79f) else it })
        openScale.put(edited)

        b.reconcile(listOf(edited))

        assertEquals(79f, b.written.single().weight)
    }

    @Test
    fun editedImport_isNotOverwrittenByTheNextImport() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f, fatPct = 20f)
        b.runInbound(1)
        val imported = openScale.measurements.values.single()
        val edited = OpenScaleMeasurement.fromValues(imported.id, 1, imported.date, "",
            imported.values.map { if (it.isBuiltin("WEIGHT")) it.copy(value = 79f) else it }, imported.source)
        openScale.put(edited)

        b.runInbound(1)   // the source still sends 81
        b.reconcile(openScale.measurements.values.toList())

        assertEquals(79f, openScale.measurements.values.single().weight)
        assertEquals(79f, b.written.single().weight)
    }

    @Test
    fun imported_staysHome_whenItsFingerprintIsLost() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f, fatPct = 20f)
        b.runInbound(1)
        // This app reinstalled or its data cleared: only openScale's source still tells.
        ctx.getSharedPreferences("inbound_origin_Fake", Context.MODE_PRIVATE).edit().clear().commit()

        b.reconcile(openScale.measurements.values.toList(), force = true)
        assertTrue(b.submit(b.pendingOp("insert", openScale.measurements.values.single())) is SyncResult.Success)

        assertEquals(emptyList<OpenScaleMeasurement>(), b.written)
    }

    @Test
    fun realtimeOperationPreservesMeasurementSource() = runTest {
        val reading = m(7, 1000).copy(source = "ble:test.scale")

        assertTrue(backend.submit(backend.pendingOp("insert", reading)) is SyncResult.Success)

        assertEquals("ble:test.scale", backend.written.single().source)
    }

    @Test
    fun anotherBackendsImport_stillGoesOut_whenItsFingerprintIsLost() = runTest {
        val b = inboundBackend()
        openScale.insertMeasurement(1, 5000, 81f, source = "Other")

        b.reconcile(openScale.measurements.values.toList())

        assertEquals(81f, b.written.single().weight)
    }

    @Test
    fun aRecalculatedDerivedValue_isNoEdit() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)
        b.runInbound(1)
        val imported = openScale.measurements.values.single()
        // openScale derives BMI for imported measurements too, and recalculates it on its own.
        val recalculated = OpenScaleMeasurement.fromValues(imported.id, 1, imported.date, "",
            imported.values + OpenScaleMeasurementValue("builtin.bmi", "BMI", "", true, 24.9f))
        openScale.put(recalculated)

        b.reconcile(listOf(recalculated), force = true)

        assertEquals(emptyList<OpenScaleMeasurement>(), b.written)
    }

    @Test
    fun ownMeasurement_stillGoesOut_toAnImportingBackend() = runTest {
        val b = inboundBackend(m(1, 1000))
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)
        b.runInbound(1)

        b.reconcile(openScale.measurements.values.toList())

        assertEquals(listOf(1), b.written.map { it.id })
    }

    @Test
    fun imported_stillGoesOutToOtherBackends() = runTest {
        ctx.getSharedPreferences("export_ledger_Other", Context.MODE_PRIVATE).edit().clear().commit()
        val source = inboundBackend()
        source.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f, fatPct = 20f)
        source.runInbound(1)
        val other = FakeBackend(ctx, prefs, name = "Other")
        other.openScaleDataService = openScale

        other.reconcile(openScale.measurements.values.toList())

        assertEquals(20f, other.written.single().body_fat)
    }

    @Test
    fun separateChannelBackend_stillPublishesImportedValues() = runTest {
        // MQTT: imports come from inbound/…, but history/last must show openScale's complete state.
        val b = FakeBackend(ctx, prefs, name = "Fake", inbound = true, keepsImported = true)
        b.openScaleDataService = openScale
        b.viewModel().setSyncDirection(SyncDirection.BOTH)
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f, fatPct = 20f)
        b.runInbound(1)

        b.reconcile(openScale.measurements.values.toList())

        assertEquals(20f, b.written.single().body_fat)
        assertEquals(listOf(openScale.measurements.keys.single()), b.reconciledCalls.single().second)
    }

    @Test
    fun deletingAnImportedMeasurement_stillReachesTheSource() = runTest {
        val b = inboundBackend()
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)
        b.runInbound(1)
        val imported = openScale.measurements.values.single()

        b.submit(PendingOp("delete", id = imported.id, userId = 1, dateMs = 5000))

        // Suppressing it would only let the next import bring the measurement straight back.
        assertEquals(listOf("delete@5000/u1"), b.wire)
    }

    // --- onReconciled snapshot hook -------------------------------------------------------

    @Test
    fun onReconciled_firesWithFullSet_andChangedUsers_whenSomethingChanged() = runTest {
        val r = backend.reconcile(listOf(m(1, 1000, user = 1), m(2, 2000, user = 2)))
        assertTrue(r is SyncResult.Success)
        assertEquals(1, backend.reconciledCalls.size)
        val (changedUsers, currentIds) = backend.reconciledCalls.single()
        assertEquals(setOf(1, 2), changedUsers)          // both users had an insert
        assertEquals(listOf(1, 2), currentIds)           // hook sees the FULL current set
    }

    @Test
    fun onReconciled_excludesWeightlessRowsFromWeightBackendSnapshots() = runTest {
        val result = backend.reconcile(listOf(m(1, 1000), mNoWeight(2, 2000)))

        assertTrue(result is SyncResult.Success)
        assertEquals(listOf(1), backend.reconciledCalls.single().second)
    }

    @Test
    fun weightlessOptInWorksForRealtimeReconcileRetryAndDelete() = runTest {
        backend.acceptsWeightless = true
        val reading = mNoWeight(2, 2000)
        openScale.put(reading)
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "temporary"))
        assertTrue(backend.submit(backend.pendingOp("insert", reading)) is SyncResult.Failure)
        assertEquals(1, backend.pendingRetryCount())

        backend.retryPending()
        assertEquals(0, backend.pendingRetryCount())
        assertEquals(reading.values, backend.written.last().values)
        backend.wire.clear()
        assertEquals(1, (backend.reconcile(listOf(reading)) as SyncResult.Success).data.unchanged)
        assertTrue(backend.wire.isEmpty())

        val edited = OpenScaleMeasurement.fromValues(
            reading.id, reading.userId, reading.date, reading.username,
            reading.values.map { it.copy(value = 86f) }
        )
        assertTrue(backend.submit(backend.pendingOp("update", edited)) is SyncResult.Success)
        assertEquals(86f, backend.written.last().values.single().value!!, 0f)
        assertEquals(listOf("update#2@2000"), backend.wire)
        backend.wire.clear()
        assertTrue(backend.submit(PendingOp("delete", id = 2, userId = 1, dateMs = 2000)) is SyncResult.Success)
        assertEquals(listOf("delete@2000/u1"), backend.wire)
    }

    @Test
    fun weightlessOptInStillRejectsExplicitInvalidWeight() = runTest {
        backend.acceptsWeightless = true
        val result = backend.submit(backend.pendingOp("insert", m(1, 1000, weight = 0f)))
        assertEquals(SyncResult.ErrorType.INVALID_DATA, (result as SyncResult.Failure).errorType)
        assertTrue(backend.wire.isEmpty())
    }

    @Test
    fun retryDoesNotExportAWeightlessEditToAWeightOnlyBackend() = runTest {
        openScale.put(m(1, 1000))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "temporary"))
        backend.submit(backend.pendingOp("insert", m(1, 1000)))
        openScale.put(mNoWeight(1, 1000))
        backend.wire.clear()

        backend.retryPending()

        assertTrue(backend.wire.isEmpty())
        assertEquals(0, backend.pendingRetryCount())
        assertEquals(1, (backend.reconcile(listOf(m(1, 1000))) as SyncResult.Success).data.inserted)
    }

    @Test
    fun weightlessOptInIncludesRowsInBulkAndSnapshots() = runTest {
        backend.acceptsWeightless = true
        backend.batch = true
        val result = backend.reconcile(listOf(m(1, 1000), mNoWeight(2, 2000), mPressure(3, 3000)))

        assertEquals(3, (result as SyncResult.Success).data.inserted)
        assertEquals(listOf("insertAll(3)"), backend.wire)
        assertEquals(listOf(1, 2, 3), backend.reconciledCalls.single().second)
    }

    @Test
    fun onReconciled_notCalled_onNoOpReconcile() = runTest {
        val state = listOf(m(1, 1000, user = 1), m(2, 2000, user = 2))
        backend.reconcile(state)
        backend.reconciledCalls.clear()
        backend.reconcile(state)                         // nothing changed
        assertEquals(emptyList<Pair<Set<Int>, List<Int>>>(), backend.reconciledCalls)
    }

    @Test
    fun onReconciled_alwaysSnapshotBackendFiresOnNoOpReconcile() = runTest {
        val state = listOf(m(1, 1000, user = 1), m(2, 2000, user = 2))
        backend.reconcile(state)
        backend.reconciledCalls.clear()
        backend.alwaysReconcileSnapshots = true

        backend.reconcile(state)

        assertEquals(setOf(1, 2), backend.reconciledCalls.single().first)
    }

    @Test
    fun onReconciled_force_firesForAllUsers_evenWhenUnchanged() = runTest {
        val state = listOf(m(1, 1000, user = 1), m(2, 2000, user = 2))
        backend.reconcile(state)
        backend.reconciledCalls.clear()
        backend.reconcile(state, force = true)           // no change, but forced
        assertEquals(setOf(1, 2), backend.reconciledCalls.single().first)
    }

    @Test
    fun onReconciled_onlyChangedUser_getsSnapshot() = runTest {
        backend.reconcile(listOf(m(1, 1000, user = 1), m(2, 2000, user = 2)))
        backend.reconciledCalls.clear()
        // add a measurement for user 2 only → only user 2 changed
        backend.reconcile(listOf(m(1, 1000, user = 1), m(2, 2000, user = 2), m(3, 3000, user = 2)))
        assertEquals(setOf(2), backend.reconciledCalls.single().first)
    }

    @Test
    fun onReconciled_failure_doesNotBreakReconcile() = runTest {
        backend.failOnReconciled = true
        val r = backend.reconcile(listOf(m(1, 1000, user = 1)))
        assertTrue(r is SyncResult.Success)              // hook error swallowed
        assertEquals(0, backend.pendingRetryCount())     // insert still applied, not queued
    }

    // --- Direction / multi-user gating ----------------------------------------------------

    @Test
    fun directionGating_exportVsImport() {
        backend.viewModel().setSyncDirection(SyncDirection.EXPORT)
        assertTrue(backend.exportEnabled())
        assertFalse(backend.importEnabled())                       // supportsInbound = false here

        backend.viewModel().setSyncDirection(SyncDirection.IMPORT)
        assertFalse(backend.exportEnabled())
    }

    @Test
    fun shouldSync_respectsSelectedUser_forSingleUserBackend() {
        backend.viewModel().setSyncDirection(SyncDirection.BOTH)
        backend.viewModel().setSelectedUserId(1)
        assertTrue(backend.shouldSync(1))
        assertFalse(backend.shouldSync(2))
    }

    @Test
    fun shouldSync_acceptsEveryUser_forMultiUserBackend() {
        val multi = FakeBackend(ctx, prefs, name = "Multi", multiUser = true)
        multi.viewModel().setSyncDirection(SyncDirection.BOTH)
        assertTrue(multi.shouldSync(1))
        assertTrue(multi.shouldSync(42))
    }

    // --- Multi-user (identity is (userId, timestamp)) -------------------------------------

    @Test
    fun multiUser_reconcile_pushesAllUsers_andDeletesPerUser() = runTest {
        val multi = FakeBackend(ctx, prefs, name = "Multi", multiUser = true)
        ctx.getSharedPreferences("export_ledger_Multi", Context.MODE_PRIVATE).edit().clear().commit()

        // Same timestamp for two DIFFERENT users is legal — the userId disambiguates the record.
        multi.reconcile(listOf(m(1, 1000, user = 1), m(2, 1000, user = 2)))
        assertTrue(multi.wire.contains("insert#1@1000"))
        assertTrue(multi.wire.contains("insert#2@1000"))

        // Remove user 1's measurement → delete targets user 1 only; user 2 untouched.
        multi.wire.clear()
        multi.reconcile(listOf(m(2, 1000, user = 2)))
        assertEquals(listOf("delete@1000/u1"), multi.wire)
    }

    // --- Same timestamp, same user (one openScale measurement edited) ---------------------

    @Test
    fun sameTimestamp_distinctIds_trackedIndependently() = runTest {
        // (Can't happen within one user in openScale, but the ledger keys by id regardless.)
        backend.reconcile(listOf(m(1, 1000), m(2, 1000)))
        assertTrue(backend.wire.contains("insert#1@1000"))
        assertTrue(backend.wire.contains("insert#2@1000"))

        // editing only id 2 updates only id 2
        backend.wire.clear()
        backend.reconcile(listOf(m(1, 1000), m(2, 1000, weight = 99f)))
        assertEquals(listOf("update#2@1000"), backend.wire)
    }

    // --- Reliability edge cases -----------------------------------------------------------

    @Test
    fun reconcile_emptyState_doesNothing() = runTest {
        assertTrue(backend.reconcile(emptyList()) is SyncResult.Success)
        assertEquals(emptyList<String>(), backend.wire)
    }

    @Test
    fun bulk_emptyState_makesNoCall() = runTest {
        backend.batch = true
        assertTrue(backend.reconcile(emptyList()) is SyncResult.Success)
        assertEquals(emptyList<String>(), backend.wire)
    }

    @Test
    fun move_whenOldDeleteFails_keepsOldLedgerAndRetriesTheMove() = runTest {
        openScale.put(m(7, 1000))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        openScale.put(m(7, 2000))
        backend.wire.clear()
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))

        assertTrue(backend.submit(backend.pendingOp("update", m(7, 2000))) is SyncResult.Failure)
        assertEquals(listOf("delete@1000/u1"), backend.wire)
        assertEquals(1, backend.pendingRetryCount())

        backend.wire.clear()
        backend.retryPending()
        assertEquals(listOf("delete@1000/u1", "insert#7@2000"), backend.wire)
        assertEquals(listOf(7, 7), backend.deletedMeasurementIds)
        assertEquals(0, backend.pendingRetryCount())

        backend.wire.clear()
        backend.submit(backend.pendingOp("update", m(7, 2000, weight = 90f)))
        assertEquals(listOf("update#7@2000"), backend.wire)
    }

    @Test
    fun reconcile_whenMoveDeleteFails_reportsFailureAndRetainsRetry() = runTest {
        openScale.put(m(7, 1000))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        openScale.put(m(7, 2000))
        backend.wire.clear()
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))

        assertTrue(backend.reconcile(listOf(m(7, 2000))) is SyncResult.Failure)
        assertEquals(listOf("delete@1000/u1"), backend.wire)
        assertEquals(1, backend.pendingRetryCount())

        backend.wire.clear()
        backend.retryPending()
        assertEquals(listOf("delete@1000/u1", "insert#7@2000"), backend.wire)
    }

    @Test
    fun move_whenNewInsertFails_doesNotDeleteTheOldRecordAgainAfterRestart() = runTest {
        openScale.put(m(7, 1000))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        openScale.put(m(7, 2000))
        backend.wire.clear()
        backend.scripted.addLast(SyncResult.Success(Unit))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))

        assertTrue(backend.submit(backend.pendingOp("update", m(7, 2000))) is SyncResult.Failure)
        assertEquals(listOf("delete@1000/u1", "insert#7@2000"), backend.wire)

        val restarted = FakeBackend(ctx, prefs).also { it.openScaleDataService = openScale }
        restarted.retryPending()
        assertEquals(listOf("insert#7@2000"), restarted.wire)
        assertEquals(0, restarted.pendingRetryCount())
    }

    @Test
    fun deletingAnUnfinishedMoveTargetsThePreviouslyExportedTime() = runTest {
        openScale.put(m(7, 1000))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        openScale.put(m(7, 2000))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("update", m(7, 2000)))
        openScale.measurements.remove(7)
        backend.wire.clear()

        assertTrue(backend.submit(PendingOp("delete", id = 7, userId = 1, dateMs = 2000)) is SyncResult.Success)
        assertEquals(listOf("delete@1000/u1"), backend.wire)
        backend.retryPending()
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun returningToOldTimeAfterFailedMoveReinsertsTheDeletedRecord() = runTest {
        openScale.put(m(7, 1000))
        backend.submit(backend.pendingOp("insert", m(7, 1000)))
        openScale.put(m(7, 2000))
        backend.scripted.addLast(SyncResult.Success(Unit))
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(backend.pendingOp("update", m(7, 2000)))
        openScale.put(m(7, 1000))
        backend.wire.clear()

        backend.retryPending()

        assertEquals(listOf("insert#7@1000"), backend.wire)
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun clearOp_failing_leavesTheExportedMeasurementsOutstanding() = runTest {
        openScale.put(m(1, 1000), m(2, 2000))
        backend.submit(backend.pendingOp("insert", m(1, 1000)))
        backend.submit(backend.pendingOp("insert", m(2, 2000)))
        assertEquals(0, backend.pendingRetryCount())

        // openScale wiped the user; our clear does not reach the backend.
        openScale.measurements.clear()
        backend.scripted.addLast(SyncResult.Failure(SyncResult.ErrorType.API_ERROR))
        backend.submit(PendingOp("clear", userId = 1))

        // What the receiver still wrongly holds is exactly what the ledger recorded, so both ids are
        // outstanding — and re-deriving them turns each into the delete the clear owed.
        assertEquals(2, backend.pendingRetryCount())
        backend.wire.clear()
        backend.retryPending()
        assertEquals(listOf("delete@1000/u1", "delete@2000/u1"), backend.wire)
        assertEquals(0, backend.pendingRetryCount())
    }

    @Test
    fun retryQueue_isCappedAt500() = runTest {
        backend.failAll = true
        repeat(505) { backend.submit(backend.pendingOp("insert", m(it, it.toLong()))) }
        assertEquals(500, backend.pendingRetryCount())
    }

    // --- Unsendable measurements (issues #34, #35) -----------------------------------------
    // A backend can hold data it will never accept — Health Connect refuses a body fat above
    // 100 % or a record timed in the future. Such a measurement must not fail the run, must not
    // enter the retry queue (a replay cannot fix it) and must not enter the ledger (so correcting
    // it in openScale, or simply the clock catching up, heals it on the next run).

    @Test
    fun reconcile_countsAnUnsendableMeasurementAsSkipped_notAsFailure() = runTest {
        backend.batch = true
        backend.invalidIds += 2

        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000), m(3, 3000)))

        assertTrue(r is SyncResult.Success)
        val stats = (r as SyncResult.Success).data
        assertEquals(2, stats.inserted)
        assertEquals(1, stats.skipped)
        assertEquals(2, stats.sent)              // skipped is NOT part of sent
    }

    @Test
    fun reconcile_doesNotQueueOrLedgerAnUnsendableMeasurement() = runTest {
        backend.batch = true
        backend.invalidIds += 2
        backend.reconcile(listOf(m(1, 1000), m(2, 2000)))

        // Never retried: a replay would fail exactly the same way, every init() forever.
        assertEquals(0, backend.pendingRetryCount())

        // Never ledgered: once openScale holds a value the backend accepts, it goes out by itself.
        backend.invalidIds.clear()
        backend.wire.clear()
        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000)))
        assertEquals(1, (r as SyncResult.Success).data.inserted)
        assertTrue(backend.wire.any { it.contains("insertAll") })
    }

    @Test
    fun submit_doesNotQueueAnUnsendableMeasurement() = runTest {
        backend.invalidIds += 7
        val r = backend.submit(backend.pendingOp("insert", m(7, 1000)))

        assertTrue(r is SyncResult.Failure)
        assertEquals(SyncResult.ErrorType.INVALID_DATA, (r as SyncResult.Failure).errorType)
        assertEquals(0, backend.pendingRetryCount())
    }

    // A weightless measurement is the same class of unsendable, but caught centrally rather than
    // per backend — see [OpenScaleMeasurement.hasValidWeight].

    @Test
    fun reconcile_skipsAWeightlessMeasurement_insteadOfPushingAPhantomZero() = runTest {
        val r = backend.reconcile(listOf(m(1, 1000), mNoWeight(2, 2000)))

        val stats = (r as SyncResult.Success).data
        assertEquals(1, stats.inserted)
        assertEquals(1, stats.skipped)
        assertFalse(backend.wire.any { it.contains("#2") })
        assertEquals(0, backend.pendingRetryCount())
    }

    /** The row is still in openScale, so the skip must not reach the backend as a delete. */
    @Test
    fun reconcile_doesNotDeleteAMeasurementThatLostItsWeight() = runTest {
        backend.reconcile(listOf(m(1, 1000), m(2, 2000)))     // seed ledger with both
        backend.wire.clear()

        backend.reconcile(listOf(m(1, 1000), mNoWeight(2, 2000)))

        assertEquals(emptyList<String>(), backend.wire)
    }

    @Test
    fun submit_refusesAWeightlessMeasurement_withoutQueueingIt() = runTest {
        val r = backend.submit(backend.pendingOp("insert", mNoWeight(7, 1000)))

        assertTrue(r is SyncResult.Failure)
        assertEquals(SyncResult.ErrorType.INVALID_DATA, (r as SyncResult.Failure).errorType)
        assertEquals(emptyList<String>(), backend.wire)
        assertEquals(0, backend.pendingRetryCount())

        // Not ledgered either: once the weight is back in openScale it goes out by itself.
        assertEquals(1, (backend.reconcile(listOf(m(7, 1000))) as SyncResult.Success).data.inserted)
    }

    @Test
    fun loopBulk_reportsUnsendableMeasurementsAsSkipped() = runTest {
        // Same behaviour without a batching backend: the default per-item bulk loop.
        backend.invalidIds += 2
        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000)))

        val stats = (r as SyncResult.Success).data
        assertEquals(1, stats.inserted)
        assertEquals(1, stats.skipped)
        assertEquals(0, backend.pendingRetryCount())
    }

    // --- Nothing a backend does may escape as a throw --------------------------------------

    @Test
    fun submit_turnsAThrowingBackendIntoAFailure() = runTest {
        backend.throwsOnWrite = true

        val r = backend.submit(backend.pendingOp("insert", m(7, 1000)))

        assertTrue(r is SyncResult.Failure)
        assertEquals(SyncResult.ErrorType.UNKNOWN_ERROR, (r as SyncResult.Failure).errorType)
        // A throw is a transport-level unknown, not bad data → it stays queued for a retry.
        assertEquals(1, backend.pendingRetryCount())
    }

    @Test
    fun reconcile_turnsAThrowingBulkBackendIntoAFailure() = runTest {
        backend.batch = true
        backend.throwsOnWrite = true

        val r = backend.reconcile(listOf(m(1, 1000), m(2, 2000)))

        assertTrue("a throwing backend must not escape reconcile()", r is SyncResult.Failure)
        assertEquals(SyncResult.ErrorType.UNKNOWN_ERROR, (r as SyncResult.Failure).errorType)
        assertEquals(2, backend.pendingRetryCount())
    }

    // --- runFullSync follows the sync direction ---------------------------------------------

    /** An inbound backend whose user is selected, holding one reading at 5000 to import. */
    private fun fullSyncBackend(direction: SyncDirection, keepsImported: Boolean = true): FakeBackend {
        val b = FakeBackend(ctx, prefs, name = "Fake", inbound = true, keepsImported = keepsImported)
        b.openScaleDataService = openScale
        b.viewModel().setSelectedUserId(1)
        b.viewModel().setSyncDirection(direction)
        b.inboundReadings += InboundMeasurement(timeMs = 5000, weightKg = 81f)
        openScale.put(m(1, 1000))
        return b
    }

    @Test
    fun runFullSync_importOnly_importsAndSendsNothing() = runTest {
        val b = fullSyncBackend(SyncDirection.IMPORT)

        val stats = b.runFullSync()

        assertEquals(1, stats?.imported?.imported)
        assertEquals(emptyList<OpenScaleMeasurement>(), b.written)
    }

    @Test
    fun runFullSync_exportOnly_sendsAndImportsNothing() = runTest {
        val b = fullSyncBackend(SyncDirection.EXPORT)

        val stats = b.runFullSync()

        assertEquals(emptyList<String>(), openScale.inboundWrites)
        assertEquals(listOf(1), b.written.map { it.id })
        assertEquals(InboundStats(), stats?.imported)
    }

    @Test
    fun runFullSync_both_importsFirst_andSendsWhatItImported() = runTest {
        val b = fullSyncBackend(SyncDirection.BOTH)

        val stats = b.runFullSync()

        // Read after the import, so the new measurement goes out in the same run.
        assertEquals(listOf(1000L, 5000L), b.written.map { it.date.time }.sorted())
        assertEquals(2, stats?.exported?.sent)
    }

    @Test
    fun runFullSync_both_neverSendsBackAnEarlierImport_evenWithAnEmptyOriginList() = runTest {
        // After an update, a data wipe or a reset: openScale holds an earlier import, and the list
        // of what came from the backend starts empty. Importing first refills it before export.
        val b = fullSyncBackend(SyncDirection.BOTH, keepsImported = false)
        openScale.put(m(2, 5000, weight = 81f))

        b.runFullSync()

        assertEquals(listOf(1), b.written.map { it.id })
    }

    @Test
    fun runFullSync_turnsAThrowingBackendIntoAnErrorMessage() = runTest {
        openScale.readFails = false
        openScale.put(m(1, 1000))
        backend.viewModel().setSelectedUserId(1)
        backend.batch = true
        backend.throwsOnWrite = true

        assertNull("a crash must become a reported failure", backend.runFullSync())
    }
}
