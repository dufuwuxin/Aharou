package com.aharou.core.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.aharou.R
import com.aharou.feature.onboarding.presentation.onboardingTarget
import compose.icons.FeatherIcons
import compose.icons.feathericons.Menu
/** Retains the project workspace root beneath routed chats and full-screen utility pages. */
@Composable
fun PrimaryPagesPager(
    route: String?,
    modifier: Modifier = Modifier,
    projects: @Composable () -> Unit,
    onOpenSidebar: () -> Unit = {},
    onRouteChange: (String) -> Unit = {},
    settings: @Composable (config: Boolean, active: Boolean) -> Unit = { _, _ -> },
) {
    val routes = listOf("projects", "config", "settings")
    val routeIndex = routes.indexOf(route)
    val visible = routeIndex >= 0
    val pager = rememberPagerState(initialPage = routeIndex.coerceAtLeast(0)) { routes.size }
    val navigate by rememberUpdatedState(onRouteChange)
    var multiTouch by remember { mutableStateOf(false) }
    LaunchedEffect(route) {
        if (!visible) return@LaunchedEffect
        if (pager.settledPage != routeIndex) pager.scrollToPage(routeIndex)
        snapshotFlow { if (!pager.isScrollInProgress) pager.settledPage else null }
            .distinctUntilChanged().collect { page ->
                if (page != null && routes[page] != route) navigate(routes[page])
            }
    }
    val pageContent: @Composable () -> Unit = {
        HorizontalPager(state = pager, beyondViewportPageCount = 2, key = { routes[it] },
            userScrollEnabled = visible && !multiTouch,
            modifier = Modifier.fillMaxSize().testTag("primary_pages_pager")) { page ->
            val active = visible && pager.currentPage == page
            PrimaryPageLifecycle(active) {
                if (page == 0) projects() else settings(page == 1, active)
            }
        }
    }
    Row(modifier = (if (visible) modifier.fillMaxSize() else Modifier.size(0.dp)).pointerInput(visible) {
        if (!visible) return@pointerInput
        awaitEachGesture {
            var pressed: Boolean
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                multiTouch = event.changes.count { it.pressed } > 1
                pressed = event.changes.any { it.pressed }
            } while (pressed)
            multiTouch = false
        }
    }) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            if (visible && !isExpandedWidth()) {
                Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.CenterStart) {
                    IconButton(onClick = onOpenSidebar, modifier = Modifier.size(48.dp)
                        .onboardingTarget(com.aharou.feature.onboarding.domain.OnboardingStep.ENTER_SETTINGS)
                        .testTag("primary_pages_menu")) {
                        Icon(FeatherIcons.Menu, contentDescription = stringResource(R.string.primary_navigation_open))
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { pageContent() }
        }
    }
}

@Composable
private fun PrimaryPageLifecycle(active: Boolean, content: @Composable () -> Unit) {
    val parent = LocalLifecycleOwner.current
    val owner = remember(parent) { object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    } }
    DisposableEffect(parent, active) {
        fun update() {
            owner.registry.currentState = if (active) parent.lifecycle.currentState
                else minOf(parent.lifecycle.currentState, Lifecycle.State.CREATED)
        }
        val observer = LifecycleEventObserver { _, _ -> update() }
        parent.lifecycle.addObserver(observer)
        update()
        onDispose { parent.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(owner) { onDispose { owner.registry.currentState = Lifecycle.State.DESTROYED } }
    CompositionLocalProvider(LocalLifecycleOwner provides owner, content = content)
}
