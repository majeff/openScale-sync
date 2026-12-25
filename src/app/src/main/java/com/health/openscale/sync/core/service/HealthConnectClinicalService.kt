/*
 * Copyright (C) 2026 openScale contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.health.openscale.sync.core.service

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.lifecycle.lifecycleScope
import com.health.openscale.sync.R
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.datatypes.OpenScaleUser
import com.health.openscale.sync.core.model.ViewModelInterface
import com.health.openscale.sync.core.model.SyncDirection
import com.health.openscale.sync.core.sync.HealthConnectClinicalSync
import com.health.openscale.sync.core.work.PeriodicSyncWorker
import com.health.openscale.sync.gui.components.SyncConnectButton
import com.health.openscale.sync.gui.components.SyncDirectionSelector
import com.health.openscale.sync.gui.components.UserScopeSection
import com.health.openscale.sync.gui.components.LocalSnackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Date

internal enum class ClinicalCategory {
    BLOOD_PRESSURE,
    BLOOD_GLUCOSE
}

private class PressureViewModel(prefs: SharedPreferences) : ViewModelInterface(prefs) {
    override fun getName() = "Health Connect Blood Pressure"
    override fun getIcon() = R.drawable.ic_health_connect
    override val defaultSyncDirection: SyncDirection get() = SyncDirection.IMPORT
}

private class GlucoseViewModel(prefs: SharedPreferences) : ViewModelInterface(prefs) {
    override fun getName() = "Health Connect Blood Glucose"
    override fun getIcon() = R.drawable.ic_health_connect
    override val defaultSyncDirection: SyncDirection get() = SyncDirection.EXPORT
}

internal abstract class HealthConnectClinicalService(
    private val context: Context,
    private val prefs: SharedPreferences,
    private var client: HealthConnectClient?,
    private val category: ClinicalCategory
) : ServiceInterface(context), HealthSourceConnector {
    override val capabilities = HealthSourceCapabilities(
        platformId = "google-health-connect-${category.name.lowercase()}",
        displayName = "Google Health Connect",
        recordMappings = setOf(
            HealthRecordMapping(
                recordType = when (category) {
                    ClinicalCategory.BLOOD_PRESSURE -> "BloodPressureRecord"
                    ClinicalCategory.BLOOD_GLUCOSE -> "BloodGlucoseRecord"
                },
                identities = when (category) {
                    ClinicalCategory.BLOOD_PRESSURE -> setOf(
                        "builtin.systolic_pressure", "builtin.diastolic_pressure"
                    )
                    ClinicalCategory.BLOOD_GLUCOSE -> setOf(
                        "builtin.blood_glucose", "builtin.glucose_meal_context"
                    )
                }
            )
        ),
        supportsAuthorization = true,
        settingsEntry = true
    )
    private lateinit var permissionLauncher: ActivityResultLauncher<Set<String>>
    private var historyReadAvailable by mutableStateOf(false)
    private var historyReadGranted by mutableStateOf(false)
    private var backgroundReadAvailable by mutableStateOf(false)
    private var backgroundReadGranted by mutableStateOf(false)
    private val vm: ViewModelInterface = when (category) {
        ClinicalCategory.BLOOD_PRESSURE -> PressureViewModel(prefs)
        ClinicalCategory.BLOOD_GLUCOSE -> GlucoseViewModel(prefs)
    }
    private fun clinicalSync(client: HealthConnectClient) = HealthConnectClinicalSync(
        client, context.getSharedPreferences("health_connect_clinical_versions", Context.MODE_PRIVATE))
    private val identities = when (category) {
        ClinicalCategory.BLOOD_PRESSURE -> setOf("builtin.systolic_pressure", "builtin.diastolic_pressure")
        ClinicalCategory.BLOOD_GLUCOSE -> setOf("builtin.blood_glucose", "builtin.glucose_meal_context")
    }
    private val writePermission = when (category) {
        ClinicalCategory.BLOOD_PRESSURE -> HealthPermission.getWritePermission(BloodPressureRecord::class)
        ClinicalCategory.BLOOD_GLUCOSE -> HealthPermission.getWritePermission(BloodGlucoseRecord::class)
    }
    private val readPermission = when (category) {
        ClinicalCategory.BLOOD_PRESSURE -> HealthPermission.getReadPermission(BloodPressureRecord::class)
        ClinicalCategory.BLOOD_GLUCOSE -> HealthPermission.getReadPermission(BloodGlucoseRecord::class)
    }

    override fun viewModel(): ViewModelInterface = vm
    override val supportsInbound: Boolean get() = true
    override val exportsUnchangedImports: Boolean get() = false

    override fun outboundRecordIds(measurement: OpenScaleMeasurement): Set<String> = when (category) {
        ClinicalCategory.BLOOD_PRESSURE -> if (measurement.values.any {
            it.identity in setOf("builtin.systolic_pressure", "builtin.diastolic_pressure")
        }) setOf("${measurement.id}_blood_pressure") else emptySet()
        ClinicalCategory.BLOOD_GLUCOSE -> if (measurement.values.any {
            it.identity == "builtin.blood_glucose"
        }) setOf("${measurement.id}_blood_glucose") else emptySet()
    }
    override val skipUnchangedUpdates: Boolean get() = true
    override fun canExportMeasurement(measurement: OpenScaleMeasurement) = true
    override fun isCategoryAbsent(measurement: OpenScaleMeasurement) =
        measurement.values.none { it.identity in identities }

    override fun hasDurableImportOrigin(m: OpenScaleMeasurement): Boolean =
        if (category == ClinicalCategory.BLOOD_PRESSURE) {
            m.values.any { it.identity in identities && isOwnImportSource(it.source) }
        } else super.hasDurableImportOrigin(m)

    override fun fingerprintMeasurement(measurement: OpenScaleMeasurement) =
        OpenScaleMeasurement.fromValues(
            measurement.id, measurement.userId, measurement.date, measurement.username,
            measurement.values.filter { it.identity in identities }, measurement.source
        )

    internal fun requiredPermissions(): Set<String> = buildSet {
        if (exportEnabled()) add(writePermission)
        if (importEnabled()) add(readPermission)
    }

    private fun needsBackgroundPermission(): Boolean = importEnabled() && backgroundReadAvailable &&
        prefs.getBoolean(PeriodicSyncWorker.PREF_KEY, false)

    internal fun permissionsToRequest(): Set<String> = buildSet {
        addAll(requiredPermissions())
        if (importEnabled() && historyReadAvailable) add(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
        if (needsBackgroundPermission()) add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
    }

    override suspend fun connect() {
        if (client == null && HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE) {
            client = HealthConnectClient.getOrCreate(context)
        }
        val current = client
        vm.setConnectAvailable(current != null)
        fun featureAvailable(feature: Int): Boolean = if (current != null && supportsInbound) {
            try {
                current.features.getFeatureStatus(feature) ==
                    HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Health Connect feature query failed: %d", feature)
                false
            }
        } else false
        historyReadAvailable = featureAvailable(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)
        backgroundReadAvailable = featureAvailable(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)
        val granted = current?.permissionController?.getGrantedPermissions().orEmpty()
        historyReadGranted = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted
        backgroundReadGranted = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted
        vm.setAllPermissionsGranted(current != null && granted.containsAll(requiredPermissions()))
    }

    private suspend fun permission(permission: String): SyncResult<Unit> = try {
        val current = client ?: return SyncResult.Failure(
            SyncResult.ErrorType.API_ERROR, "Health Connect is not available")
        if (permission in current.permissionController.getGrantedPermissions()) SyncResult.Success(Unit)
        else SyncResult.Failure(SyncResult.ErrorType.PERMISSION_DENIED, "Health Connect permission not granted: $permission")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "Health Connect permission check failed", e)
    }

    private suspend fun requireFieldOrigins(): SyncResult<Unit> {
        if (category != ClinicalCategory.BLOOD_PRESSURE) return SyncResult.Success(Unit)
        return try {
            val version = withContext(Dispatchers.IO) { openScaleDataService.getApiVersion() }
            if (version != null && version >= 7) SyncResult.Success(Unit)
            else SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "Blood pressure sync requires openScale provider API 7")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncResult.Failure(SyncResult.ErrorType.API_ERROR, "Cannot check openScale provider version", e)
        }
    }

    override suspend fun insert(measurement: OpenScaleMeasurement): SyncResult<Unit> {
        val originSupport = requireFieldOrigins()
        if (originSupport is SyncResult.Failure) return originSupport
        val result = permission(writePermission)
        if (result is SyncResult.Failure) return result
        val sync = clinicalSync(checkNotNull(client))
        return when (category) {
            ClinicalCategory.BLOOD_PRESSURE -> sync.writeBloodPressure(measurement)
            ClinicalCategory.BLOOD_GLUCOSE -> sync.writeBloodGlucose(measurement)
        }
    }

    override suspend fun update(measurement: OpenScaleMeasurement) = insert(measurement)

    override suspend fun deleteMeasurement(measurementId: Int, userId: Int, date: Date): SyncResult<Unit> {
        val result = permission(writePermission)
        if (result is SyncResult.Failure) return result
        val sync = clinicalSync(checkNotNull(client))
        return when (category) {
            ClinicalCategory.BLOOD_PRESSURE -> sync.deleteBloodPressure(measurementId)
            ClinicalCategory.BLOOD_GLUCOSE -> sync.deleteBloodGlucose(measurementId)
        }
    }

    override suspend fun delete(userId: Int, date: Date) =
        SyncResult.Failure(SyncResult.ErrorType.INVALID_DATA, "Clinical deletion requires a measurement ID")

    override suspend fun clear(userId: Int) = clearExportedUser(userId)

    override suspend fun readInbound(userId: Int, sinceMs: Long): List<InboundMeasurement> {
        val originSupport = requireFieldOrigins()
        if (originSupport is SyncResult.Failure) throw IllegalStateException(originSupport.message, originSupport.cause)
        val result = permission(readPermission)
        if (result is SyncResult.Failure) {
            if (result.errorType == SyncResult.ErrorType.PERMISSION_DENIED) {
                throw SecurityException(result.message, result.cause)
            }
            throw IllegalStateException(result.message, result.cause)
        }
        return when (category) {
            ClinicalCategory.BLOOD_PRESSURE -> clinicalSync(checkNotNull(client)).readBloodPressure(context.packageName, sinceMs)
            ClinicalCategory.BLOOD_GLUCOSE -> clinicalSync(checkNotNull(client)).readBloodGlucose(context.packageName, sinceMs)
        }
    }
    override fun registerActivityResultLauncher(activity: ComponentActivity) {
        super.registerActivityResultLauncher(activity)
        permissionLauncher = activity.registerForActivityResult(
            PermissionController.createRequestPermissionResultContract()
        ) {
            activity.lifecycleScope.launch { init() }
        }
    }

    @Composable
    override fun ComposeSettings(activity: ComponentActivity) {
        val vm = viewModel()
        val ready = vm.connectAvailable.value && vm.allPermissionsGranted.value
        val showMessage = LocalSnackbar.current
        var showDisclosure by remember { mutableStateOf(false) }
        var usersUnavailable by remember { mutableStateOf(false) }
        DetailScaffold(
            activity = activity,
            showActions = ready,
            onTest = {
                activity.lifecycleScope.launch {
                    init()
                    if (vm.connectAvailable.value && vm.allPermissionsGranted.value) {
                        showMessage(context.getString(R.string.service_connection_successful))
                    }
                }
            }
        ) {
            val users by produceState(emptyList<OpenScaleUser>()) {
                try {
                    value = withContext(Dispatchers.IO) { openScaleDataService.getUsers() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Cannot load openScale users for %s", vm.getName())
                    usersUnavailable = true
                }
            }
            if (usersUnavailable) Text(stringResource(R.string.clinical_users_unavailable))
            UserScopeSection(
                isMultiUser = false,
                users = users,
                selectedUserId = vm.selectedUserId.value,
                onUserSelected = { vm.setSelectedUserId(it.id) },
                enabled = vm.syncEnabled.value
            )
            if (supportsInbound) {
                SyncDirectionSelector(
                    current = vm.syncDirection.value,
                    onChange = {
                        vm.setSyncDirection(it)
                        activity.lifecycleScope.launch { init() }
                    },
                    enabled = vm.syncEnabled.value,
                    serviceName = vm.getName()
                )
            } else {
                Text(stringResource(R.string.clinical_glucose_bidirectional))
            }
            if (!vm.connectAvailable.value) {
                Text(stringResource(R.string.health_connect_not_available_text))
            } else if (!vm.allPermissionsGranted.value ||
                (importEnabled() && historyReadAvailable && !historyReadGranted) ||
                (needsBackgroundPermission() && !backgroundReadGranted)) {
                if (!vm.allPermissionsGranted.value) {
                    Text(stringResource(R.string.health_connect_permission_not_granted))
                }
                if (importEnabled() && historyReadAvailable && !historyReadGranted) {
                    Text(stringResource(R.string.clinical_pressure_history_permission))
                }
                if (needsBackgroundPermission() && !backgroundReadGranted) {
                    Text(stringResource(R.string.clinical_pressure_background_permission))
                }
                SyncConnectButton(
                    text = stringResource(R.string.health_connect_request_permissions_button),
                    connectingText = stringResource(R.string.health_connect_request_permissions_button),
                    connecting = false,
                    enabled = vm.syncEnabled.value,
                    onClick = { showDisclosure = true }
                )
            }
            if (showDisclosure) {
                AlertDialog(
                    onDismissRequest = { showDisclosure = false },
                    title = { Text(stringResource(R.string.disclosure_title)) },
                    text = {
                        val disclosure = buildList {
                            if (exportEnabled()) add(stringResource(
                                if (category == ClinicalCategory.BLOOD_GLUCOSE)
                                    R.string.clinical_glucose_disclosure_write
                                else R.string.clinical_pressure_disclosure_write
                            ))
                            if (importEnabled()) {
                                add(stringResource(
                                    if (category == ClinicalCategory.BLOOD_GLUCOSE)
                                        R.string.clinical_glucose_disclosure_read
                                    else R.string.clinical_pressure_disclosure_read
                                ))
                                if (historyReadAvailable) add(stringResource(R.string.disclosure_read_history))
                                if (needsBackgroundPermission()) add(stringResource(R.string.clinical_pressure_disclosure_background))
                            }
                        }.joinToString("\n\n")
                        val how = stringResource(R.string.disclosure_how)
                        val linkText = stringResource(R.string.rationale_privacy_link)
                        val url = stringResource(R.string.rationale_privacy_url)
                        Text(buildAnnotatedString {
                            append(disclosure)
                            append("\n\n")
                            append(how)
                            append("\n\n")
                            val start = length
                            append(linkText)
                            addLink(LinkAnnotation.Url(url), start, length)
                        })
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            showDisclosure = false
                            if (::permissionLauncher.isInitialized) permissionLauncher.launch(permissionsToRequest())
                            else setErrorMessage(SyncResult.Failure(
                                SyncResult.ErrorType.API_ERROR, "Permission launcher unavailable"))
                        }) { Text(stringResource(R.string.disclosure_accept)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showDisclosure = false }) {
                            Text(stringResource(R.string.disclosure_decline))
                        }
                    }
                )
            }
        }
    }
}

internal class HealthConnectGlucoseService(
    context: Context,
    prefs: SharedPreferences,
    client: HealthConnectClient? = null
) : HealthConnectClinicalService(context, prefs, client, ClinicalCategory.BLOOD_GLUCOSE)

internal class HealthConnectPressureService(
    context: Context,
    prefs: SharedPreferences,
    client: HealthConnectClient? = null
) : HealthConnectClinicalService(context, prefs, client, ClinicalCategory.BLOOD_PRESSURE)
