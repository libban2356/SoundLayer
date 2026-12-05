package com.soundlayer.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs

private enum class Page { Home, Settings, Entries, About, Licenses }

private val LightMixerColors = lightColorScheme(
    primary = Color(0xFF286647),
    secondaryContainer = Color(0xFFCFE8D8),
    surface = Color(0xFFF7FAF7),
    surfaceContainer = Color(0xFFE9F0EB),
)

@Composable
internal fun SoundLayerNavigation(
    cache: AudioCacheManager,
    openLink: (String) -> Unit,
    home: @Composable (() -> Unit) -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val screenState = rememberSaveableStateHolder()
    val drawerVisible = drawer.isOpen || drawer.targetValue == DrawerValue.Open

    fun openDrawer() {
        if (drawer.targetValue == DrawerValue.Closed) scope.launch { drawer.open() }
    }

    fun navigate(target: Page) {
        page = target
        scope.launch { drawer.close() }
    }

    fun back() {
        if (drawerVisible) {
            scope.launch { drawer.close() }
        } else {
            page = when (page) {
                Page.Home, Page.Settings -> Page.Home
                Page.About, Page.Entries -> Page.Settings
                Page.Licenses -> Page.About
            }
        }
    }

    BackHandler(drawerVisible || page != Page.Home) { back() }
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) MixerColors else LightMixerColors) {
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
                        DrawerDestination(R.string.home, R.drawable.ic_home, page == Page.Home) { navigate(Page.Home) }
                        Spacer(Modifier.weight(1f))
                        HorizontalDivider()
                        DrawerDestination(R.string.settings, R.drawable.ic_settings, page != Page.Home) {
                            navigate(Page.Settings)
                        }
                    }
                }
            },
        ) {
            screenState.SaveableStateProvider(page.name) {
                when (page) {
                    Page.Home -> home(::openDrawer)
                    Page.Settings -> CacheSettingsPage(cache, ::back, { page = Page.Entries }, { page = Page.About })
                    Page.Entries -> CacheEntriesPage(cache, ::back)
                    Page.About -> AboutPage(::back, openLink) { page = Page.Licenses }
                    Page.Licenses -> LicensesPage(::back, openLink)
                }
            }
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
