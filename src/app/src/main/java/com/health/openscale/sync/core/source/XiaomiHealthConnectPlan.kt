package com.health.openscale.sync.core.source

import com.health.openscale.sync.core.service.CloudSourceRecord

enum class XiaomiHealthConnectPermission {
    EXERCISE,
    STEPS,
    DISTANCE,
    TOTAL_CALORIES,
    HEART_RATE,
    WEIGHT,
    BODY_FAT,
    BODY_WATER,
    BONE_MASS,
    BASAL_METABOLIC_RATE,
    LEAN_BODY_MASS
}

data class XiaomiHealthConnectWrite(
    val permission: XiaomiHealthConnectPermission,
    val clientRecordId: String,
    val version: Long,
    val sourceId: String,
    val value: CloudSourceRecord
)

data class XiaomiHealthConnectPlan(
    val writes: List<XiaomiHealthConnectWrite>,
    val deletes: List<XiaomiHealthConnectWrite>,
    val skippedPermissions: Set<XiaomiHealthConnectPermission>
)

object XiaomiHealthConnectPlanner {
    fun plan(
        records: List<CloudSourceRecord>,
        grantedPermissions: Set<XiaomiHealthConnectPermission>
    ): XiaomiHealthConnectPlan {
        val candidates = records.flatMap { record ->
            when (record) {
                is XiaomiWorkout -> listOfNotNull(
                    write(record, XiaomiHealthConnectPermission.EXERCISE, "exercise"),
                    record.steps?.let {
                        write(record, XiaomiHealthConnectPermission.STEPS, "steps")
                    },
                    record.distanceMeters?.let {
                        write(record, XiaomiHealthConnectPermission.DISTANCE, "distance")
                    },
                    record.caloriesKcal?.let {
                        write(
                            record,
                            XiaomiHealthConnectPermission.TOTAL_CALORIES,
                            "calories"
                        )
                    }
                )
                is XiaomiWorkoutDetail -> record.points.takeIf { it.isNotEmpty() }?.let {
                    listOf(
                        write(
                            record,
                            XiaomiHealthConnectPermission.HEART_RATE,
                            "heart-rate"
                        )
                    )
                }.orEmpty()
                is XiaomiBodyMeasurement -> listOfNotNull(
                    write(record, XiaomiHealthConnectPermission.WEIGHT, "weight"),
                    record.bodyFatPercent?.let {
                        write(record, XiaomiHealthConnectPermission.BODY_FAT, "body-fat")
                    },
                    record.bodyWaterKg?.let {
                        write(record, XiaomiHealthConnectPermission.BODY_WATER, "body-water")
                    },
                    record.boneMassKg?.let {
                        write(record, XiaomiHealthConnectPermission.BONE_MASS, "bone-mass")
                    },
                    record.basalMetabolicRateKcal?.let {
                        write(
                            record,
                            XiaomiHealthConnectPermission.BASAL_METABOLIC_RATE,
                            "bmr"
                        )
                    },
                    record.leanBodyMassKg?.let {
                        write(
                            record,
                            XiaomiHealthConnectPermission.LEAN_BODY_MASS,
                            "lean-body-mass"
                        )
                    }
                )
                is DeletedXiaomiRecord -> deletedCandidates(record)
                else -> emptyList()
            }
        }
        val skipped = candidates
            .map { it.permission }
            .filterNot { it in grantedPermissions }
            .toSet()
        val allowed = candidates.filter { it.permission in grantedPermissions }
        return XiaomiHealthConnectPlan(
            writes = allowed.filterNot { it.value.deleted },
            deletes = allowed.filter { it.value.deleted },
            skippedPermissions = skipped
        )
    }

    private fun write(
        record: CloudSourceRecord,
        permission: XiaomiHealthConnectPermission,
        kind: String
    ): XiaomiHealthConnectWrite = XiaomiHealthConnectWrite(
        permission = permission,
        clientRecordId = record.sourceId.toStableClientRecordId(kind),
        version = record.updatedAtEpochMs.coerceAtLeast(1L),
        sourceId = record.sourceId,
        value = record
    )

    private fun deletedCandidates(record: DeletedXiaomiRecord): List<XiaomiHealthConnectWrite> {
        val permissionsAndKinds = when (record.type) {
            com.health.openscale.sync.core.service.CloudHealthRecordType.WORKOUT -> listOf(
                XiaomiHealthConnectPermission.EXERCISE to "exercise",
                XiaomiHealthConnectPermission.STEPS to "steps",
                XiaomiHealthConnectPermission.DISTANCE to "distance",
                XiaomiHealthConnectPermission.TOTAL_CALORIES to "calories"
            )
            com.health.openscale.sync.core.service.CloudHealthRecordType.WORKOUT_DETAIL -> listOf(
                XiaomiHealthConnectPermission.HEART_RATE to "heart-rate"
            )
            com.health.openscale.sync.core.service.CloudHealthRecordType.WEIGHT,
            com.health.openscale.sync.core.service.CloudHealthRecordType.BODY_COMPOSITION -> listOf(
                XiaomiHealthConnectPermission.WEIGHT to "weight",
                XiaomiHealthConnectPermission.BODY_FAT to "body-fat",
                XiaomiHealthConnectPermission.BODY_WATER to "body-water",
                XiaomiHealthConnectPermission.BONE_MASS to "bone-mass",
                XiaomiHealthConnectPermission.BASAL_METABOLIC_RATE to "bmr",
                XiaomiHealthConnectPermission.LEAN_BODY_MASS to "lean-body-mass"
            )
        }
        return permissionsAndKinds.map { (permission, kind) -> write(record, permission, kind) }
    }
}
