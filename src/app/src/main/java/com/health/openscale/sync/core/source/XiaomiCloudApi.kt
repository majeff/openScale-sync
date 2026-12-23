package com.health.openscale.sync.core.source

import com.health.openscale.sync.core.service.CloudHealthRecordType
import com.health.openscale.sync.core.service.SourceChangeRequest
import com.health.openscale.sync.core.service.SourceLoginChallenge
import com.health.openscale.sync.core.service.SourceSyncReport

sealed class XiaomiAuthFailure(message: String) : IllegalStateException(message) {
    class ReauthenticationRequired : XiaomiAuthFailure("小米登入已失效，請重新掃碼登入")
    class ApiChanged : XiaomiAuthFailure("小米運動健康 API 已變更，來源已停止")
}

interface XiaomiCloudApi {
    suspend fun beginLogin(): SourceLoginChallenge
    suspend fun awaitLogin(challenge: SourceLoginChallenge): XiaomiSession
    suspend fun refresh(session: XiaomiSession): XiaomiSession
    suspend fun fetch(session: XiaomiSession, request: SourceChangeRequest): XiaomiParsedPage
}

class PendingFixtureXiaomiCloudApi : XiaomiCloudApi {
    override suspend fun beginLogin(): SourceLoginChallenge =
        throw XiaomiApiPendingFixtureException()

    override suspend fun awaitLogin(challenge: SourceLoginChallenge): XiaomiSession =
        throw XiaomiApiPendingFixtureException()

    override suspend fun refresh(session: XiaomiSession): XiaomiSession =
        throw XiaomiAuthFailure.ReauthenticationRequired()

    override suspend fun fetch(
        session: XiaomiSession,
        request: SourceChangeRequest
    ): XiaomiParsedPage = throw XiaomiApiPendingFixtureException()
}

class XiaomiApiPendingFixtureException : IllegalStateException(
    "等待中國大陸帳號掃碼授權與識別化 API fixture"
)

interface XiaomiHealthConnectWriter {
    suspend fun apply(
        records: List<com.health.openscale.sync.core.service.CloudSourceRecord>,
        grantedPermissions: Set<String>
    ): SourceSyncReport
}

class XiaomiIncrementalSyncEngine(
    private val api: XiaomiCloudApi,
    private val vault: TokenVault,
    private val watermarkStore: SourceWatermarkStore,
    private val writer: XiaomiHealthConnectWriter
) {
    suspend fun sync(
        recordTypes: Set<CloudHealthRecordType>,
        grantedPermissions: Set<String>,
        sinceEpochMs: Long?
    ): XiaomiSyncOutcome {
        var session = vault.read(SOURCE_ID)
            ?: return XiaomiSyncOutcome.reauthenticationRequired()
        var report = SourceSyncReport()
        try {
            for (type in recordTypes) {
                var cursor: String? = null
                var nextWatermark = watermarkStore.get(SOURCE_ID, type) ?: sinceEpochMs
                do {
                    val request = SourceChangeRequest(
                        recordTypes = setOf(type),
                        sinceEpochMs = nextWatermark,
                        cursor = cursor
                    )
                    var page: XiaomiParsedPage
                    try {
                        page = api.fetch(session, request)
                    } catch (expired: XiaomiAuthFailure.ReauthenticationRequired) {
                        session = api.refresh(session)
                        vault.write(SOURCE_ID, session)
                        page = api.fetch(session, request)
                    }
                    val pageReport = writer.apply(page.records, grantedPermissions)
                    report += pageReport
                    if (pageReport.failed > 0) break
                    cursor = page.nextCursor
                    page.watermarkEpochMs?.let { completedWatermark ->
                        nextWatermark = completedWatermark
                    }
                } while (cursor != null)
                if (report.failed == 0) {
                    nextWatermark?.let { watermarkStore.put(SOURCE_ID, type, it) }
                }
            }
            return XiaomiSyncOutcome(report = report)
        } catch (_: XiaomiAuthFailure.ReauthenticationRequired) {
            vault.clear(SOURCE_ID)
            watermarkStore.clear(SOURCE_ID)
            return XiaomiSyncOutcome(
                report = report.copy(
                    failed = report.failed + 1,
                    reasons = report.reasons + "小米登入已失效，請重新掃碼登入"
                ),
                requiresReauthentication = true
            )
        } catch (_: XiaomiAuthFailure.ApiChanged) {
            return XiaomiSyncOutcome(
                report = report.copy(
                    failed = report.failed + 1,
                    reasons = report.reasons + "小米 API 已變更，來源已停止"
                ),
                sourceStopped = true
            )
        }
    }

    companion object {
        const val SOURCE_ID = "xiaomi-health"
    }
}

data class XiaomiSyncOutcome(
    val report: SourceSyncReport,
    val requiresReauthentication: Boolean = false,
    val sourceStopped: Boolean = false
) {
    companion object {
        fun reauthenticationRequired() = XiaomiSyncOutcome(
            report = SourceSyncReport(
                failed = 1,
                reasons = listOf("請先以小米／小米運動健康 App 掃碼登入")
            ),
            requiresReauthentication = true
        )
    }
}
