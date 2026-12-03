@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.mja.reyamf.manager.ui.sidebar

import android.graphics.drawable.Drawable
import android.view.MotionEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.mja.reyamf.R
import com.mja.reyamf.common.model.AppInfo
import com.mja.reyamf.xposed.utils.componentName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun AppInfo.key(): String =
    "${activityInfo.packageName}/${activityInfo.name}#$userId"

/**
 * The sidebar: a panel plus a grab strip. The strip is the only part on screen while the
 * panel is closed, so the window never covers anything the user wants to tap.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SidebarPanel(
    apps: List<AppInfo>,
    pinned: List<AppInfo>,
    isLoading: Boolean,
    isRightSide: Boolean,
    panelWidth: Dp,
    handleWidth: Dp,
    showLabels: Boolean,
    onAppClick: (AppInfo) -> Unit,
    onPin: (AppInfo) -> Unit,
    onUnpin: (AppInfo) -> Unit,
    onClose: () -> Unit,
    onHandleTouch: (MotionEvent) -> Boolean
) {
    var query by remember { mutableStateOf("") }
    var showAll by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val labels by produceState(emptyMap<String, String>(), apps) {
        value = withContext(Dispatchers.Default) {
            val pm = context.packageManager
            apps.associate { app ->
                app.key() to runCatching {
                    pm.getApplicationLabel(
                        pm.getApplicationInfo(app.activityInfo.packageName, 0)
                    ).toString()
                }.getOrDefault(app.activityInfo.packageName)
            }
        }
    }
    val pinnedKeys = remember(pinned) { pinned.map { it.key() }.toSet() }
    val filtered = remember(query, apps, labels) {
        if (query.isBlank()) apps
        else apps.filter {
            labels[it.key()]?.contains(query, ignoreCase = true) == true ||
                it.activityInfo.packageName.contains(query, ignoreCase = true)
        }
    }

    Row(modifier = Modifier.fillMaxSize()) {
        if (isRightSide) {
            GrabHandle(handleWidth, onHandleTouch)
            PanelBody(
                panelWidth = panelWidth,
                isRightSide = true,
                query = query,
                onQueryChange = { query = it },
                showAll = showAll,
                onShowAll = { showAll = true },
                onShowPinned = { showAll = false },
                isLoading = isLoading,
                pinned = pinned,
                filtered = filtered,
                labels = labels,
                pinnedKeys = pinnedKeys,
                showLabels = showLabels,
                onAppClick = onAppClick,
                onPin = onPin,
                onUnpin = onUnpin,
                onClose = onClose
            )
        } else {
            PanelBody(
                panelWidth = panelWidth,
                isRightSide = false,
                query = query,
                onQueryChange = { query = it },
                showAll = showAll,
                onShowAll = { showAll = true },
                onShowPinned = { showAll = false },
                isLoading = isLoading,
                pinned = pinned,
                filtered = filtered,
                labels = labels,
                pinnedKeys = pinnedKeys,
                showLabels = showLabels,
                onAppClick = onAppClick,
                onPin = onPin,
                onUnpin = onUnpin,
                onClose = onClose
            )
            GrabHandle(handleWidth, onHandleTouch)
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun GrabHandle(width: Dp, onTouch: (MotionEvent) -> Boolean) {
    Box(
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
            .pointerInteropFilter { onTouch(it) },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(72.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f))
        )
    }
}

@Composable
private fun PanelBody(
    panelWidth: Dp,
    isRightSide: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    showAll: Boolean,
    onShowAll: () -> Unit,
    onShowPinned: () -> Unit,
    isLoading: Boolean,
    pinned: List<AppInfo>,
    filtered: List<AppInfo>,
    labels: Map<String, String>,
    pinnedKeys: Set<String>,
    showLabels: Boolean,
    onAppClick: (AppInfo) -> Unit,
    onPin: (AppInfo) -> Unit,
    onUnpin: (AppInfo) -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .width(panelWidth)
            .fillMaxHeight()
            .background(
                MaterialTheme.colorScheme.surface,
                if (isRightSide) RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp)
                else RoundedCornerShape(topEnd = 18.dp, bottomEnd = 18.dp)
            )
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Apps",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_close_24),
                    contentDescription = stringResource(R.string.close),
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        SearchField(query, onQueryChange)

        Spacer(Modifier.height(8.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tab(stringResource(R.string.sidebar_pinned), selected = !showAll, onClick = onShowPinned)
            Tab(stringResource(R.string.sidebar_all_apps), selected = showAll, onClick = onShowAll)
        }

        Spacer(Modifier.height(8.dp))

        Box(modifier = Modifier.weight(1f)) {
            when {
                isLoading -> CircularProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(28.dp),
                    strokeWidth = 3.dp
                )

                query.isNotBlank() || showAll -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    listItems(filtered, key = { it.key() }) { app ->
                        AppRow(
                            app = app,
                            label = labels[app.key()] ?: app.activityInfo.packageName,
                            pinned = pinnedKeys.contains(app.key()),
                            onClick = {
                                if (pinnedKeys.contains(app.key())) onUnpin(app) else onPin(app)
                            }
                        )
                    }
                }

                pinned.isEmpty() -> Text(
                    text = stringResource(R.string.sidebar_no_pinned),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(16.dp)
                )

                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    gridItems(pinned, key = { it.key() }) { app ->
                        PinnedTile(
                            app = app,
                            label = labels[app.key()] ?: app.activityInfo.packageName,
                            showLabel = showLabels,
                            onClick = { onAppClick(app) },
                            onLongClick = { onUnpin(app) }
                        )
                    }
                    item {
                        AddTile(onClick = onShowAll)
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchField(value: String, onValueChange: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp),
        decorationBox = { inner ->
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        text = stringResource(R.string.sidebar_search_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                inner()
            }
        }
    )
}

@Composable
private fun Tab(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .combinedClickable(onClick = onClick, onLongClick = null)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun AppRow(
    app: AppInfo,
    label: String,
    pinned: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(onClick = onClick, onLongClick = null)
            .padding(horizontal = 4.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(app, 34.dp)
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Icon(
            painter = painterResource(if (pinned) R.drawable.ic_round_check_circle_24 else R.drawable.ic_add_24),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun PinnedTile(
    app: AppInfo,
    label: String,
    showLabel: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        AppIcon(app, if (showLabel) 34.dp else 42.dp)
        if (showLabel) {
            Spacer(Modifier.height(3.dp))
            Text(
                text = label,
                fontSize = 9.sp,
                lineHeight = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun AddTile(onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .combinedClickable(onClick = onClick, onLongClick = null)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_add_24),
            contentDescription = stringResource(R.string.sidebar_add_apps),
            modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * App icon. Drawn with ContentScale.Fit and no circular clip: the old sidebar clipped a
 * square icon into a circle, which shaved the corners off every launcher icon.
 */
@Composable
private fun AppIcon(app: AppInfo, size: Dp) {
    val context = LocalContext.current
    var drawable by remember(app) { mutableStateOf<Drawable?>(null) }

    LaunchedEffect(app) {
        drawable = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getActivityIcon(app.activityInfo.componentName)
            }.getOrNull()
        }
    }

    val bitmap = remember(drawable) { drawable?.toBitmap(96, 96)?.asImageBitmap() }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(size)
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
        )
    }
}
