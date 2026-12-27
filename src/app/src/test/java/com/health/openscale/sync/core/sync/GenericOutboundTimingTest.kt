package com.health.openscale.sync.core.sync

import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurementValue
import com.health.openscale.sync.core.datatypes.RecordKind
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class GenericOutboundTimingTest {
    private fun interval(): OpenScaleMeasurement = OpenScaleMeasurement.fromValues(
        7, 2, Date(1700000000000L), "", listOf(
            OpenScaleMeasurementValue(
                "builtin.steps", "Steps", "count", false, 123f
            )
        ), endDate = Date(1700000060000L), recordKind = RecordKind.INTERVAL
    )

    @Test
    fun influxKeepsExistingMetricAndAddsTimingAndIdentity() {
        val sync = InfluxDbSync(
            OkHttpClient(), "http://localhost", false, "", "", "",
            "", "", "", "body"
        )

        val line = sync.toLineProtocol(interval())

        assertTrue(line.contains(",record_kind=INTERVAL"))
        assertTrue(line.contains(" steps=123.0"))
        assertTrue(line.contains("steps__identity=\"builtin.steps\""))
        assertTrue(line.contains("end_date_ms=1700000060000i"))
        assertTrue(line.endsWith("1700000000000000000"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun webhookAddsTimingAndIdentityWithoutRemovingExistingKeys() {
        val sync = WebhookSync(OkHttpClient(), "http://localhost", "")

        val payload = sync.measurementToMap(interval())
        val value = (payload["values"] as List<Map<String, Any>>).single()

        assertEquals("INTERVAL", payload["recordKind"])
        assertTrue(payload.containsKey("endDate"))
        assertEquals("steps", value["key"])
        assertEquals("builtin.steps", value["identity"])
        assertTrue("source is optional", !value.containsKey("source"))
    }
}
