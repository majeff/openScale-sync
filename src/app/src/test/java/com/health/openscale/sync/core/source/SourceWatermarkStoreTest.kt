package com.health.openscale.sync.core.source

import com.health.openscale.sync.core.service.CloudHealthRecordType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SourceWatermarkStoreTest {
    @Test
    fun `incremental request advances only the completed type watermark`() {
        val values = mutableMapOf<String, Long>()
        val store = object : SourceWatermarkStore {
            override fun get(sourceId: String, type: CloudHealthRecordType) =
                values["$sourceId:${type.name}"]

            override fun put(sourceId: String, type: CloudHealthRecordType, epochMs: Long) {
                values["$sourceId:${type.name}"] = epochMs
            }

            override fun clear(sourceId: String) {
                values.keys.removeAll { it.startsWith("$sourceId:") }
            }
        }

        store.put("xiaomi", CloudHealthRecordType.WORKOUT, 200L)

        assertEquals(200L, store.get("xiaomi", CloudHealthRecordType.WORKOUT))
        assertNull(store.get("xiaomi", CloudHealthRecordType.WEIGHT))
    }
}
