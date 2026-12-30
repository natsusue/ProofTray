package org.prooftray.app.ui

import org.prooftray.app.AppTarget
import org.prooftray.app.domain.PhotoCollection

internal enum class MainTab(val title: String, val glyph: AppGlyph, val collection: PhotoCollection? = null) {
    LIBRARY("图库", AppGlyph.PHOTOS, PhotoCollection.LIBRARY),
    IMPORT("导入", AppGlyph.DOWNLOAD, PhotoCollection.CAMERA_IMPORT),
    TASKS("任务", AppGlyph.TASKS), SETTINGS("设置", AppGlyph.SETTINGS)
}

internal enum class LibraryPage { VIEWER, COMPARE, EDITOR, CAMERA, COLORS, ABOUT }

internal fun UiNoticeAction.appTarget(): AppTarget? = when (this) {
    UiNoticeAction.VIEW_IMPORTS -> AppTarget.IMPORT_TASKS
    UiNoticeAction.VIEW_EXPORTS -> AppTarget.EXPORT_TASKS
    UiNoticeAction.VIEW_PHOTOS -> AppTarget.PHOTOS
    UiNoticeAction.VIEW_LOCATION -> AppTarget.LOCATION
    UiNoticeAction.UNDO_EDIT -> null
}

// Names survive reordering. Every legacy ordinal falls back, including ordinals still valid in the shorter list.
internal fun restoredMainTab(saved: Any?): MainTab = MainTab.entries.firstOrNull { it.name == saved } ?: MainTab.LIBRARY
