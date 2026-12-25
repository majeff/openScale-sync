package com.health.openscale.sync.core.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.health.openscale.sync.R
import com.health.openscale.sync.core.datatypes.OpenScaleMeasurement
import com.health.openscale.sync.core.model.FolderBackupViewModel
import com.health.openscale.sync.core.model.ViewModelInterface
import com.health.openscale.sync.core.sync.BackupArchive
import com.health.openscale.sync.gui.components.SyncDirectionSelector
import com.health.openscale.sync.gui.components.UserScopeSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

class FolderBackupService(
    private val context: Context,
    private val preferences: SharedPreferences
) : ServiceInterface(context) {
    private val viewModel = FolderBackupViewModel(preferences)
    private lateinit var folderLauncher: ActivityResultLauncher<Intent>
    private var selectedFolder: Uri? = savedFolder()

    override val isMultiUser: Boolean get() = true
    override val supportsInbound: Boolean get() = true
    override val reconcileAllSnapshotUsers: Boolean get() = true
    override val retryQueueKey: String get() = "folder-backup"
    override fun viewModel(): ViewModelInterface = viewModel
    override fun canExportMeasurement(measurement: OpenScaleMeasurement): Boolean = true

    override suspend fun connect() {
        viewModel.setConnected(hasFolderAccess())
    }

    override suspend fun insert(measurement: OpenScaleMeasurement): SyncResult<Unit> = markChanged()
    override suspend fun update(measurement: OpenScaleMeasurement): SyncResult<Unit> = markChanged()
    override suspend fun delete(userId: Int, date: Date): SyncResult<Unit> = markChanged()
    override suspend fun clear(userId: Int): SyncResult<Unit> = markChanged()
    override suspend fun insertAll(measurements: List<OpenScaleMeasurement>) = BulkResult(measurements)
    override suspend fun updateAll(measurements: List<OpenScaleMeasurement>) = BulkResult(measurements)

    override suspend fun onReconciled(
        current: List<OpenScaleMeasurement>,
        changedUserIds: Set<Int>
    ): SyncResult<Unit> = withContext(Dispatchers.IO) {
        val folder = requireNotNull(selectedFolder.takeIf { hasFolderAccess() }) {
            context.getString(R.string.folder_backup_not_selected)
        }
        val relevant = current.filter { it.userId in changedUserIds }
        val archives = BackupArchive.split(relevant)
        archives.forEach { archive -> writeArchive(folder, archive) }
        removeMissingArchives(folder, archives.mapTo(HashSet()) { it.fileName }, changedUserIds)
        SyncResult.Success(Unit)
    }

    override suspend fun readInbound(userId: Int, sinceMs: Long): List<InboundMeasurement> =
        withContext(Dispatchers.IO) {
            val folder = requireNotNull(selectedFolder.takeIf { hasFolderAccess() }) {
                context.getString(R.string.folder_backup_not_selected)
            }
            listFiles(folder)
                .filter { it.displayName.startsWith("openscale-") && it.displayName.endsWith(".json.gz") }
                .mapNotNull { file ->
                    context.contentResolver.openInputStream(file.uri)?.use { BackupArchive.decode(it.readBytes()) }
                }
                .flatMap(BackupArchive::toMeasurements)
                .filter { it.date.time >= sinceMs }
                .let(BackupArchive::mergeFragments)
                .map { measurement ->
                    InboundMeasurement(
                        timeMs = measurement.date.time,
                        weightKg = null,
                        valuesJson = com.google.gson.Gson().toJson(measurement.values),
                        endMs = measurement.endDate?.time,
                        recordKind = measurement.recordKind,
                        source = measurement.source?.let(HealthSourceMetadata::decodeService),
                        userId = measurement.userId
                    )
                }
        }

    override fun registerActivityResultLauncher(activity: ComponentActivity) {
        super.registerActivityResultLauncher(activity)
        folderLauncher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: return@registerForActivityResult
            val flags = result.data?.flags?.and(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            ) ?: 0
            runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
                .onSuccess {
                    selectedFolder = uri
                    preferences.edit { putString(FOLDER_URI_KEY, uri.toString()) }
                    viewModel.setConnected(true)
                    clearErrorMessage()
                }
                .onFailure { setErrorMessage(it.message ?: context.getString(R.string.folder_backup_selection_failed)) }
        }
    }

    private suspend fun chooseFolder() = withContext(Dispatchers.Main) {
        if (!::folderLauncher.isInitialized) {
            setErrorMessage(context.getString(R.string.folder_backup_picker_unavailable))
            return@withContext
        }
        folderLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        })
    }

    private fun hasFolderAccess(): Boolean {
        val uri = selectedFolder ?: return false
        return context.contentResolver.persistedUriPermissions.any { permission ->
            permission.uri == uri && permission.isReadPermission && permission.isWritePermission
        }
    }

    private fun savedFolder(): Uri? = preferences.getString(FOLDER_URI_KEY, null)?.let(Uri::parse)

    private fun writeArchive(folder: Uri, archive: BackupArchive.Encoded) {
        val existing = listFiles(folder).firstOrNull { it.displayName == archive.fileName }
        // 年度檔未變時不覆寫，避免每次完整同步都讓雲端 provider 更新所有歷史檔案。
        if (existing != null && context.contentResolver.openInputStream(existing.uri)?.use {
                it.readBytes().contentEquals(archive.compressed)
            } == true) return
        val parent = DocumentsContract.buildDocumentUriUsingTree(
            folder,
            DocumentsContract.getTreeDocumentId(folder)
        )
        val document = existing?.uri ?: DocumentsContract.createDocument(
            context.contentResolver,
            parent,
            BackupArchive.MIME_TYPE,
            archive.fileName
        ) ?: throw IllegalStateException(context.getString(R.string.folder_backup_write_failed))
        context.contentResolver.openOutputStream(document, "wt")?.use { output ->
            output.write(archive.compressed)
        } ?: throw IllegalStateException(context.getString(R.string.folder_backup_write_failed))
    }

    private fun removeMissingArchives(folder: Uri, expectedNames: Set<String>, changedUsers: Set<Int>) {
        listFiles(folder).forEach { file ->
            val match = V2_ARCHIVE_FILE.matchEntire(file.displayName) ?: return@forEach
            val userId = match.groupValues[1].toInt()
            if (userId in changedUsers && file.displayName !in expectedNames) {
                val empty = BackupArchive.encode(
                    BackupArchive.Key(userId, match.groupValues[3], match.groupValues[2].toInt()),
                    emptyList()
                )
                writeArchive(folder, empty)
            }
        }
    }

    private data class Child(val uri: Uri, val displayName: String)

    private fun listFiles(folder: Uri): List<Child> {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            folder,
            DocumentsContract.getTreeDocumentId(folder)
        )
        return resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            buildList {
                while (cursor.moveToNext()) {
                    add(Child(DocumentsContract.buildDocumentUriUsingTree(folder, cursor.getString(idIndex)), cursor.getString(nameIndex)))
                }
            }
        }.orEmpty()
    }

    private fun markChanged(): SyncResult<Unit> = SyncResult.Success(Unit)

    @Composable
    override fun ComposeSettings(activity: ComponentActivity) {
        val connected by viewModel.connected
        DetailScaffold(activity = activity) {
            UserScopeSection(true, emptyList(), 0, {}, viewModel.syncEnabled.value)
            Text(stringResource(R.string.folder_backup_disclosure))
            Text(
                stringResource(
                    if (connected) R.string.folder_backup_selected else R.string.folder_backup_not_selected
                )
            )
            SyncDirectionSelector(
                serviceName = viewModel.getName(),
                current = viewModel.syncDirection.value,
                onChange = viewModel::setSyncDirection,
                enabled = viewModel.syncEnabled.value
            )
            Button(
                enabled = viewModel.syncEnabled.value,
                modifier = Modifier.fillMaxWidth(),
                onClick = { activity.lifecycleScope.launch { chooseFolder() } }
            ) { Text(stringResource(R.string.folder_backup_choose)) }
        }
    }

    private companion object {
        const val FOLDER_URI_KEY = "folderBackupTreeUri"
        val V2_ARCHIVE_FILE = Regex("openscale-u(\\d+)-(\\d{4})-(body|vitals|activity|sleep)\\.json\\.gz")
    }
}
