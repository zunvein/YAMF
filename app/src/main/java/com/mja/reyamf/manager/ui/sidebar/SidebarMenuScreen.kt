package com.mja.reyamf.manager.ui.sidebar

import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.IntOffset
import kotlin.math.abs
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.mja.reyamf.R
import com.mja.reyamf.common.model.AppInfo
import com.mja.reyamf.xposed.utils.componentName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SidebarMenuScreen(
    apps: List<AppInfo>,
    isLoading: Boolean,
    isRightSide: Boolean,
    yOffsetPx: Int,
    edgeMarginPx: Int,
    panelWidthDp: Int,
    panelHeightDp: Int,
    allApps: List<AppInfo>,
    isLoadingAllApps: Boolean,
    windowStates: Map<String, Int>,
    onPin: (AppInfo) -> Unit,
    onAppClick: (AppInfo) -> Unit,
    onAppLongClick: (AppInfo) -> Unit,
    onKillWindow: (AppInfo) -> Unit,
    onReorder: (Int, Int) -> Unit,
    onOpenAppList: () -> Unit,
    onCurrentToWindow: () -> Unit,
    onKillSidebar: () -> Unit,
    onDismiss: () -> Unit
) {
    var showExtraTools by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    val pinnedKeys = remember(apps) {
        apps.map { "${it.userId}_${it.activityInfo.componentName.flattenToString()}" }.toSet()
    }
    var isVisible by remember { mutableStateOf(false) }
    var isClosing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Long-press on a dock icon asks what to do with it instead of silently unpinning it.
    // Rendered inside this overlay: a Dialog needs an activity token and throws BadTokenException
    // from a service, which is what used to crash the app on long-press.
    var dockMenuApp by remember { mutableStateOf<AppInfo?>(null) }

    val density = LocalDensity.current
    // Sit beside the dock, not on top of it: the panel occupies edgeMargin + its own 6dp padding
    // plus the panel width, so the card starts one gap past that.
    val besideDockPx = with(density) {
        edgeMarginPx + 6.dp.roundToPx() + panelWidthDp.dp.roundToPx() + 8.dp.roundToPx()
    }

    LaunchedEffect(Unit) {
        isVisible = true
    }

    fun animateAndRun(action: () -> Unit) {
        if (isClosing) return
        isClosing = true
        isVisible = false
        scope.launch {
            delay(200)
            action()
        }
    }

    val scrimAlpha by animateFloatAsState(
        targetValue = if (isVisible) 0.3f else 0f,
        animationSpec = tween(200),
        label = "scrimAlpha"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = scrimAlpha))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { animateAndRun(onDismiss) }
            )
    ) {
        dockMenuApp?.let { target ->
            DockActionsCard(
                packageName = target.activityInfo.packageName,
                onCloseWindow = {
                    dockMenuApp = null
                    onKillWindow(target)
                },
                onRemoveFromDock = {
                    dockMenuApp = null
                    onAppLongClick(target)
                },
                onDismiss = { dockMenuApp = null },
                modifier = Modifier
                    .align(if (isRightSide) Alignment.TopEnd else Alignment.TopStart)
                    .offset {
                        IntOffset(if (isRightSide) -besideDockPx else besideDockPx, yOffsetPx)
                    }
                    .zIndex(1f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {}
            )
        }
        AnimatedVisibility(
            visible = isVisible,
            modifier = Modifier
                .align(if (isRightSide) Alignment.TopEnd else Alignment.TopStart)
                .offset {
                    IntOffset(if (isRightSide) -edgeMarginPx else edgeMarginPx, yOffsetPx)
                }
                .padding(horizontal = 6.dp),
            enter = fadeIn(tween(200)) + slideInHorizontally(tween(220, easing = FastOutSlowInEasing)) {
                if (isRightSide) it else -it
            },
            exit = fadeOut(tween(180)) + slideOutHorizontally(tween(180, easing = FastOutSlowInEasing)) {
                if (isRightSide) it else -it
            }
        ) {
            Row(
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {},
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                if (isRightSide) {
                    // Right side: extra cards sit to the left of the main card
                    if (showPicker) {
                        PickerCard(
                            apps = allApps,
                            isLoading = isLoadingAllApps,
                            pinnedKeys = pinnedKeys,
                            heightDp = panelHeightDp,
                            onToggle = { app ->
                                if (pinnedKeys.contains("${app.userId}_${app.activityInfo.componentName.flattenToString()}")) {
                                    onAppLongClick(app)
                                } else {
                                    onPin(app)
                                }
                            }
                        )
                    } else {
                        AnimatedVisibility(
                            visible = showExtraTools,
                            enter = fadeIn(tween(200)) + slideInHorizontally(tween(200)) { it },
                            exit = fadeOut(tween(200)) + slideOutHorizontally(tween(200)) { it }
                        ) {
                            ExtraToolsCard(
                                onKillSidebar = { animateAndRun(onKillSidebar) },
                                onCurrentToWindow = { animateAndRun(onCurrentToWindow) },
                                onOpenAppList = { animateAndRun(onOpenAppList) }
                            )
                        }
                    }

                    MainSidebarCard(
                        apps = apps,
                        isLoading = isLoading,
                        widthDp = panelWidthDp,
                        windowStates = windowStates,
                        heightDp = panelHeightDp,
                        onToggleExtraTools = {
                            showExtraTools = !showExtraTools
                            if (showExtraTools) showPicker = false
                        },
                        onTogglePicker = {
                            showPicker = !showPicker
                            if (showPicker) showExtraTools = false
                        },
                        onAppClick = { appInfo -> animateAndRun { onAppClick(appInfo) } },
                        onAppLongClick = { appInfo -> dockMenuApp = appInfo },
                        onReorder = onReorder
                    )
                } else {
                    // Left side: main card first, extra cards to its right
                    MainSidebarCard(
                        apps = apps,
                        isLoading = isLoading,
                        widthDp = panelWidthDp,
                        windowStates = windowStates,
                        heightDp = panelHeightDp,
                        onToggleExtraTools = {
                            showExtraTools = !showExtraTools
                            if (showExtraTools) showPicker = false
                        },
                        onTogglePicker = {
                            showPicker = !showPicker
                            if (showPicker) showExtraTools = false
                        },
                        onAppClick = { appInfo -> animateAndRun { onAppClick(appInfo) } },
                        onAppLongClick = { appInfo -> dockMenuApp = appInfo },
                        onReorder = onReorder
                    )

                    if (showPicker) {
                        PickerCard(
                            apps = allApps,
                            isLoading = isLoadingAllApps,
                            pinnedKeys = pinnedKeys,
                            heightDp = panelHeightDp,
                            onToggle = { app ->
                                if (pinnedKeys.contains("${app.userId}_${app.activityInfo.componentName.flattenToString()}")) {
                                    onAppLongClick(app)
                                } else {
                                    onPin(app)
                                }
                            }
                        )
                    } else {
                        AnimatedVisibility(
                            visible = showExtraTools,
                            enter = fadeIn(tween(200)) + slideInHorizontally(tween(200)) { -it },
                            exit = fadeOut(tween(200)) + slideOutHorizontally(tween(200)) { -it }
                        ) {
                            ExtraToolsCard(
                                onKillSidebar = { animateAndRun(onKillSidebar) },
                                onCurrentToWindow = { animateAndRun(onCurrentToWindow) },
                                onOpenAppList = { animateAndRun(onOpenAppList) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DockActionsCard(
    packageName: String,
    onCloseWindow: () -> Unit,
    onRemoveFromDock: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        // Deliberately not the panel width: the dock is a narrow vertical strip of icons, and a
        // card that narrow wrapped every button into a sliver.
        modifier = modifier.width(208.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = packageName,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(14.dp))
            Button(onClick = onCloseWindow, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.force_close_window))
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(onClick = onRemoveFromDock, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.remove_from_dock))
            }
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
}

private fun appKeyOf(appInfo: AppInfo): String =
    "${appInfo.userId}_${appInfo.activityInfo.componentName.flattenToString()}"

@Composable
private fun MainSidebarCard(
    apps: List<AppInfo>,
    isLoading: Boolean,
    widthDp: Int,
    heightDp: Int,
    windowStates: Map<String, Int>,
    onToggleExtraTools: () -> Unit,
    onTogglePicker: () -> Unit,
    onAppClick: (AppInfo) -> Unit,
    onAppLongClick: (AppInfo) -> Unit,
    onReorder: (Int, Int) -> Unit
) {
    Box(
        modifier = Modifier
            .border(
                width = 1.dp,
                color = colorResource(R.color.transparentOutline),
                shape = RoundedCornerShape(21.dp)
            )
            .padding(1.dp)
    ) {
        Card(
            modifier = Modifier
                .width(widthDp.dp)
                .height(heightDp.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            IconButton(
                onClick = onToggleExtraTools,
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.three_dot_horiz),
                    contentDescription = "Extra Tools",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(32.dp),
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 3.dp
                    )
                }
            } else if (apps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(id = R.string.wow_nsuch_empty),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                // Drag state lives here: the LazyColumn content lambda is not @Composable, so
                // remember/mutableStateOf cannot be declared inside it.
                var dragKey by remember { mutableStateOf<String?>(null) }
                var dragOffset by remember { mutableFloatStateOf(0f) }
                var dragMoved by remember { mutableStateOf(false) }
                val rowHeightPx = with(LocalDensity.current) { 54.dp.toPx() }
                // The gesture detector must not be keyed on the list: every swap recomposes the
                // item and a restarted pointerInput cancels the drag. That is why the icon only
                // moved one slot at a time and a hold without movement never reached onDragEnd.
                val currentApps by rememberUpdatedState(apps)
                val currentReorder by rememberUpdatedState(onReorder)
                val currentLongClick by rememberUpdatedState(onAppLongClick)
                val currentTap by rememberUpdatedState(onAppClick)

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    itemsIndexed(
                        items = apps,
                        key = { _, it -> appKeyOf(it) }
                    ) { _, appInfo ->
                        val key = appKeyOf(appInfo)
                        val isDragging = dragKey == key
                        Box(
                            modifier = Modifier
                                .graphicsLayer { translationY = if (isDragging) dragOffset else 0f }
                                .zIndex(if (isDragging) 1f else 0f)
                                .pointerInput(key) {
                                    // One gesture, three outcomes: tap opens the app, a long press
                                    // without movement opens the actions card, a long press that
                                    // moves reorders. It cannot be split between clickable and a
                                    // drag detector: clickable consumes the UP, which cancels the
                                    // drag and made the card appear only after a small movement.
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        val longPress = awaitLongPressOrCancellation(down.id)
                                        if (longPress == null) {
                                            currentTap(appInfo)
                                            return@awaitEachGesture
                                        }
                                        dragKey = key
                                        dragOffset = 0f
                                        dragMoved = false
                                        val finished = drag(longPress.id) { change ->
                                            change.consume()
                                            dragOffset += change.position.y - change.previousPosition.y
                                            if (abs(dragOffset) > rowHeightPx / 3f) dragMoved = true
                                            val list = currentApps
                                            val from = list.indexOfFirst { appKeyOf(it) == key }
                                            if (from >= 0) {
                                                val step = when {
                                                    dragOffset > rowHeightPx / 2f -> 1
                                                    dragOffset < -rowHeightPx / 2f -> -1
                                                    else -> 0
                                                }
                                                val to = from + step
                                                if (step != 0 && to in list.indices) {
                                                    currentReorder(from, to)
                                                    dragOffset -= step * rowHeightPx
                                                }
                                            }
                                        }
                                        if (finished && !dragMoved) currentLongClick(appInfo)
                                        dragKey = null
                                        dragOffset = 0f
                                    }
                                }
                        ) {
                            SidebarAppItem(
                                appInfo = appInfo,
                                state = windowStates[appInfo.activityInfo.packageName] ?: -1,
                                onClick = null,
                                onLongClick = null
                            )
                        }
                    }
                }
            }

            IconButton(
                onClick = onTogglePicker,
                modifier = Modifier.size(38.dp)
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_add_24),
                    contentDescription = stringResource(id = R.string.add_to_sidebar),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        }
    }
}

@Composable
private fun ExtraToolsCard(
    onKillSidebar: () -> Unit,
    onCurrentToWindow: () -> Unit,
    onOpenAppList: () -> Unit
) {
    Box(
        modifier = Modifier
            .border(
                width = 1.dp,
                color = colorResource(R.color.transparentOutline),
                shape = RoundedCornerShape(21.dp)
            )
            .padding(1.dp)
    ) {
        Card(
            modifier = Modifier
                .width(200.dp)
                .height(350.dp),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onKillSidebar) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_close_24),
                        contentDescription = "Close Sidebar",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(onClick = onCurrentToWindow) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_picture_in_picture_alt_24),
                        contentDescription = "Current to Window",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(onClick = onOpenAppList) {
                    Icon(
                        painter = painterResource(id = R.drawable.baseline_apps_24),
                        contentDescription = "App List",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SidebarAppItem(
    appInfo: AppInfo,
    state: Int,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null
) {
    val context = LocalContext.current
    var iconDrawable by remember(appInfo) { mutableStateOf<Drawable?>(null) }

    LaunchedEffect(appInfo) {
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            iconDrawable = try {
                pm.getActivityIcon(appInfo.activityInfo.componentName)
            } catch (e: PackageManager.NameNotFoundException) {
                ContextCompat.getDrawable(context, R.drawable.work_icon)
            }
        }
    }

    // The dock item is driven by the pointerInput in MainSidebarCard (tap / hold / drag); this
    // clickable is only for callers that do not install one.
    val clickModifier = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(
            onClick = { onClick?.invoke() },
            onLongClick = onLongClick
        )
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .size(46.dp)
            .then(clickModifier),
        contentAlignment = Alignment.Center
    ) {
        val bitmap = remember(iconDrawable) {
            iconDrawable?.toBitmap(96, 96)?.asImageBitmap()
        }

        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(38.dp)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
            )
        }

        if (appInfo.userId != 0) {
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .align(Alignment.BottomEnd)
                    .background(MaterialTheme.colorScheme.primaryContainer, CircleShape)
                    .border(1.dp, MaterialTheme.colorScheme.surface, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.work_icon),
                    contentDescription = "Work profile",
                    modifier = Modifier.size(10.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }

        if (state > 0) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .align(Alignment.TopEnd)
                    .background(
                        color = when (state) {
                            2 -> MaterialTheme.colorScheme.tertiary
                            1 -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.primary
                        },
                        shape = CircleShape
                    )
                    .border(1.dp, MaterialTheme.colorScheme.surface, CircleShape)
            )
        }
    }
}

/**
 * Compact app picker: every launchable app, tap to pin or unpin. Pinning writes to Room and
 * the panel is collecting the same flow, so the icon appears in the sidebar immediately.
 * The search box filters on app label and package name; labels are resolved off the main thread.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PickerCard(
    apps: List<AppInfo>,
    isLoading: Boolean,
    pinnedKeys: Set<String>,
    heightDp: Int,
    onToggle: (AppInfo) -> Unit
) {
    val pm = LocalContext.current.packageManager
    var searchQuery by remember { mutableStateOf("") }
    var labels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    LaunchedEffect(apps.size, isLoading) {
        if (isLoading || apps.isEmpty()) {
            if (apps.isEmpty()) labels = emptyMap()
            return@LaunchedEffect
        }
        val snapshot = apps.toList()
        labels = withContext(Dispatchers.IO) {
            snapshot.associate { app ->
                appKey(app) to runCatching { app.activityInfo.loadLabel(pm).toString() }
                    .getOrDefault(app.activityInfo.packageName)
            }
        }
    }

    val query = searchQuery.trim()
    val shown = if (query.isEmpty()) {
        apps
    } else {
        apps.filter { app ->
            (labels[appKey(app)] ?: "").contains(query, ignoreCase = true) ||
                app.activityInfo.packageName.contains(query, ignoreCase = true)
        }
    }

    Card(
        modifier = Modifier
            .width(200.dp)
            .height(heightDp.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 8.dp),
                placeholder = { Text("Search apps", style = MaterialTheme.typography.bodySmall) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Default.Clear,
                                contentDescription = "Clear search",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                shape = RoundedCornerShape(12.dp)
            )

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 3.dp
                    )
                }
            } else if (shown.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (query.isEmpty()) "No apps" else "No match",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(shown, key = { appKey(it) }) { app ->
                        PickerRow(
                            app = app,
                            pinned = pinnedKeys.contains(appKey(app)),
                            onClick = { onToggle(app) }
                        )
                    }
                }
            }
        }
    }
}

private fun appKey(app: AppInfo): String =
    "${app.userId}_${app.activityInfo.componentName.flattenToString()}"

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PickerRow(app: AppInfo, pinned: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    var iconDrawable by remember(app) { mutableStateOf<Drawable?>(null) }
    val label = remember(app) {
        runCatching {
            context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(app.activityInfo.packageName, 0)
            ).toString()
        }.getOrDefault(app.activityInfo.packageName)
    }
    LaunchedEffect(app) {
        iconDrawable = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getActivityIcon(app.activityInfo.componentName)
            }.getOrNull()
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(onClick = onClick, onLongClick = null)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val bitmap = remember(iconDrawable) { iconDrawable?.toBitmap(96, 96)?.asImageBitmap() }
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(28.dp)
            )
        } else {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Icon(
            painter = painterResource(
                if (pinned) R.drawable.ic_round_check_circle_24 else R.drawable.ic_add_24
            ),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = if (pinned) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun Int.dpToPx(context: android.content.Context): Int {
    return (this * context.resources.displayMetrics.density).toInt()
}
