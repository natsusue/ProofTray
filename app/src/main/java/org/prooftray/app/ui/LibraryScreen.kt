package org.prooftray.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.compose.runtime.rememberUpdatedState
import org.prooftray.app.AppLaunch
import org.prooftray.app.AppTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.TextButton
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.ExportVersions
import org.prooftray.app.domain.LibrarySection
import org.prooftray.app.domain.PhotoCollection
import org.prooftray.app.domain.canEdit
import org.prooftray.app.domain.PhotoEditTab
import org.prooftray.app.domain.ExportDialogDraft
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.hasConditions
import org.prooftray.app.domain.ColorLookSettings
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.selectedPhotos
import org.prooftray.app.domain.visiblePhotoIds

private fun PhotoAsset.deletable(): Boolean = downloadState == DownloadState.DOWNLOADED && uri.startsWith("content:")

@Composable
fun LibraryScreen(state: LibraryUiState, actions: LibraryActions, launch: AppLaunch?, onLaunchHandled: (String) -> Unit) {
    CompositionLocalProvider(LocalCameraPreviewRequest provides actions.onRequestPreview,
        LocalOriginalPreview provides actions.onInspectPhoto, LocalPreviewSource provides state.camera.sourceId.takeIf { state.camera.connected },
        LocalCameraSessionGeneration provides state.camera.generation, LocalPhotoGeometryUpdate provides actions.onPreviewGeometry) {
        ProofTrayTheme { LibraryContent(state, actions, launch, onLaunchHandled) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LibraryContent(state: LibraryUiState, actions: LibraryActions, launch: AppLaunch?, onLaunchHandled: (String) -> Unit) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val activeTab = MainTab.entries.find { it.name == route }
    fun push(page: LibraryPage) { nav.navigate(page.name) { launchSingleTop = true } }
    fun back() { nav.popBackStack() }
    fun showTab(tab: MainTab) {
        while (LibraryPage.entries.any { it.name == nav.currentDestination?.route }) {
            if (!nav.popBackStack()) break
        }
        if (nav.currentDestination?.route != tab.name) nav.navigate(tab.name) {
            popUpTo(MainTab.LIBRARY.name) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }
    var taskExports by rememberSaveable { mutableStateOf(false) }
    var taskListVisit by rememberSaveable { mutableIntStateOf(0) }
    var showingFilters by rememberSaveable { mutableStateOf(false) }
    var showingSaveFilter by remember { mutableStateOf(false) }
    var showingSavedFilters by rememberSaveable { mutableStateOf(false) }
    val exportIds = state.exportIds
    var cameraPanel by rememberSaveable { mutableStateOf<CameraPanel?>(null) }
    var openLocation by rememberSaveable { mutableStateOf(false) }
    var registering by rememberSaveable { mutableStateOf(false) }
    fun openCamera(panel: CameraPanel? = null) { cameraPanel = panel; push(LibraryPage.CAMERA) }
    val view = LocalView.current
    val connectionBusy = cameraConnectionSummary(state).busy
    DisposableEffect(view, connectionBusy) {
        val previous = view.keepScreenOn
        view.keepScreenOn = previous || connectionBusy
        onDispose { view.keepScreenOn = previous }
    }
    var cleanup by rememberSaveable { mutableStateOf<CatalogCleanup?>(null) }
    var importedFocus by rememberSaveable { mutableStateOf<String?>(null) }
    var previewId by rememberSaveable { mutableStateOf<String?>(null) }
    val importing = state.browser.collection == PhotoCollection.CAMERA_IMPORT
    var viewerCollection by rememberSaveable { mutableStateOf(PhotoCollection.LIBRARY) }
    val editing = state.editor
    var comparing by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var expandedGroupId by rememberSaveable { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    // Armed by the "选择" button before the first photo is picked; afterwards the selection itself keeps the mode.
    var selectMode by rememberSaveable { mutableStateOf(false) }
    val page = activeTab ?: if (importing) MainTab.IMPORT else MainTab.LIBRARY
    val exports = page == MainTab.LIBRARY && state.browser.librarySection == LibrarySection.EXPORTS
    val exportSource = state.browser.exportSourceId.takeIf { exports }
    val listName = if (exportSource != null) "这张照片的导出" else state.browser.librarySection.label
    fun browseLibrary(section: LibrarySection, source: String? = null) {
        expandedGroupId = null
        selectMode = false
        showTab(MainTab.LIBRARY)
        actions.onSetLibrarySection(section, source)
    }
    fun navigate(destination: MainTab) {
        if (destination == MainTab.LIBRARY) { browseLibrary(LibrarySection.ORIGINALS); return }
        destination.collection?.let(actions.onSetCollection)
        selectMode = false
        showTab(destination)
    }
    LaunchedEffect(route) {
        if (activeTab != null && state.viewerIds.isNotEmpty()) actions.onViewerOrder(emptyList())
        val collection = activeTab?.collection ?: viewerCollection.takeIf { route == LibraryPage.VIEWER.name || route == LibraryPage.COMPARE.name }
        if (collection != null && collection != state.browser.collection) actions.onSetCollection(collection)
    }
    LaunchedEffect(state.selectedIds.isNotEmpty()) { if (state.selectedIds.isNotEmpty()) selectMode = false }
    val originalOf = rememberOriginalState(state)
    val selected = remember(state.assets, state.selectedIds) { state.assets.filter { it.id in state.selectedIds } }
    val canEditSelection = selected.isNotEmpty() && selected.all { it.canEdit }
    fun openEditor(
        target: PhotoEditTab, preferred: PhotoAsset? = null, export: ExportDialogDraft? = null, targets: List<PhotoAsset>? = null
    ) {
        val photos = targets ?: preferred?.let { listOf(it) } ?: selected
        if (photos.isEmpty() || photos.any { !it.canEdit }) return
        val first = preferred ?: photos.first()
        val look = state.look.takeIf { !it.usesLog || photos.all { photo -> photo.format == MediaFormat.RAW } } ?: ColorLookSettings()
        actions.onSetEditor(PhotoEditorState(photos.map { it.id }, first.id, target, look, state.frame, export,
            state.deletedFrameTemplateIds, sessionPhotoIds = state.sessionPhotoIds))
        push(LibraryPage.EDITOR)
    }

    val tiles = remember(state.catalog) { state.catalog.groups.map { it.members.first() } }
    fun openViewer(id: String) {
        val group = state.catalog.groups.find { it.id == expandedGroupId && it.members.any { member -> member.id == id } }
        val ids = group?.members?.map { it.id } ?: if (tiles.any { it.id == id }) tiles.map { it.id } else listOf(id)
        viewerCollection = activeTab?.collection ?: state.browser.collection
        actions.onViewerOrder(ids)
        previewId = id
        push(LibraryPage.VIEWER)
    }
    fun openCompare() {
        viewerCollection = state.browser.collection
        comparing = selected.mapTo(arrayListOf()) { it.id }
        push(LibraryPage.COMPARE)
    }
    val visibleIds = remember(state.catalog) { state.catalog.visiblePhotoIds() }
    val visibleSelected = remember(state.catalog, state.selectedIds) { state.catalog.selectedPhotos(state.selectedIds) }
    val selectedGroup = remember(state.catalog, state.selectedIds) { state.catalog.groups.selectedGroup(state.selectedIds) }
    val grouped = remember(state.catalog, state.collapseStacks) { !state.collapseStacks || state.catalog.groups.hasGroups() }
    val hiddenCount = selected.count { it.id !in visibleIds }
    val canDelete = selected.isNotEmpty() && selected.all { it.deletable() }
    val compareAssets = remember(comparing, state.assets) { comparing.mapNotNull { id -> state.assets.find { it.id == id } } }
    val cached = remember(state.assets) { state.assets.count { it.inImportList } }
    val filtering = state.filter.hasConditions()
    val hasPhotos = state.catalog.groups.isNotEmpty()
    val pendingTasks = state.tasks.count { it.status.taskView() == TaskView.ACTIVE } +
        state.camera.tasks.count { it.taskView() == TaskView.ACTIVE }
    val failedTasks = state.tasks.count { it.status.taskView() == TaskView.FAILED } +
        state.camera.tasks.count { it.taskView() == TaskView.FAILED }
    fun followTarget(target: AppTarget, photoId: String? = null) {
        showingFilters = false
        showingSaveFilter = false
        showingSavedFilters = false
        actions.onSetTagEditIds(null)
        actions.onSetDeleteIds(null)
        cleanup = null
        registering = false
        expandedGroupId = null
        actions.onSetExportSelection(null)
        when (target) {
            AppTarget.PHOTOS -> {
                importedFocus = photoId
                actions.onClearSelection()
                browseLibrary(LibrarySection.ORIGINALS)
            }
            AppTarget.IMPORT_TASKS, AppTarget.EXPORT_TASKS -> {
                taskExports = target == AppTarget.EXPORT_TASKS
                taskListVisit++
                navigate(MainTab.TASKS)
            }
            AppTarget.LOCATION -> { openLocation = true; navigate(MainTab.SETTINGS) }
            AppTarget.ABOUT -> { navigate(MainTab.SETTINGS); push(LibraryPage.ABOUT) }
        }
    }
    fun followNotice(notice: UiNotice) { notice.action?.appTarget()?.let { followTarget(it, notice.photoId) } }
    LaunchedEffect(importedFocus, activeTab) {
        val id = importedFocus ?: return@LaunchedEffect
        if (activeTab != MainTab.LIBRARY) return@LaunchedEffect
        val available = actions.onResolveImportedPhoto(id)
        importedFocus = null
        if (available) openViewer(id)
    }
    LaunchedEffect(launch?.id, route) {
        if (launch != null && route != null && route == nav.currentDestination?.route && route != LibraryPage.EDITOR.name) {
            onLaunchHandled(launch.id)
            followTarget(launch.target, launch.photoId)
        }
    }
    val selecting = page.collection != null && (selected.isNotEmpty() || selectMode)
    val exitSelection = { selectMode = false; actions.onClearSelection() }
    val mainContent: @Composable (MainTab) -> Unit = { tab ->
        BackHandler(enabled = exportSource != null && !selecting) {
            val source = state.assets.find { it.id == exportSource && !it.hiddenFromLibrary && it.downloadState == DownloadState.DOWNLOADED }
            browseLibrary(if (source != null) LibrarySection.ORIGINALS else LibrarySection.EXPORTS)
            source?.id?.let(::openViewer)
        }
        BackHandler(enabled = selecting, onBack = exitSelection)
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { NoticeHost(state, actions, true, ::followNotice, onTasks = tab == MainTab.TASKS) },
            topBar = {
                if (tab.collection != null) TopAppBar(
                    navigationIcon = { if (selecting) IconButton(onClick = exitSelection) { AppIcon(AppGlyph.CLOSE, "清除选择") } },
                    title = {
                        val count = visibleIds.size
                        Column {
                            if (selecting) {
                                Text(if (selected.isEmpty()) "选择照片" else "已选 ${selected.size} 张", fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (hiddenCount > 0) Text("含筛选外 $hiddenCount 张", style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            } else {
                                Text(if (hasPhotos || filtering) "$count 张照片" else tab.title, style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    actions = {
                        if (selecting) {
                            TextButton(onClick = { if (importing) actions.onRemoveFromImport() else actions.onRemoveFromLibrary(false) },
                                enabled = selected.isNotEmpty()) { Text("移出列表") }
                        } else {
                            if (hasPhotos) TextButton(onClick = { selectMode = true }) { Text("选择") }
                            if (hasPhotos || filtering) IconButton(onClick = { showingFilters = true }) {
                                BadgedBox(badge = { if (filtering) Badge() }) {
                                    AppIcon(AppGlyph.FILTER, if (filtering) "调整已应用的筛选" else "筛选照片")
                                }
                            }
                        }
                        Box {
                            IconButton(onClick = { menu = true }) { AppIcon(AppGlyph.MORE, "照片选项") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                val offline = importing && !state.camera.connected && cached > 0
                                if (grouped) DropdownMenuItem(text = { Text(if (state.collapseStacks) "展开分组" else "折叠分组") }, onClick = {
                                    menu = false; actions.onSetCollapseStacks(!state.collapseStacks)
                                })
                                if (offline) DropdownMenuItem(
                                    text = { Text(if (state.browser.showOfflinePreviews) "收起离线预览" else "查看 $cached 张离线预览") },
                                    onClick = { menu = false; actions.onSetOfflinePreviews(!state.browser.showOfflinePreviews) })
                                if (grouped || offline) HorizontalDivider()
                                if (selecting) DropdownMenuItem(text = { Text("筛选照片") }, onClick = { menu = false; showingFilters = true })
                                DropdownMenuItem(text = { Text("已保存的筛选") }, onClick = { menu = false; showingSavedFilters = true })
                                DropdownMenuItem(text = { Text("保存当前筛选") }, enabled = filtering,
                                    onClick = { menu = false; showingSaveFilter = true })
                                HorizontalDivider()
                                if (tab == MainTab.LIBRARY) {
                                    DropdownMenuItem(text = { Text("添加手机照片") }, onClick = { menu = false; actions.onImport() })
                                }
                                DropdownMenuItem(enabled = visibleIds.isNotEmpty(), text = { Text("全选当前结果") }, onClick = {
                                    menu = false
                                    actions.onSelectVisible()
                                    if (grouped && visibleIds.size > state.catalog.groups.size) {
                                        val extra = visibleIds.size - state.catalog.groups.size
                                        actions.onShowNotice("已全选 ${visibleIds.size} 张，含组内 $extra 张")
                                    }
                                })
                                if (tab == MainTab.LIBRARY) DropdownMenuItem(text = { Text("调色与边框管理") },
                                    onClick = { menu = false; push(LibraryPage.COLORS) })
                                HorizontalDivider()
                                DropdownMenuItem(text = {
                                    Text(if (importing) "清空本次选片列表" else "清空${listName}列表", color = MaterialTheme.colorScheme.error)
                                }, onClick = {
                                    menu = false
                                    cleanup = if (importing) CatalogCleanup.IMPORT_LIST else CatalogCleanup.LIBRARY_ALL
                                })
                                if (selecting && (!importing || selected.any { it.deletable() })) {
                                    DropdownMenuItem(text = { Text("删除文件") }, enabled = canDelete,
                                        colors = MenuDefaults.itemColors(textColor = MaterialTheme.colorScheme.error), onClick = {
                                            menu = false
                                            actions.onSetDeleteIds(selected.mapTo(hashSetOf()) { it.id })
                                        })
                                }
                            }
                        }
                    }
                ) else TopAppBar(title = {
                    Text(tab.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
            },
            bottomBar = {
                if (selecting) {
                    Column {
                        if (!importing) EditSessionBar(state, actions, canEditSelection, state.selectedIds) { openEditor(it) }
                        SelectionBar(selected.size, visibleSelected, actions, importing, state.camera.connected, state.camera.catalogBatchSize,
                            state.manualImport.variant, canGrade = canEditSelection, canUngroup = selected.any { it.stackId != null },
                            onExpandGroup = if (selectedGroup != null) ({ expandedGroupId = selectedGroup.id }) else null,
                            onPromote = if (exports) ({ actions.onPromoteExports(state.selectedIds) }) else null,
                            onCompare = { if (selected.size == 1) openViewer(selected.single().id) else openCompare() },
                            onExport = { actions.onSetExportSelection(selected.map { it.id }) },
                            onTags = { actions.onSetTagEditIds(selected.mapTo(hashSetOf()) { it.id }) },
                            onGrade = { openEditor(PhotoEditTab.COLOR) }, onFrame = { openEditor(PhotoEditTab.FRAME) },
                            onCamera = { openCamera() })
                    }
                } else NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 0.dp) {
                    MainTab.entries.forEach { destination ->
                        NavigationBarItem(selected = tab == destination, onClick = { navigate(destination) },
                            label = { Text(destination.title) }, icon = {
                            val tasks = destination == MainTab.TASKS
                            val retry = tasks && pendingTasks == 0 && failedTasks > 0
                            BadgedBox(badge = { if (tasks && pendingTasks > 0) Badge { Text(pendingTasks.toString()) } else if (retry) Badge() }) {
                                AppIcon(destination.glyph, if (retry) "$failedTasks 个任务需重试" else null)
                            }
                        })
                    }
                }
            }
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                LibraryErrorNotice(state, actions)
                when (tab) {
                    MainTab.LIBRARY, MainTab.IMPORT -> PhotoBrowserScreen(state, actions, selecting, originalOf,
                        onLibrarySection = { browseLibrary(it) },
                        onBrowseImport = { navigate(MainTab.IMPORT) }, onCamera = ::openCamera,
                        onRegister = { registering = true }, onFilters = { showingFilters = true },
                        onExpand = { expandedGroupId = it }, onPreview = ::openViewer)
                    MainTab.TASKS -> key(taskListVisit) {
                        TransferScreen(state.transferState(), actions.transfers, taskExports) { taskExports = it }
                    }
                    MainTab.SETTINGS -> SettingsScreen(state, actions, onCamera = ::openCamera,
                        openLocation = openLocation, onLocationOpened = { openLocation = false },
                        onAbout = { push(LibraryPage.ABOUT) }, onManage = { push(LibraryPage.COLORS) })
                }
            }
        }
    }
    val render: @Composable (String) -> Unit = { destination ->
        when (destination) {
            LibraryPage.VIEWER.name -> {
                val viewing = remember(state.assets, state.viewerIds, previewId) {
                    val byId = state.assets.associateBy { it.id }
                    state.viewerIds.ifEmpty { listOfNotNull(previewId) }.mapNotNull(byId::get)
                }
                val versions = remember(state.assets) { ExportVersions(state.assets) }
                if (viewing.isNotEmpty()) {
                    PhotoViewer(viewing, previewId ?: viewing.first().id, state, actions, showNotices = true, onNoticeAction = ::followNotice,
                        detailOf = { originalOf(it).detail }, importing = importing,
                        canImport = { state.camera.connected || (state.manualImport.variant == DownloadVariant.ORIGINAL &&
                            it.downloadState == DownloadState.DOWNLOADED) },
                        onExport = { actions.onSetExportSelection(listOf(it.id)) }, onImport = { actions.onDownloadPhoto(it.id) },
                        onCamera = { openCamera() }, onCompare = ::openCompare,
                        onExpandGroup = if (expandedGroupId == null) ({ id -> expandedGroupId = id; back() }) else null,
                        versionCount = { asset ->
                            if (page == MainTab.LIBRARY && asset.derivedFromId == null) versions.forSource(asset.id).size else 0
                        },
                        onShowVersions = { browseLibrary(LibrarySection.EXPORTS, it.id) },
                        onPromote = if (exports) ({ asset -> actions.onPromoteExports(setOf(asset.id)); back() }) else null,
                        canEdit = { page == MainTab.LIBRARY && it.canEdit }, onEdit = { asset ->
                            openEditor(PhotoEditTab.COLOR, asset)
                        }, onFrame = { asset ->
                            openEditor(PhotoEditTab.FRAME, asset)
                        },
                        onViewInLibrary = { asset -> visibleLibraryPhotoId(state.assets, asset)?.let { followTarget(AppTarget.PHOTOS, it) } },
                        onViewTasks = { followTarget(AppTarget.IMPORT_TASKS) },
                        onDismiss = ::back)
                } else if (!state.isLoading) LaunchedEffect(Unit) { if (nav.currentDestination?.route == destination) back() }
            }
            LibraryPage.COMPARE.name -> {
                if (compareAssets.size in 2..4) CompareDialog(compareAssets, state, actions, true, ::followNotice, ::back)
                else if (!state.isLoading) LaunchedEffect(Unit) { if (nav.currentDestination?.route == destination) back() }
            }
            LibraryPage.EDITOR.name -> {
                val photos = remember(editing, state.assets) {
                    val byId = state.assets.associateBy { it.id }
                    editing?.ids.orEmpty().mapNotNull(byId::get)
                }
                if (editing != null && photos.isNotEmpty()) key(editing) {
                    PhotoEditScreen(photos, editing, state, actions, launch, onLaunchHandled, ::followTarget) { actions.onSetEditor(null); back() }
                } else if (editing == null || !state.isLoading) LaunchedEffect(Unit) {
                    if (nav.currentDestination?.route != destination) return@LaunchedEffect
                    back()
                    actions.onSetEditor(null)
                    actions.onShowNotice("编辑会话已关闭")
                }
            }
            LibraryPage.CAMERA.name -> {
                DisposableEffect(Unit) { onDispose { actions.onStopBleScan() } }
                CameraConnectionPage(state, actions, cameraPanel, true, ::followNotice,
                    onBrowse = { navigate(MainTab.IMPORT) }, onRegister = { registering = true }, onDismiss = ::back)
            }
            LibraryPage.COLORS.name -> ColorManagementScreen(state, actions, true, ::followNotice, ::back)
            LibraryPage.ABOUT.name -> AboutScreen(state, actions, true, ::followNotice, ::back)
            else -> mainContent(restoredMainTab(destination))
        }
    }
    val currentRender by rememberUpdatedState(render)
    NavHost(nav, startDestination = MainTab.LIBRARY.name, enterTransition = { EnterTransition.None }, exitTransition = { ExitTransition.None }) {
        (MainTab.entries.map { it.name } + LibraryPage.entries.map { it.name }).forEach { destination ->
            when (destination) {
                LibraryPage.CAMERA.name, LibraryPage.COLORS.name, LibraryPage.ABOUT.name ->
                    composable(destination, enterTransition = { fadeIn(tween(180)) }, exitTransition = { fadeOut(tween(180)) }) {
                        currentRender(destination)
                    }
                else -> composable(destination) { currentRender(destination) }
            }
        }
    }
    if (showingFilters) FilterDialog(state.filter, actions.onFilterChange) { showingFilters = false }
    if (showingSaveFilter) TextEntryDialog("保存筛选", "名称", onConfirm = actions.onSaveFilter) { showingSaveFilter = false }
    if (showingSavedFilters) SavedFiltersDialog(state, actions) { showingSavedFilters = false }
    state.tagEditIds?.let { ids ->
        val photos = remember(ids, state.assets) { state.assets.filter { it.id in ids } }
        if (photos.isNotEmpty()) key(ids) {
            TagEditorDialog(photos, actions.onEditTags) { actions.onSetTagEditIds(null) }
        } else if (!state.isLoading) LaunchedEffect(ids) { actions.onSetTagEditIds(null) }
    }
    exportIds?.let { ids ->
        val photos = ids.mapNotNull { id -> state.assets.find { it.id == id } }
        ExportDialog(photos, state.look, state.frame, state, actions, state.sessionPhotoIds,
            onChange = { target, choices -> actions.onSetExportSelection(null); openEditor(target, export = choices, targets = photos) },
            onExport = { options, directory -> actions.onExportPhotos(ids.toSet(), options, directory) },
            onDismiss = { actions.onSetExportSelection(null) })
    }
    cleanup?.let { action ->
        CatalogCleanupDialog(action, listName, onConfirm = {
            when (action) {
                CatalogCleanup.IMPORT_LIST -> actions.onClearImportList()
                CatalogCleanup.LIBRARY_ALL -> actions.onRemoveFromLibrary(true)
            }
            cleanup = null
        }) { cleanup = null }
    }
    state.deleteIds?.let { ids ->
        val photos = remember(ids, state.assets) { state.assets.filter { it.id in ids } }
        if (photos.isNotEmpty()) DeletePhotosDialog(photos, onConfirm = {
            actions.onDeletePhotos(photos)
            actions.onSetDeleteIds(null)
        }) { actions.onSetDeleteIds(null) }
        else if (!state.isLoading) LaunchedEffect(ids) { actions.onSetDeleteIds(null) }
    }
    if (activeTab?.collection != null && exportIds == null) {
        state.catalog.groups.find { it.id == expandedGroupId }?.let { group ->
            GroupDialog(group, state.selectedIds, actions.onToggleSelection, originalOf, onPreview = ::openViewer) { expandedGroupId = null }
        }
    }
    CameraRegistrationDialogs(state, actions, registering) { registering = false }
    state.shareProgress?.let { progress ->
        AlertDialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            title = { Text("导出分享副本") }, text = { Text(progress) },
            confirmButton = { TextButton(onClick = actions.onCancelShare) { Text("取消分享") } })
    }
}
