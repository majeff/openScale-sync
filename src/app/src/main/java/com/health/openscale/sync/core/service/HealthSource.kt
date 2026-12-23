package com.health.openscale.sync.core.service

/**
 * 平台無關的健康資料來源描述；平台 connector 將原始 record 轉成統一模型時填入。
 */
data class HealthSourceMetadata(
    val platform: String,
    val sourceAppPackage: String? = null,
    val recordType: String,
    val externalId: String? = null
)

/** 未來 Google／Xiaomi／Huawei connector 共用的最低識別契約。 */
interface HealthSourceConnector {
    val id: String
    val displayName: String
    val supportedRecordTypes: Set<String>
}

enum class CloudHealthRecordType {
    WORKOUT,
    WORKOUT_DETAIL,
    WEIGHT,
    BODY_COMPOSITION
}

enum class SourceAccountStatus {
    SIGNED_OUT,
    SIGNED_IN,
    REAUTH_REQUIRED,
    SOURCE_DISABLED
}

data class SourceLoginChallenge(
    val challengeId: String,
    val qrValue: String,
    val expiresAtEpochMs: Long
)

data class SourceChangeRequest(
    val recordTypes: Set<CloudHealthRecordType>,
    val sinceEpochMs: Long?,
    val cursor: String? = null,
    val pageLimit: Int = 100
)

data class SourceSyncReport(
    val inserted: Int = 0,
    val updated: Int = 0,
    val deleted: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val reasons: List<String> = emptyList()
) {
    operator fun plus(other: SourceSyncReport) = SourceSyncReport(
        inserted = inserted + other.inserted,
        updated = updated + other.updated,
        deleted = deleted + other.deleted,
        skipped = skipped + other.skipped,
        failed = failed + other.failed,
        reasons = reasons + other.reasons
    )
}

interface CloudHealthSourceConnector : HealthSourceConnector {
    suspend fun accountStatus(): SourceAccountStatus
    suspend fun beginLogin(): SourceLoginChallenge
    suspend fun awaitLogin(challenge: SourceLoginChallenge)
    suspend fun logout()
    suspend fun fetchChanges(request: SourceChangeRequest): CloudSourceChangePage
}

object HealthSourceConnectorFactory {
    const val XIAOMI_ID = "xiaomi-health"
    const val HUAWEI_ID = "huawei-health"

    fun createReservedSources(): Map<String, HealthSourceConnector> = mapOf(
        XIAOMI_ID to ReservedXiaomiConnector
    )
}

private data object ReservedXiaomiConnector : HealthSourceConnector {
    override val id: String = HealthSourceConnectorFactory.XIAOMI_ID
    override val displayName: String = "小米運動健康"
    override val supportedRecordTypes: Set<String> = setOf(
        "workouts",
        "workout_detail",
        "weight",
        "body_composition"
    )
}

data class CloudSourceChangePage(
    val records: List<CloudSourceRecord>,
    val nextCursor: String?,
    val watermarkEpochMs: Long
)

interface CloudSourceRecord {
    val sourceId: String
    val updatedAtEpochMs: Long
    val deleted: Boolean
}
