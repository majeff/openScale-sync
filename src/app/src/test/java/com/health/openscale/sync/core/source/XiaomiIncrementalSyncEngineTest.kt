package com.health.openscale.sync.core.source

import com.health.openscale.sync.core.service.CloudHealthRecordType
import com.health.openscale.sync.core.service.CloudSourceRecord
import com.health.openscale.sync.core.service.SourceChangeRequest
import com.health.openscale.sync.core.service.SourceLoginChallenge
import com.health.openscale.sync.core.service.SourceSyncReport
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaomiIncrementalSyncEngineTest {
    @Test
    fun `watermark is advanced only after a page is written`() = runTest {
        val vault = FakeVault(XiaomiSession("service", "pass", region = "cn"))
        val watermarks = FakeWatermarks()
        val writer = RecordingWriter()
        val api = FakeApi(
            pages = ArrayDeque(
                listOf(
                    XiaomiParsedPage(
                        records = listOf(workout("1")),
                        nextCursor = "page-2",
                        watermarkEpochMs = 150L
                    ),
                    XiaomiParsedPage(
                        records = listOf(workout("2")),
                        nextCursor = null,
                        watermarkEpochMs = 250L
                    )
                )
            )
        )
        val engine = XiaomiIncrementalSyncEngine(api, vault, watermarks, writer)

        val outcome = engine.sync(
            recordTypes = setOf(CloudHealthRecordType.WORKOUT),
            grantedPermissions = setOf("exercise"),
            sinceEpochMs = 100L
        )

        assertFalse(outcome.requiresReauthentication)
        assertEquals(2, outcome.report.inserted)
        assertEquals(250L, watermarks.values.getValue("xiaomi-health:WORKOUT"))
        assertEquals(listOf(100L, 150L), api.requests.map { it.sinceEpochMs })
        assertEquals(listOf(null, "page-2"), api.requests.map { it.cursor })
    }

    @Test
    fun `failed write leaves watermark unchanged for retry`() = runTest {
        val watermarks = FakeWatermarks("xiaomi-health:WORKOUT" to 100L)
        val engine = XiaomiIncrementalSyncEngine(
            FakeApi(
                pages = ArrayDeque(
                    listOf(XiaomiParsedPage(listOf(workout("1")), null, 200L))
                )
            ),
            FakeVault(XiaomiSession("service", "pass", region = "cn")),
            watermarks,
            RecordingWriter(fail = true)
        )

        val outcome = engine.sync(
            setOf(CloudHealthRecordType.WORKOUT),
            emptySet(),
            sinceEpochMs = null
        )

        assertEquals(1, outcome.report.failed)
        assertEquals(100L, watermarks.values.getValue("xiaomi-health:WORKOUT"))
    }

    @Test
    fun `refresh failure clears protected credentials and stops only this source`() = runTest {
        val vault = FakeVault(XiaomiSession("service", "pass", "refresh", region = "cn"))
        val engine = XiaomiIncrementalSyncEngine(
            object : XiaomiCloudApi {
                override suspend fun beginLogin() = error("unused")
                override suspend fun awaitLogin(challenge: SourceLoginChallenge) = error("unused")
                override suspend fun refresh(session: XiaomiSession) =
                    throw XiaomiAuthFailure.ReauthenticationRequired()
                override suspend fun fetch(
                    session: XiaomiSession,
                    request: SourceChangeRequest
                ): XiaomiParsedPage = throw XiaomiAuthFailure.ReauthenticationRequired()
            },
            vault,
            FakeWatermarks(),
            RecordingWriter()
        )

        val outcome = engine.sync(
            setOf(CloudHealthRecordType.WORKOUT),
            setOf("exercise"),
            sinceEpochMs = null
        )

        assertTrue(outcome.requiresReauthentication)
        assertFalse(outcome.sourceStopped)
        assertTrue(vault.session == null)
        assertTrue(outcome.report.reasons.single().contains("重新掃碼"))
    }

    private fun workout(id: String) = XiaomiWorkout(
        sourceId = id,
        updatedAtEpochMs = 100L,
        startEpochMs = 1L,
        endEpochMs = 2L,
        workoutType = "run",
        durationSeconds = 1L
    )

    private class FakeApi(
        private val pages: ArrayDeque<XiaomiParsedPage>
    ) : XiaomiCloudApi {
        val requests = mutableListOf<SourceChangeRequest>()
        override suspend fun beginLogin(): SourceLoginChallenge = error("unused")
        override suspend fun awaitLogin(challenge: SourceLoginChallenge) = error("unused")
        override suspend fun refresh(session: XiaomiSession) = session
        override suspend fun fetch(
            session: XiaomiSession,
            request: SourceChangeRequest
        ): XiaomiParsedPage {
            requests += request
            return pages.removeFirst()
        }
    }

    private class RecordingWriter(private val fail: Boolean = false) : XiaomiHealthConnectWriter {
        override suspend fun apply(
            records: List<CloudSourceRecord>,
            grantedPermissions: Set<String>
        ): SourceSyncReport = if (fail) {
            SourceSyncReport(failed = records.size, reasons = listOf("write failed"))
        } else {
            SourceSyncReport(inserted = records.size)
        }
    }

    private class FakeVault(var session: XiaomiSession?) : TokenVault {
        override fun read(sourceId: String) = session
        override fun write(sourceId: String, session: XiaomiSession) {
            this.session = session
        }
        override fun clear(sourceId: String) {
            session = null
        }
    }

    private class FakeWatermarks(vararg initial: Pair<String, Long>) : SourceWatermarkStore {
        val values = initial.toMap().toMutableMap()
        override fun get(sourceId: String, type: CloudHealthRecordType) =
            values["$sourceId:${type.name}"]
        override fun put(sourceId: String, type: CloudHealthRecordType, epochMs: Long) {
            values["$sourceId:${type.name}"] = epochMs
        }
        override fun clear(sourceId: String) {
            values.keys.removeAll { it.startsWith("$sourceId:") }
        }
    }
}
