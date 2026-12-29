package org.prooftray.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.BluetoothRole
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.ExportPreferences
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PowerProfile
import org.prooftray.app.util.sha256Hex

/** The UI and the camera service edit different fields. Apply each change to the latest row under a SQLite write transaction. */
internal class SettingsStore(private val context: Context) : SQLiteOpenHelper(context, "openbridge-settings.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS settings (id INTEGER PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS cursors (key TEXT PRIMARY KEY, stamp INTEGER NOT NULL)")
        if (db.rawQuery("SELECT id FROM settings WHERE id=1", null).use { it.moveToFirst() }) return
        val legacy = context.getSharedPreferences("app-settings", Context.MODE_PRIVATE).all
        val migrated = migrateSettings(legacy)
        db.execSQL("INSERT INTO settings VALUES (1, ?)", arrayOf(encodeSettings(migrated).toString()))
        for ((key, value) in legacy) {
            if (value is Long && (key.startsWith("sony.start.") || key.startsWith("sony.last."))) setStamp(db, key, value)
        }
        // Keep the original preferences intact. An interrupted migration is rolled back with creation of these tables.
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun read(db: SQLiteDatabase) = db.rawQuery("SELECT value FROM settings WHERE id=1", null).use {
        check(it.moveToFirst()) { "相机设置记录不可用" }
        decodeSettings(JSONObject(it.getString(0)))
    }

    fun read(): AppSettings = read(readableDatabase)

    fun update(change: (AppSettings) -> AppSettings): Pair<AppSettings, Boolean> = write { db ->
        val old = read(db)
        val next = change(old)
        if (next == old) return@write old to false
        val camera = next.selectedCamera
        if (camera != null && next.sonyDifferenceEnabled) {
            val previous = old.cameras.firstOrNull { it.id == camera.id }
            val start = startKey(camera.id)
            if (previous?.sonyImports?.difference != true || stamp(db, start) == null) {
                setStamp(db, start, System.currentTimeMillis())
            }
        }
        val values = ContentValues().apply { put("value", encodeSettings(next).toString()) }
        check(db.update("settings", values, "id=1", null) == 1) { "无法保存相机设置" }
        next to true
    }

    fun completedThrough(source: String, media: String, advance: Long? = null): Long = write { db ->
        val start = startKey(source)
        val since = stamp(db, start) ?: System.currentTimeMillis().also { setStamp(db, start, it) }
        val key = "sony.last." + "$source/$media".toByteArray().sha256Hex()
        val current = maxOf(since, stamp(db, key) ?: 0)
        if (advance != null && advance > current) setStamp(db, key, advance)
        maxOf(current, advance ?: 0)
    }

    private fun startKey(source: String) = "sony.start." + source.toByteArray().sha256Hex()

    private fun stamp(db: SQLiteDatabase, key: String): Long? =
        db.rawQuery("SELECT stamp FROM cursors WHERE key=?", arrayOf(key)).use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun setStamp(db: SQLiteDatabase, key: String, stamp: Long) {
        db.execSQL("INSERT OR REPLACE INTO cursors(key,stamp) VALUES(?,?)", arrayOf<Any>(key, stamp))
    }

    private inline fun <T> write(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try { return block(db).also { db.setTransactionSuccessful() } }
        finally { db.endTransaction() }
    }
}

internal fun migrateSettings(legacy: Map<String, *>): AppSettings {
    val raw = JSONObject()
    legacy.forEach { (key, value) -> if (value is String || value is Boolean || value is Number) raw.put(key, value) }
    var current = decodeSettings(raw)
    if (!raw.has("savedCameras") && legacyCameraKeys.any(legacy::containsKey)) current = current.migrateLegacyCameras(legacy)
    val kind = current.autoKind
    if (current.sonySelected && current.autoDownload) {
        val formats = when (kind) {
            AutoDownloadKind.JPEG -> setOf(MediaFormat.JPEG)
            AutoDownloadKind.RAW -> setOf(MediaFormat.RAW)
            else -> setOf(MediaFormat.JPEG, MediaFormat.RAW)
        }
        current = current.updateSonyImports(checkNotNull(current.selectedCameraId)) {
            when (kind) {
                AutoDownloadKind.SONY_SELECTED -> it.copy(notifications = true)
                AutoDownloadKind.CAMERA_JPEG -> it
                else -> it.copy(difference = true, differenceSize = DownloadVariant.ORIGINAL, formats = formats)
            }
        }
    }
    return if (kind == AutoDownloadKind.SONY_SELECTED || (current.sonySelected && kind != AutoDownloadKind.CAMERA_JPEG)) {
        current.copy(autoDownload = false, autoKind = AutoDownloadKind.CAMERA_JPEG)
    } else current
}

internal fun encodeSettings(value: AppSettings) = JSONObject().apply {
    put("manualVariant", value.manualVariant.name)
    put("autoDownload", value.autoDownload)
    put("autoKind", value.autoKind.name)
    put("powerProfile", value.powerProfile.name)
    put("nikonAuto8Mp", value.nikonAuto8Mp)
    put("nikonStationLocation", value.nikonStationLocation)
    put("keepSonyWifi", value.keepSonyWifi)
    put("keepNikonHotspot", value.keepNikonHotspot)
    put("nikonHotspotImport", value.nikonHotspotImport)
    put("locationSync", value.locationSync)
    put("pairingTimeSync", value.pairingTimeSync)
    put("requestedTimeSync", value.requestedTimeSync)
    put("bluetoothRole", value.bluetoothRole.name)
    put("savedCameras", encodeCameras(value.cameras))
    put("selectedCameraId", value.selectedCameraId)
    put("viewer.autoAdvance", value.viewerAutoAdvance)
    put("export.lastDirectory", value.lastExportDirectory)
    value.exportPreferences.toPreferences().forEach { (key, item) -> put(key, item) }
}

internal fun decodeSettings(raw: JSONObject): AppSettings {
    fun string(key: String) = raw.optString(key).takeIf { it.isNotEmpty() && !raw.isNull(key) }
    fun <T : Enum<T>> option(key: String, values: List<T>, fallback: T) = values.firstOrNull { it.name == string(key) } ?: fallback
    val exports = raw.keys().asSequence().filter { it.startsWith("export.") }.associateWith { raw.opt(it) }
    return AppSettings(
        manualVariant = option("manualVariant", DownloadVariant.entries, DownloadVariant.ORIGINAL),
        autoDownload = raw.optBoolean("autoDownload"), autoKind = option("autoKind", AutoDownloadKind.entries, AutoDownloadKind.CAMERA_JPEG),
        powerProfile = option("powerProfile", PowerProfile.entries, PowerProfile.BALANCED),
        locationSync = raw.optBoolean("locationSync"), pairingTimeSync = raw.optBoolean("pairingTimeSync"),
        requestedTimeSync = raw.optBoolean("requestedTimeSync", true), nikonAuto8Mp = raw.optBoolean("nikonAuto8Mp"),
        nikonStationLocation = raw.optBoolean("nikonStationLocation"), keepSonyWifi = raw.optBoolean("keepSonyWifi"),
        keepNikonHotspot = raw.optBoolean("keepNikonHotspot"), nikonHotspotImport = raw.optBoolean("nikonHotspotImport"),
        bluetoothRole = option("bluetoothRole", BluetoothRole.entries, BluetoothRole.AUTOMATIC),
        exportPreferences = ExportPreferences.fromPreferences(exports), lastExportDirectory = string("export.lastDirectory"),
        viewerAutoAdvance = raw.optBoolean("viewer.autoAdvance"),
        cameras = string("savedCameras")?.let(::decodeCameras) ?: emptyList(), selectedCameraId = string("selectedCameraId")
    )
}
