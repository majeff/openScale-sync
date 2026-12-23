package com.health.openscale.sync.core.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaomiJsonParserTest {
    private val parser = XiaomiJsonParser()

    @Test
    fun `parses workout detail and body composition aliases`() {
        val page = parser.parseChanges(
            """
            {
              "records": [
                {
                  "type": "workout",
                  "id": "workout-1",
                  "updated_at": 1700000000,
                  "start_time": 1700000000000,
                  "end_time": 1700001800000,
                  "workout_type": "outdoor_run",
                  "duration": 1800,
                  "distance_meters": 5000.0,
                  "steps": 6200
                },
                {
                  "type": "workout_detail",
                  "id": "detail-1",
                  "updatedAtEpochMs": 1700000000500,
                  "workout_id": "workout-1",
                  "points": [
                    {
                      "offset_seconds": 1,
                      "heart_rate": 128,
                      "latitude": 25.0,
                      "longitude": 121.5
                    }
                  ]
                },
                {
                  "type": "body_composition",
                  "id": "scale-1",
                  "updatedAtEpochMs": 1700000100000,
                  "time": 1700000100000,
                  "weight": 70.2,
                  "body_fat": 18.5,
                  "raw": { "visceral_fat": 9.0 }
                }
              ],
              "next_cursor": "next-page",
              "watermark_epoch_ms": 1700000100000
            }
            """.trimIndent()
        )

        assertEquals(3, page.records.size)
        assertEquals("next-page", page.nextCursor)
        assertEquals(1_700_000_100_000, page.watermarkEpochMs)
        assertEquals(1_700_000_000_000, (page.records[0] as XiaomiWorkout).updatedAtEpochMs)
        assertEquals(128.0, (page.records[1] as XiaomiWorkoutDetail).points.single().heartRateBpm!!, 0.0)
        val body = page.records[2] as XiaomiBodyMeasurement
        assertEquals(18.5, body.bodyFatPercent!!, 0.0)
        assertEquals(9.0, body.raw.getValue("visceral_fat"), 0.0)
    }

    @Test
    fun `parse keeps deleted records without requiring payload fields`() {
        val page = parser.parseChanges(
            """{
              "records":[{
                "type":"workout",
                "id":"deleted-1",
                "updatedAtEpochMs":1700000000000,
                "deleted":true
              }]
            }"""
        )

        assertTrue(page.records.single().deleted)
        assertNull(page.nextCursor)
    }

    @Test
    fun `client record id is stable across retries`() {
        assertEquals(
            "xiaomi-health:workout:workout-1",
            "workout-1".toStableClientRecordId("workout")
        )
    }
}
