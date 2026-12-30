package org.prooftray.app.domain

enum class PhotoEditTab(val label: String) { COLOR("调色"), FRAME("边框") }

data class PhotoEditSession(val look: ColorLookSettings?, val frame: FrameTemplate?)

/** Identity looks have no session effect. A null frame intentionally clears the previous frame. */
fun photoEditSession(look: ColorLookSettings, frame: FrameTemplate?) = PhotoEditSession(look.takeUnless { it.isIdentity }, frame)

data class ExportEffects(val color: Boolean, val frame: Boolean) {
    fun forFormat(format: ExportFormat): ExportEffects =
        if (format == ExportFormat.ORIGINAL || format == ExportFormat.TIFF) ExportEffects(false, false) else this

    fun intersect(other: ExportEffects) = ExportEffects(color && other.color, frame && other.frame)
}

/** Unconfirmed output choices survive an editor detour, but never enter SharedPreferences. */
data class ExportDialogDraft(
    val preferences: ExportPreferences, val color: Boolean? = null, val frame: Boolean? = null, val logGainEv: Float? = null,
    val directory: String? = null
)

fun initialExportDirectory(draft: ExportDialogDraft?, preferences: ExportPreferences, lastDirectory: String?): String? =
    if (draft != null) draft.directory else lastDirectory.takeIf { preferences.destination == ExportDestination.DIRECTORY }

fun defaultExportEffects(look: ColorLookSettings, frame: FrameTemplate?, assets: List<PhotoAsset>) =
    activeEditEffects(look, frame, allowLog = !look.usesLog || assets.all { it.format == MediaFormat.RAW })

internal fun activeEditEffects(look: ColorLookSettings, frame: FrameTemplate?, allowLog: Boolean = true) =
    ExportEffects(!look.isIdentity && look.usage.unavailableReason == null && (!look.usesLog || allowLog), frame != null)

internal fun editSessionScopeNotice(
    targetIds: Set<String>, sessionPhotoIds: Set<String>, effects: ExportEffects, lookName: String? = null, frameName: String? = null
): String? {
    if (!effects.color && !effects.frame) return null
    val unedited = targetIds.count { it !in sessionPhotoIds }
    if (unedited == 0) return null
    val names = listOfNotNull(
        (lookName?.let { "调色「$it」" } ?: "调色").takeIf { effects.color },
        (frameName?.let { "边框「$it」" } ?: "边框").takeIf { effects.frame }
    ).joinToString("和")
    val total = targetIds.size
    return when {
        total == 1 -> "沿用上次的${names}，将应用到当前照片"
        unedited == total -> "沿用上次的${names}，将应用到当前这 $total 张照片"
        else -> "沿用上次的${names}，将一并应用到这 $total 张照片，其中 $unedited 张未单独编辑"
    }
}

fun previousEditWarning(look: ColorLookSettings, frame: FrameTemplate?, effects: ExportEffects,
    assets: List<PhotoAsset>, sessionPhotoIds: Set<String>?): String? {
    if (sessionPhotoIds == null) return null
    val active = effects.intersect(defaultExportEffects(look, frame, assets))
    return editSessionScopeNotice(assets.mapTo(hashSetOf()) { it.id }, sessionPhotoIds, active, look.name, frame?.name)
}

fun validateLutName(value: String): String = value.trim().also {
    require(it.isNotEmpty()) { "名称不能为空" }
    require(it.length <= 80) { "名称不能超过 80 字" }
}
