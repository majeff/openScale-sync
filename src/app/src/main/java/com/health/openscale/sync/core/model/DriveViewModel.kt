package com.health.openscale.sync.core.model

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import com.health.openscale.sync.R

class DriveViewModel(sharedPreferences: SharedPreferences) : ViewModelInterface(sharedPreferences) {
    private val connectedState = mutableStateOf(false)
    private val authorizingState = mutableStateOf(false)

    override val defaultSyncDirection: SyncDirection get() = SyncDirection.EXPORT

    val connected = connectedState
    val authorizing = authorizingState

    fun setConnected(value: Boolean) {
        connectedState.value = value
        setAllPermissionsGranted(value)
        setConnectAvailable(value)
    }

    fun setAuthorizing(value: Boolean) {
        authorizingState.value = value
    }

    override fun getName(): String = "Google Drive"

    override fun getIcon(): Int = R.drawable.ic_drive
}
