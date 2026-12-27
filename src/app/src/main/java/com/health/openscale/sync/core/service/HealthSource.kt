package com.health.openscale.sync.core.service

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 平台無關的健康資料來源描述；平台 connector 將原始 record 轉成統一模型時填入。
 */
data class HealthSourceMetadata(
    val platform: String,
    val sourceAppPackage: String? = null,
    val recordType: String,
    val externalId: String? = null
) {
    fun encodeService(name: String): String {
        val fields = listOf(
            "platform" to platform,
            "sourcePackage" to sourceAppPackage,
            "recordType" to recordType,
            "externalId" to externalId,
        ).filter { !it.second.isNullOrBlank() }
        if (fields.isEmpty()) return name
        return name + fields.joinToString("&", prefix = "?") { (key, value) ->
            "${enc(key)}=${enc(value!!)}"
        }
    }

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        /** 從 openScale provider 的可查詢 source 字串還原 connector metadata。 */
        fun decodeService(source: String): HealthSourceMetadata? {
            val query = source.substringAfter('?', missingDelimiterValue = "").substringBefore(" (")
            if (query.isBlank()) return null
            val fields = query.split('&').mapNotNull { pair ->
                val key = pair.substringBefore('=', "")
                val value = pair.substringAfter('=', "")
                if (key.isBlank() || value.isBlank()) null else {
                    URLDecoder.decode(key, Charsets.UTF_8.name()) to
                        URLDecoder.decode(value, Charsets.UTF_8.name())
                }
            }.toMap()
            return HealthSourceMetadata(
                platform = fields["platform"] ?: return null,
                sourceAppPackage = fields["sourcePackage"],
                recordType = fields["recordType"] ?: return null,
                externalId = fields["externalId"],
            )
        }
    }
}

enum class ConnectorDirection {
    IMPORT,
    EXPORT,
    BIDIRECTIONAL,
}

data class HealthRecordMapping(
    val recordType: String,
    val identities: Set<String>,
    val directions: Set<ConnectorDirection> = setOf(ConnectorDirection.BIDIRECTIONAL),
)

data class HealthSourceCapabilities(
    val platformId: String,
    val displayName: String,
    val recordMappings: Set<HealthRecordMapping>,
    val supportsAuthorization: Boolean,
    val settingsEntry: Boolean,
) {
    val supportedRecordTypes: Set<String> get() = recordMappings.mapTo(linkedSetOf()) { it.recordType }
}

/** 健康平台 connector 的識別、方向、record mapping 與 UI/授權契約。 */
interface HealthSourceConnector {
    val capabilities: HealthSourceCapabilities

    val id: String get() = capabilities.platformId
    val displayName: String get() = capabilities.displayName
    val supportedRecordTypes: Set<String> get() = capabilities.supportedRecordTypes
}
