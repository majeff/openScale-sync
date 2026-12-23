package com.health.openscale.sync.core.source

import com.health.openscale.sync.core.service.CloudHealthRecordType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaomiHealthConnectPlanTest {
    @Test
    fun `retry produces stable client ids and monotonic source version`() {
        val workout = XiaomiWorkout(
            sourceId = "workout-42",
            updatedAtEpochMs = 200L,
            startEpochMs = 100L,
            endEpochMs = 150L,
            workoutType = "run",
            durationSeconds = 50,
            distanceMeters = 1_000.0,
            steps = 1_200
        )
        val permissions = setOf(
            XiaomiHealthConnectPermission.EXERCISE,
            XiaomiHealthConnectPermission.DISTANCE,
            XiaomiHealthConnectPermission.STEPS
        )

        val first = XiaomiHealthConnectPlanner.plan(listOf(workout), permissions)
        val second = XiaomiHealthConnectPlanner.plan(listOf(workout), permissions)

        assertEquals(
            first.writes.map { it.clientRecordId },
            second.writes.map { it.clientRecordId }
        )
        assertTrue(first.writes.all { it.version == 200L })
        assertEquals(3, first.writes.size)
    }

    @Test
    fun `records without permission are skipped by type`() {
        val measurement = XiaomiBodyMeasurement(
            sourceId = "weight-1",
            updatedAtEpochMs = 200L,
            timeEpochMs = 100L,
            weightKg = 70.0,
            bodyFatPercent = 20.0,
            bodyWaterKg = 40.0
        )

        val plan = XiaomiHealthConnectPlanner.plan(
            listOf(measurement),
            grantedPermissions = setOf(XiaomiHealthConnectPermission.WEIGHT)
        )

        assertEquals(listOf("xiaomi-health:weight:weight-1"), plan.writes.map { it.clientRecordId })
        assertEquals(
            setOf(
                XiaomiHealthConnectPermission.BODY_FAT,
                XiaomiHealthConnectPermission.BODY_WATER
            ),
            plan.skippedPermissions
        )
    }

    @Test
    fun `delete tombstone plans every possible record kind`() {
        val deleted = DeletedXiaomiRecord(
            sourceId = "workout-1",
            updatedAtEpochMs = 500L,
            type = CloudHealthRecordType.WORKOUT
        )

        val plan = XiaomiHealthConnectPlanner.plan(
            listOf(deleted),
            XiaomiHealthConnectPermission.entries.toSet()
        )

        assertTrue(plan.writes.isEmpty())
        assertEquals(4, plan.deletes.size)
        assertTrue(plan.deletes.all { it.clientRecordId.contains("workout-1") })
    }
}
