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
