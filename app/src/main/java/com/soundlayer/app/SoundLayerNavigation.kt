package com.soundlayer.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private enum class Page { Home, Downloads, Tasks, History, Settings, Entries, About, Licenses }

@Composable
internal fun SoundLayerNavigation(
    cache: AudioCacheManager,
    library: AudioLibrary,
    manager: AudioDownloadManager,
    engine: MixerEngine?,
    theme: AppTheme,
    onThemeChanged: (AppTheme) -> Unit,
    openLink: (String) -> Unit,
    home: @Composable (AudioLibraryState, () -> Unit, (String) -> Unit) -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var focusedTask by rememberSaveable { mutableStateOf<String?>(null) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val screenState = rememberSaveableStateHolder()
    val drawerVisible = drawer.isOpen || drawer.targetValue == DrawerValue.Open
    val audio by library.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val permissionRequested by manager.permissionRequested.collectAsStateWithLifecycle()
    var permissionLaunched by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        permissionLaunched = false
        manager.permissionReturned(it)
    }
    LaunchedEffect(permissionRequested) {
        if (permissionRequested && !permissionLaunched) {
            permissionLaunched = true
            permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }
    var exportKey by rememberSaveable { mutableStateOf<String?>(null) }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val key = exportKey
        exportKey = null
        val uri = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK }
        if (uri != null && key != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    library.export(library.state.value.downloads.firstOrNull { it.source.key == key }, uri)
                }
                manager.feedback(R.string.download_exported)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                manager.feedback(storageError(error))
            }
        }
    }

    fun exportAudio(audio: DownloadedAudio) {
        if (exportKey != null) return
        exportKey = audio.source.key
        scope.launch {
            try {
                val format = withContext(Dispatchers.IO) { library.exportFormat(audio) }
                exportPicker.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = format.mime
                    putExtra(Intent.EXTRA_TITLE, downloadFileName(audio.source.name, format))
                })
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                exportKey = null
                manager.feedback(when (error) {
                    is ActivityNotFoundException -> R.string.picker_unavailable
                    is DownloadTransferException -> error.problem.label
                    else -> storageError(error)
                })
            }
        }
    }
    LaunchedEffect(manager, context) {
        manager.messages.collectLatest { snackbar.showSnackbar(context.getString(it)) }
    }

    fun openDrawer() {
        if (drawer.targetValue == DrawerValue.Closed) scope.launch { drawer.open() }
    }

    fun navigate(target: Page) {
        page = target
        scope.launch { drawer.close() }
    }

    fun openTask(key: String) {
        focusedTask = key
        navigate(Page.Tasks)
    }

    fun back() {
        if (drawerVisible) {
            scope.launch { drawer.close() }
        } else {
            page = when (page) {
                Page.Home, Page.Downloads, Page.History, Page.Settings -> Page.Home
                Page.Tasks -> Page.Downloads
                Page.About, Page.Entries -> Page.Settings
                Page.Licenses -> Page.About
            }
        }
    }

    BackHandler(drawerVisible || page != Page.Home) { back() }
    ModalNavigationDrawer(
        modifier = Modifier.fillMaxSize().pointerInput(drawerVisible, page) {
            if (drawerVisible) return@pointerInput
            val edge = 28.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val fromEdge = down.position.x <= edge
                if (!fromEdge && page != Page.Home) return@awaitEachGesture
                val slop = viewConfiguration.touchSlop
                val distance = if (fromEdge) slop else maxOf(slop, 40.dp.toPx())
                while (true) {
                    // The main pass lets sliders and scrolling children claim the gesture first.
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                        ?: return@awaitEachGesture
                    if (!change.pressed || change.isConsumed) return@awaitEachGesture
                    val offset = change.position - down.position
                    if (offset.x < -slop || abs(offset.y) > maxOf(slop, abs(offset.x))) {
                        return@awaitEachGesture
                    }
                    if (offset.x > distance && offset.x > abs(offset.y)) {
                        change.consume()
                        openDrawer()
                        return@awaitEachGesture
                    }
                }
            }
        },
        drawerState = drawer,
        gesturesEnabled = drawerVisible,
        drawerContent = {
            ModalDrawerSheet {
                Column(Modifier.fillMaxHeight().padding(horizontal = 12.dp, vertical = 12.dp)) {
                    Text(stringResource(R.string.app_name), Modifier.padding(16.dp),
                        style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                    DrawerDestination(R.string.home, R.drawable.ic_home, page == Page.Home) { navigate(Page.Home) }
                    DrawerDestination(R.string.downloads, R.drawable.ic_download,
                        page == Page.Downloads || page == Page.Tasks) { navigate(Page.Downloads) }
                    DrawerDestination(R.string.history, R.drawable.ic_history, page == Page.History) { navigate(Page.History) }
                    Spacer(Modifier.weight(1f))
                    HorizontalDivider()
                    DrawerDestination(R.string.settings, R.drawable.ic_settings,
                        page in setOf(Page.Settings, Page.Entries, Page.About, Page.Licenses)) {
                        navigate(Page.Settings)
                    }
                }
            }
        },
    ) {
        Box(Modifier.fillMaxSize()) {
            screenState.SaveableStateProvider(page.name) {
                when (page) {
                    Page.Home -> home(audio, ::openDrawer, ::openTask)
                    Page.Downloads -> DownloadsPage(audio, engine, manager, ::openDrawer, ::exportAudio) {
                        focusedTask = null
                        navigate(Page.Tasks)
                    }
                    Page.Tasks -> DownloadTasksPage(audio, manager, focusedTask, ::back)
                    Page.History -> HistoryPage(audio, cache, library, manager, engine, ::openDrawer, ::openTask)
                    Page.Settings -> CacheSettingsPage(cache, audio.bytes, library.storage, manager, theme, onThemeChanged, ::back,
                        { page = Page.Entries }, { page = Page.About })
                    Page.Entries -> CacheEntriesPage(cache, ::back)
                    Page.About -> AboutPage(::back, openLink) { page = Page.Licenses }
                    Page.Licenses -> LicensesPage(::back, openLink)
                }
            }
            val bottom = when (page) {
                Page.Home -> 144.dp
                Page.Downloads -> 110.dp
                else -> 0.dp
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = bottom))
        }
    }
}

@Composable
private fun DrawerDestination(label: Int, icon: Int, selected: Boolean, onClick: () -> Unit) {
    NavigationDrawerItem(
        label = { Text(stringResource(label)) },
        icon = { Icon(painterResource(icon), contentDescription = null) },
        selected = selected,
        onClick = onClick,
    )
}
