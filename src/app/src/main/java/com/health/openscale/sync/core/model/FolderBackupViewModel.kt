package com.health.openscale.sync.core.model

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import com.health.openscale.sync.R

class FolderBackupViewModel(sharedPreferences: SharedPreferences) : ViewModelInterface(sharedPreferences) {
    private val connectedState = mutableStateOf(false)

    override val defaultSyncDirection: SyncDirection get() = SyncDirection.EXPORT
    val connected = connectedState

    fun setConnected(value: Boolean) {
        connectedState.value = value
        setAllPermissionsGranted(value)
        setConnectAvailable(value)
    }

    override fun getName(): String = "Folder Backup"
    override fun getIcon(): Int = R.drawable.ic_drive
}
