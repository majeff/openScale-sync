package com.health.openscale.sync.core.service

import com.google.gson.GsonBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MQTTDateParsingTest {
    @Test
    fun numericDateRemainsCompatible() {
        val json = JSONObject().put("date", 1700000000000L)

        assertEquals(1700000000000L, MQTTService.parseDateMsValue(json, "date"))
    }

    @Test
    fun gsonDateStringRemainsCompatible() {
        val gson = GsonBuilder().setDateFormat("yyyy-MM-dd'T'HH:mmZ").create()
        val date = Date(1700000000000L)
        val serialized = gson.toJsonTree(date).asString
        val json = JSONObject().put("endDate", serialized)

        assertEquals(gson.fromJson(gson.toJson(date), Date::class.java).time,
            MQTTService.parseDateMsValue(json, "endDate"))
    }

    @Test
    fun missingOrInvalidOptionalTimingIsIgnored() {
        val missing = JSONObject()
        val invalid = JSONObject().put("endDate", "not-a-date")

        assertNull(MQTTService.parseDateMsValue(missing, "endDate"))
        assertNull(MQTTService.parseDateMsValue(invalid, "endDate"))
    }
}
