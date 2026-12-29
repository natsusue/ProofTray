package org.prooftray.app.data

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.cameraSerial
import org.prooftray.app.camera.cameraSerialMatches
import org.prooftray.app.domain.AppSettings

class AppSettingsRepository private constructor(private val app: Application) {
    private val directoryLock = Any()
    private var directoryRevision = 0L
    private val catalog = CatalogDatabase.get(app)
    private val resolver = app.contentResolver
    private val store = SettingsStore(app)
    private val mutableState = MutableStateFlow(store.read())
    val state = mutableState.asStateFlow()
    private val changed = app.packageName + ".CAMERA_SETTINGS_CHANGED"

    init {
        ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra("pid", -1) != Process.myPid()) refresh()
            }
        }, IntentFilter(changed), ContextCompat.RECEIVER_NOT_EXPORTED)
        refresh()
    }

    @Synchronized fun refresh() { mutableState.value = store.read() }

    fun sonyCompletedThrough(source: String, media: String) = store.completedThrough(source, media)

    fun completeSonyDifference(source: String, media: String, utc: Long) {
        store.completedThrough(source, media, utc)
    }

    @Synchronized fun update(change: (AppSettings) -> AppSettings) {
        val (value, committed) = store.update(change)
        mutableState.value = value
        if (committed) app.sendBroadcast(Intent(changed).setPackage(app.packageName).putExtra("pid", Process.myPid()))
    }

    fun hasDirectoryWritePermission(uri: Uri): Boolean = try {
        resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
    } catch (_: SecurityException) { false }

    fun rememberExportDirectory(destination: Uri): Boolean = synchronized(directoryLock) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try { resolver.takePersistableUriPermission(destination, flags) } catch (_: SecurityException) { /* Check the actual grant below. */ }
        val address = destination.toString()
        val writable = hasDirectoryWritePermission(destination)
        replaceExportDirectory(address.takeIf { writable }, address)
        writable
    }

    fun forgetExportDirectory(address: String, onlyIfUnwritable: Boolean = false): Unit = synchronized(directoryLock) {
        if (state.value.lastExportDirectory == address && (!onlyIfUnwritable || !hasDirectoryWritePermission(Uri.parse(address)))) {
            replaceExportDirectory(null, null)
        }
    }

    // Called on IO with directoryLock held. A picker can supply a usable temporary grant even if persistence failed.
    private fun replaceExportDirectory(saved: String?, selected: String?) {
        val previous = state.value.lastExportDirectory
        directoryRevision++
        update { it.copy(lastExportDirectory = saved) }
        if (previous == null || previous == selected) return
        val tree = Uri.parse(previous)
        if (!DocumentsContract.isTreeUri(tree) || tree.pathSegments.size != 2) return
        try {
            val grant = resolver.persistedUriPermissions.find { it.uri == tree } ?: return
            val read = if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0
            val write = if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
            if ((read or write) != 0) catalog.withUnusedExportDirectory(previous) {
                resolver.releasePersistableUriPermission(tree, read or write)
            }
        } catch (error: Exception) { Log.w("ProofTray.Export", "Unable to release the previous directory grant", error) }
    }

    suspend fun exportDirectoryName(address: String): String? = withContext(Dispatchers.IO) {
        val revision = synchronized(directoryLock) {
            if (state.value.lastExportDirectory != address) return@withContext null
            directoryRevision
        }
        // A slow provider lookup must not forget a newly picked tree, even if its URI matches.
        fun forgetIfUnchanged(): Unit = synchronized(directoryLock) {
            if (directoryRevision == revision) forgetExportDirectory(address)
        }
        val tree = Uri.parse(address)
        if (!DocumentsContract.isTreeUri(tree) || !hasDirectoryWritePermission(tree)) {
            forgetIfUnchanged()
            return@withContext null
        }
        try {
            val document = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            resolver.query(document, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else {
                    forgetIfUnchanged()
                    null
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            // A temporarily unavailable provider can recover while its grant remains valid.
            if (error is SecurityException || error is FileNotFoundException || error is IllegalArgumentException) forgetIfUnchanged()
            null
        }
    }

    fun selectCamera(id: String) = update { value ->
        check(value.cameras.any { it.id == id }) { "所选相机已移除" }
        value.copy(selectedCameraId = id)
    }

    fun removeCamera(id: String) = update { value ->
        value.copy(cameras = value.cameras.filterNot { it.id == id }, selectedCameraId = value.selectedCameraId?.takeUnless { it == id })
    }

    fun renameCamera(id: String, alias: String) = update { value ->
        value.copy(cameras = value.cameras.map { if (it.id == id) it.copy(alias = alias.trim()) else it })
    }

    fun markConnected(id: String, serial: String?, sourceId: String) = update { value ->
        val time = System.currentTimeMillis()
        value.copy(cameras = value.cameras.map { camera ->
            if (camera.id != id) return@map camera
            check(cameraSerialMatches(cameraSerial(camera.serial), serial)) { "Wi-Fi 连接的机身与所选相机不符，请重新选择相机" }
            val source = if (sourceId.startsWith("session:")) camera.wifiSourceId else sourceId
            camera.copy(lastConnectedAt = time, serial = serial ?: camera.serial, wifiSourceId = source)
        })
    }

    fun savePairedCamera(make: CameraMake, name: String, controlAddress: String, transferAddress: String = "",
        serial: String = "", knownId: String? = null, nikonWifiSupported: Boolean? = null) = update { value ->
        value.withPairedCamera(make, name, controlAddress, transferAddress, serial, knownId, System.currentTimeMillis(), nikonWifiSupported)
    }

    companion object {
        @Volatile private var instance: AppSettingsRepository? = null
        fun get(context: Context): AppSettingsRepository = instance ?: synchronized(this) {
            instance ?: AppSettingsRepository(context.applicationContext as Application).also { instance = it }
        }
    }
}
