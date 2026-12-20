package com.health.openscale.sync.core.service

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.health.openscale.sync.R
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.model.DriveViewModel
import com.health.openscale.sync.core.model.ViewModelInterface
import com.health.openscale.sync.core.sync.DriveArchive
import com.health.openscale.sync.core.sync.DriveSync
import com.health.openscale.sync.gui.components.SyncDirectionSelector
import com.health.openscale.sync.gui.components.UserScopeSection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.Date
import java.util.concurrent.TimeUnit

class GoogleDriveService(
    private val context: Context,
    sharedPreferences: SharedPreferences
) : ServiceInterface(context) {
    private val viewModel = DriveViewModel(sharedPreferences)
    private val authorizationClient = Identity.getAuthorizationClient(context)
    private var accessToken: String? = null
    private lateinit var authorizationLauncher: ActivityResultLauncher<IntentSenderRequest>
    private lateinit var authorizationActivity: ComponentActivity
    private var pendingAuthorization: CompletableDeferred<String?>? = null
    private enum class AuthorizationOutcome { PENDING, GRANTED, CANCELLED, FAILED }
    @Volatile private var authorizationOutcome = AuthorizationOutcome.PENDING
    private val driveSync = DriveSync(
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build(),
        { accessToken }
    )

    override val isMultiUser: Boolean get() = true
    override val supportsInbound: Boolean get() = true
    override val reconcileAllSnapshotUsers: Boolean get() = true
    override val retryQueueKey: String get() = "google-drive"
    override fun viewModel(): ViewModelInterface = viewModel

    override suspend fun connect() {
        authorize(interactive = false)
    }

    override suspend fun insert(measurement: OpenScaleMeasurement): SyncResult<Unit> = markChanged()
    override suspend fun update(measurement: OpenScaleMeasurement): SyncResult<Unit> = markChanged()
    override suspend fun delete(userId: Int, date: Date): SyncResult<Unit> = markChanged()
    override suspend fun clear(userId: Int): SyncResult<Unit> = markChanged()

    override suspend fun insertAll(measurements: List<OpenScaleMeasurement>): BulkResult =
        BulkResult(measurements)

    override suspend fun updateAll(measurements: List<OpenScaleMeasurement>): BulkResult =
        BulkResult(measurements)

    override suspend fun onReconciled(
        current: List<OpenScaleMeasurement>,
        changedUserIds: Set<Int>
    ): SyncResult<Unit> {
        if (accessToken.isNullOrBlank()) {
            authorize(interactive = ::authorizationLauncher.isInitialized)
        }
        if (accessToken.isNullOrBlank()) {
            if (authorizationOutcome in setOf(AuthorizationOutcome.CANCELLED, AuthorizationOutcome.FAILED)) {
                viewModel.setSyncEnabled(false)
            }
            return SyncResult.Failure(SyncResult.ErrorType.PERMISSION_DENIED, context.getString(R.string.drive_not_authorized))
        }
        val relevant = current.filter { it.userId in changedUserIds }
        driveSync.reconcile(DriveArchive.split(relevant), changedUserIds)
        return SyncResult.Success(Unit)
    }

    override fun postReconcileFailure(error: Exception): SyncResult<Unit> =
        SyncResult.Failure(SyncResult.ErrorType.API_ERROR, error.message, error)

    override suspend fun readInbound(userId: Int, sinceMs: Long): List<InboundMeasurement> {
        if (accessToken.isNullOrBlank()) authorize(interactive = false)
        val measurements = driveSync.downloadArchives().flatMap(DriveArchive::toMeasurements)
            .filter { it.date.time >= sinceMs }
        return DriveArchive.mergeFragments(measurements).map { measurement ->
            InboundMeasurement(
                timeMs = measurement.date.time,
                weightKg = null,
                valuesJson = com.google.gson.Gson().toJson(measurement.values),
                userId = measurement.userId
            )
        }
    }

    override fun registerActivityResultLauncher(activity: ComponentActivity) {
        super.registerActivityResultLauncher(activity)
        authorizationActivity = activity
        authorizationLauncher = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            viewModel.setAuthorizing(false)
            try {
                val data = if (result.resultCode == android.app.Activity.RESULT_OK) result.data else null
                val authorization = if (data != null) authorizationClient.getAuthorizationResultFromIntent(data) else null
                accessToken = authorization?.accessToken
                authorizationOutcome = if (!accessToken.isNullOrBlank()) AuthorizationOutcome.GRANTED
                    else if (result.resultCode == android.app.Activity.RESULT_CANCELED) AuthorizationOutcome.CANCELLED
                    else AuthorizationOutcome.FAILED
                viewModel.setConnected(authorizationOutcome == AuthorizationOutcome.GRANTED)
                pendingAuthorization?.complete(accessToken)
                pendingAuthorization = null
                if (authorizationOutcome != AuthorizationOutcome.GRANTED) {
                    setErrorMessage(context.getString(R.string.drive_not_authorized))
                }
            } catch (error: ApiException) {
                authorizationOutcome = AuthorizationOutcome.FAILED
                viewModel.setConnected(false)
                pendingAuthorization?.completeExceptionally(error)
                pendingAuthorization = null
                setErrorMessage(error.message ?: context.getString(R.string.drive_not_authorized))
            }
        }
    }

    suspend fun authorizeInteractively() {
        authorizationOutcome = AuthorizationOutcome.PENDING
        val ok = runCatching { authorize(interactive = true); !accessToken.isNullOrBlank() }
            .onFailure { error ->
                authorizationOutcome = AuthorizationOutcome.FAILED
                setErrorMessage(error.message ?: context.getString(R.string.drive_not_authorized))
            }.getOrDefault(false)
        if (!ok && authorizationOutcome in setOf(AuthorizationOutcome.CANCELLED, AuthorizationOutcome.FAILED)) {
            viewModel.setSyncEnabled(false)
        }
    }

    private suspend fun authorize(interactive: Boolean = true) {
        if (accessToken != null) return
        if (interactive && !::authorizationLauncher.isInitialized) {
            throw IllegalStateException(context.getString(R.string.drive_open_settings_to_authorize))
        }
        viewModel.setAuthorizing(true)
        val deferred = CompletableDeferred<String?>()
        authorizationClient.authorize(
            AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(APP_DATA_SCOPE)))
                .build()
        ).addOnSuccessListener { result ->
            if (result.hasResolution()) {
                val intent = result.pendingIntent
                if (interactive && ::authorizationLauncher.isInitialized && intent != null) {
                    pendingAuthorization = deferred
                    authorizationActivity.lifecycleScope.launch {
                        authorizationLauncher.launch(IntentSenderRequest.Builder(intent.intentSender).build())
                    }
                } else {
                    authorizationOutcome = AuthorizationOutcome.PENDING
                    viewModel.setAuthorizing(false)
                    deferred.complete(null)
                }
            } else {
                accessToken = result.accessToken
                authorizationOutcome = if (accessToken.isNullOrBlank()) AuthorizationOutcome.FAILED
                    else AuthorizationOutcome.GRANTED
                viewModel.setConnected(authorizationOutcome == AuthorizationOutcome.GRANTED)
                viewModel.setAuthorizing(false)
                deferred.complete(accessToken)
            }
        }.addOnFailureListener { error ->
            authorizationOutcome = AuthorizationOutcome.FAILED
            viewModel.setConnected(false)
            viewModel.setAuthorizing(false)
            deferred.completeExceptionally(error)
            setErrorMessage(error.message ?: context.getString(R.string.drive_not_authorized))
        }
        deferred.await()
    }

    private fun markChanged(): SyncResult<Unit> = SyncResult.Success(Unit)

    @Composable
    override fun ComposeSettings(activity: ComponentActivity) {
        val connected by viewModel.connected
        val authorizing by viewModel.authorizing
        DetailScaffold(activity = activity) {
            UserScopeSection(true, emptyList(), 0, {}, viewModel.syncEnabled.value)
            Text(stringResource(R.string.drive_appdata_scope_disclosure))
            SyncDirectionSelector(
                serviceName = viewModel.getName(),
                current = viewModel.syncDirection.value,
                onChange = viewModel::setSyncDirection,
                enabled = viewModel.syncEnabled.value
            )
            Button(
                enabled = viewModel.syncEnabled.value && !authorizing,
                modifier = Modifier.fillMaxWidth(),
                onClick = { activity.lifecycleScope.launch { authorizeInteractively() } }
            ) {
                Text(stringResource(if (connected) R.string.drive_reauthorize else R.string.drive_authorize))
            }
        }
    }

    private companion object {
        const val APP_DATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    }
}
