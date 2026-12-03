package org.prooftray.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.util.UUID

enum class AppTarget { IMPORT_TASKS, EXPORT_TASKS, PHOTOS, ABOUT, LOCATION }

data class AppLaunch(val target: AppTarget, val id: String = UUID.randomUUID().toString(), val photoId: String? = null)

internal fun Intent.appLaunch(): AppLaunch? {
    if ((flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
    val target = when {
        action == "org.prooftray.app.VIEW_IMPORT_TASKS" -> AppTarget.IMPORT_TASKS
        action == "org.prooftray.app.VIEW_PHOTOS" -> AppTarget.PHOTOS
        action == "org.prooftray.app.VIEW_LOCATION" -> AppTarget.LOCATION
        getBooleanExtra("open_about", false) -> AppTarget.ABOUT
        else -> return null
    }
    return AppLaunch(target, getStringExtra("launchId") ?: target.name, getStringExtra("importedPhotoId"))
}

internal fun taskNotificationIntent(context: Context) = appNotificationIntent(context, "org.prooftray.app.VIEW_IMPORT_TASKS", 1)
internal fun locationNotificationIntent(context: Context) = appNotificationIntent(context, "org.prooftray.app.VIEW_LOCATION", 3)
internal fun photoNotificationIntent(context: Context, photoId: String, automatic: Boolean) =
    appNotificationIntent(context, "org.prooftray.app.VIEW_PHOTOS", if (automatic) 4 else 2, photoId)

private fun appNotificationIntent(context: Context, action: String, requestCode: Int, photoId: String? = null): PendingIntent {
    val intent = Intent(context, MainActivity::class.java).setAction(action)
        .putExtra("launchId", UUID.randomUUID().toString()).putExtra("importedPhotoId", photoId)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    return PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}
