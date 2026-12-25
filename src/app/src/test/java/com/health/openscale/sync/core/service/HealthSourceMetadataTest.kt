package com.health.openscale.sync.core.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class HealthSourceMetadataTest {
    @Test
    fun serviceEncodingKeepsExternalIdentityFields() {
        val encoded = HealthSourceMetadata(
            platform = "Google Health Connect",
            sourceAppPackage = "com.example.health",
            recordType = "HeartRateRecord",
            externalId = "record:42/sample:3"
        ).encodeService("Health Connect")

        assertTrue(encoded.startsWith("Health Connect?"))
        assertTrue(encoded.contains("platform=Google+Health+Connect"))
        assertTrue(encoded.contains("sourcePackage=com.example.health"))
        assertTrue(encoded.contains("recordType=HeartRateRecord"))
        assertTrue(encoded.contains("externalId=record%3A42%2Fsample%3A3"))
        val external = encoded.substringAfter("externalId=").substringBefore('&')
        assertEquals("record:42/sample:3", URLDecoder.decode(external, "UTF-8"))
    }
}
