package com.pockettavern.app.ui.screens.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.pockettavern.app.data.local.inference.OnDeviceModelManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject

data class DownloadedGgufModel(
    val id: String,
    val fileName: String,
    val sizeBytes: Long
)

data class BackupUiState(
    val isExporting: Boolean = false,
    val isImporting: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val ggufModels: List<DownloadedGgufModel> = emptyList(),
    val selectedGgufModelIds: Set<String> = emptySet()
)

@HiltViewModel
class BackupViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val onDeviceModels: OnDeviceModelManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(BackupUiState())
    val uiState: StateFlow<BackupUiState> = _uiState.asStateFlow()

    private val backupDirs = listOf("characters", "chats", "worlds", "backgrounds", "extensions")

    init {
        refreshGgufModels()
    }

    fun refreshGgufModels() {
        viewModelScope.launch(Dispatchers.IO) {
            val models = onDeviceModels.listModels(OnDeviceModelManager.GGUF_EXTS).mapNotNull { model ->
                val path = onDeviceModels.pathFor(model.id, OnDeviceModelManager.GGUF_EXTS) ?: return@mapNotNull null
                val file = File(path)
                DownloadedGgufModel(model.id, file.name, file.length())
            }
            _uiState.update { old ->
                val validIds = models.map { it.id }.toSet()
                old.copy(
                    ggufModels = models,
                    selectedGgufModelIds = old.selectedGgufModelIds.intersect(validIds)
                )
            }
        }
    }

    fun setGgufModelSelected(modelId: String, selected: Boolean) {
        _uiState.update { old ->
            val ids = old.selectedGgufModelIds.toMutableSet()
            if (selected) ids.add(modelId) else ids.remove(modelId)
            old.copy(selectedGgufModelIds = ids)
        }
    }

    fun selectAllGgufModels() {
        _uiState.update { it.copy(selectedGgufModelIds = it.ggufModels.map { model -> model.id }.toSet()) }
    }

    fun clearGgufSelection() {
        _uiState.update { it.copy(selectedGgufModelIds = emptySet()) }
    }

    fun exportSelectedGgufModels(treeUri: Uri) {
        val selected = _uiState.value.ggufModels.filter { it.id in _uiState.value.selectedGgufModelIds }
        if (selected.isEmpty()) {
            _uiState.update { it.copy(error = "Select at least one downloaded GGUF model.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isExporting = true, message = null, error = null) }
            try {
                val count = withContext(Dispatchers.IO) {
                    val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
                    val directoryUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
                    var exported = 0
                    selected.forEach { model ->
                        val sourcePath = onDeviceModels.pathFor(model.id, OnDeviceModelManager.GGUF_EXTS)
                            ?: throw IllegalStateException("${model.fileName} is no longer available.")
                        val source = File(sourcePath)
                        val destinationUri = DocumentsContract.createDocument(
                            context.contentResolver,
                            directoryUri,
                            "application/octet-stream",
                            source.name
                        ) ?: throw IllegalStateException("Could not create ${source.name} in the selected folder.")
                        val copied = context.contentResolver.openOutputStream(destinationUri)?.use { output ->
                            source.inputStream().use { input -> input.copyTo(output, 1024 * 1024) }
                        } ?: throw IllegalStateException("Could not write ${source.name}.")
                        if (copied != source.length()) {
                            throw IllegalStateException("Export incomplete for ${source.name}: copied $copied of ${source.length()} bytes.")
                        }
                        exported++
                    }
                    exported
                }
                _uiState.update { it.copy(isExporting = false, message = "Successfully exported $count GGUF model(s).") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isExporting = false, error = "GGUF export failed: ${e.message}") }
            }
        }
    }

    fun exportBackup(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isExporting = true, error = null) }
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        ZipOutputStream(out).use { zip ->
                            for (dir in backupDirs) {
                                val folder = File(context.filesDir, dir)
                                if (!folder.exists()) continue
                                folder.walkTopDown()
                                    .filter { it.isFile }
                                    .forEach { file ->
                                        val entryName = "${dir}/${file.relativeTo(folder).path}"
                                        zip.putNextEntry(ZipEntry(entryName))
                                        FileInputStream(file).use { it.copyTo(zip) }
                                        zip.closeEntry()
                                    }
                            }
                        }
                    }
                }
                _uiState.update { it.copy(isExporting = false, message = "Backup exported successfully") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isExporting = false, error = "Export failed: ${e.message}") }
            }
        }
    }

    fun importBackup(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isImporting = true, error = null) }
            try {
                withContext(Dispatchers.IO) {
                    val filesDir = context.filesDir.canonicalPath
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        ZipInputStream(input).use { zip ->
                            var entry = zip.nextEntry
                            while (entry != null) {
                                val name = entry.name
                                if (!entry.isDirectory && name.contains("/")) {
                                    val outFile = File(context.filesDir, name)
                                    if (!outFile.canonicalPath.startsWith(filesDir + File.separator)) {
                                        zip.closeEntry()
                                        entry = zip.nextEntry
                                        continue
                                    }
                                    outFile.parentFile?.mkdirs()
                                    outFile.outputStream().use { zip.copyTo(it) }
                                }
                                zip.closeEntry()
                                entry = zip.nextEntry
                            }
                        }
                    }
                }
                _uiState.update { it.copy(isImporting = false, message = "Backup restored. Restart the app to see changes.") }
            } catch (e: Exception) {
                _uiState.update { it.copy(isImporting = false, error = "Import failed: ${e.message}") }
            }
        }
    }

    fun clearMessage() {
        _uiState.update { it.copy(message = null, error = null) }
    }
}
