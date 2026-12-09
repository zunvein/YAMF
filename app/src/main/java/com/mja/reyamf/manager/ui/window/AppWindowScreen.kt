package com.mja.reyamf.manager.ui.window

import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mja.reyamf.R
import com.mja.reyamf.manager.window.WindowGeometry

/** Height of the window title bar. Kept small so the window stays mostly content. */
private val TITLE_BAR_HEIGHT = 34.dp

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AppWindowScreen(
    surfaceView: View,
    isCollapsed: Boolean,
    isMini: Boolean,
    isSmall: Boolean,
    isRotating: Boolean,
    taskIcon: Bitmap?,
    taskLabel: String,
    windowWidthDp: Dp,
    windowHeightDp: Dp,
    cornerRadiusDp: Dp,
    showTitleLabel: Boolean,
    isSnapArmed: Boolean,
    snapAction: Int,
    isPinned: Boolean,
    canRotate: Boolean,
    onTogglePin: () -> Unit,
    onShowKeyboard: () -> Unit,
    onBack: () -> Unit,
    onMinimize: () -> Unit,
    onMinimizeBackground: () -> Unit,
    onToggleSmall: () -> Unit,
    onRotate: () -> Unit,
    onScreenshot: () -> Unit,
    onFullscreen: () -> Unit,
    onCollapse: () -> Unit,
    onClose: () -> Unit,
    onResizeStart: () -> Unit = {},
    onResizeDelta: (Float, Float) -> Unit,
    onResizeEnd: () -> Unit,
    onBarTouch: (MotionEvent) -> Boolean
) {
    var isOpening by remember { mutableStateOf(true) }
    var isResizing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        isOpening = false
    }

    val windowScale by animateFloatAsState(
        targetValue = if (isOpening) 0.8f else 1f,
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "windowScale"
    )
    val windowAlpha by animateFloatAsState(
        targetValue = if (isOpening) 0f else 1f,
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "windowAlpha"
    )

    val animatedWidth by animateDpAsState(
        targetValue = if (isMini) windowWidthDp / 2 else windowWidthDp,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "windowWidth"
    )
    val animatedHeight by animateDpAsState(
        targetValue = if (isMini) windowHeightDp / 2 else windowHeightDp,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "windowHeight"
    )
    // A rotation is a hard cut, never a tween: animating the size made the window pass through
    // "old width + new height" frames and resize the virtual display on every one of them, which
    // on this phone looked like a fat, half-off window for seconds. Same while a finger is on the
    // resize handle. The tween is only for Small and the opening animation.
    val currentWidth = if (isRotating || isResizing) {
        if (isMini) windowWidthDp / 2 else windowWidthDp
    } else {
        animatedWidth
    }
    val currentHeight = if (isRotating || isResizing) {
        if (isMini) windowHeightDp / 2 else windowHeightDp
    } else {
        animatedHeight
    }

    // A pinned or snap-armed window marks itself, so the state is readable at a glance.
    val frameColor = if (isPinned || isSnapArmed) MaterialTheme.colorScheme.primary
    else colorResource(R.color.transparentOutline)

    Box(
        modifier = Modifier
            .wrapContentSize()
            .graphicsLayer {
                scaleX = windowScale
                scaleY = windowScale
                alpha = windowAlpha
            }
    ) {
        Crossfade(
            targetState = isCollapsed,
            animationSpec = tween(200, easing = FastOutSlowInEasing),
            label = "collapsedCrossfade"
        ) { collapsed ->
            if (collapsed) {
                // Collapsed state: floating app icon that can be dragged or tapped. It is centred
                // in the window: while the card is still composed (the crossfade) the Crossfade's
                // box is the card's size, and a top-start icon sat at the card's corner and
                // jumped to the centre the moment the card was disposed.
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .border(
                                width = 2.dp,
                                color = frameColor,
                                shape = RoundedCornerShape(cornerRadiusDp + 2.dp)
                            )
                            .padding(2.dp)
                            .size(42.dp)
                            .clip(RoundedCornerShape(cornerRadiusDp))
                            .background(MaterialTheme.colorScheme.surface)
                            .pointerInteropFilter { event -> onBarTouch(event) }
                            .padding(3.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (taskIcon != null) {
                            Image(
                                bitmap = remember(taskIcon) { taskIcon.asImageBitmap() },
                                contentDescription = stringResource(R.string.collapsed_app_icon),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                            )
                        } else {
                            Icon(
                                painter = painterResource(R.drawable.work_icon),
                                contentDescription = null,
                                modifier = Modifier.size(32.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            } else {
                // Normal or Mini state: Window Card container
                Box(contentAlignment = Alignment.BottomEnd) {
                    Box(
                        modifier = Modifier
                            .border(
                                width = 2.dp,
                                color = frameColor,
                                shape = RoundedCornerShape(cornerRadiusDp + 2.dp)
                            )
                            .padding(2.dp)
                            // Mini window: the whole surface is a drag handle
                            .then(
                                if (isMini) Modifier.pointerInteropFilter { event -> onBarTouch(event) }
                                else Modifier
                            )
                    ) {
                        Card(
                            shape = RoundedCornerShape(cornerRadiusDp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                if (!isMini) {
                                    TitleBar(
                                        width = currentWidth,
                                        taskIcon = taskIcon,
                                        taskLabel = taskLabel,
                                        showTitleLabel = showTitleLabel,
                                        isSnapArmed = isSnapArmed,
                                        snapAction = snapAction,
                                        onBack = onBack,
                                        onMinimize = onMinimize,
                                        onMinimizeBackground = onMinimizeBackground,
                                        onToggleSmall = onToggleSmall,
                                        isSmall = isSmall,
                                        onRotate = onRotate,
                                        onScreenshot = onScreenshot,
                                        onTogglePin = onTogglePin,
                                        isPinned = isPinned,
                                        canRotate = canRotate,
                                        onShowKeyboard = onShowKeyboard,
                                        onFullscreen = onFullscreen,
                                        onCollapse = onCollapse,
                                        onClose = onClose,
                                        onBarTouch = onBarTouch
                                    )
                                }

                                DisplayContainer(
                                    surfaceView = surfaceView,
                                    widthDp = currentWidth,
                                    heightDp = currentHeight,
                                    cornerRadiusDp = if (isMini) cornerRadiusDp else 0.dp
                                )

                                if (!isMini) {
                                    // Second drag area at the bottom: the title bar can be
                                    // pushed against the top edge, the bottom strip cannot.
                                    Box(
                                        modifier = Modifier
                                            .width(currentWidth)
                                            .height(12.dp)
                                            .background(MaterialTheme.colorScheme.surface)
                                            .pointerInteropFilter { event -> onBarTouch(event) }
                                    )
                                }
                            }
                        }
                    }

                    // Resize handle at bottom-right corner
                    if (!isMini) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        // Claim the down immediately so Card/AndroidView can't steal it
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        down.consume()
                                        isResizing = true
                                        onResizeStart()
                                        try {
                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val drag = event.changes.firstOrNull() ?: break
                                                if (drag.pressed) {
                                                    val delta = drag.position - drag.previousPosition
                                                    drag.consume()
                                                    onResizeDelta(delta.x, delta.y)
                                                } else {
                                                    // Finger lifted
                                                    drag.consume()
                                                    break
                                                }
                                            }
                                        } finally {
                                            isResizing = false
                                            onResizeEnd()
                                        }
                                    }
                                }
                        )
                    }
                }
            }
        }
    }
}

/**
 * Back, app identity and one overflow menu. The middle area doubles as the drag handle,
 * so the bar keeps working as a move target without swallowing the buttons.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TitleBar(
    width: Dp,
    taskIcon: Bitmap?,
    taskLabel: String,
    showTitleLabel: Boolean,
    isSnapArmed: Boolean,
    snapAction: Int,
    onBack: () -> Unit,
    onMinimize: () -> Unit,
    onMinimizeBackground: () -> Unit,
    onToggleSmall: () -> Unit,
    isSmall: Boolean,
    onRotate: () -> Unit,
    onScreenshot: () -> Unit,
    onTogglePin: () -> Unit,
    isPinned: Boolean,
    canRotate: Boolean,
    onShowKeyboard: () -> Unit,
    onFullscreen: () -> Unit,
    onCollapse: () -> Unit,
    onClose: () -> Unit,
    onBarTouch: (MotionEvent) -> Boolean
) {
    var menuOpen by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .width(width)
            .height(TITLE_BAR_HEIGHT)
            .background(
                if (isSnapArmed) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                else MaterialTheme.colorScheme.surface
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack, modifier = Modifier.size(TITLE_BAR_HEIGHT)) {
            Icon(
                painter = painterResource(R.drawable.ic_back),
                contentDescription = stringResource(R.string.back_desc),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurface
            )
        }

        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .pointerInteropFilter { event -> onBarTouch(event) },
            horizontalArrangement =
                if (showTitleLabel && !isSnapArmed) Arrangement.Start else Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSnapArmed) {
                // Release preview: what dropping the window in this corner will do.
                val previewIcon = when (snapAction) {
                    WindowGeometry.ACTION_FULLSCREEN -> R.drawable.ic_maximize
                    WindowGeometry.ACTION_MINIMIZE -> R.drawable.ic_minimize
                    WindowGeometry.ACTION_BACKGROUND -> R.drawable.ic_background
                    WindowGeometry.ACTION_PIN -> R.drawable.ic_pin
                    WindowGeometry.ACTION_KEYBOARD -> R.drawable.ic_keyboard
                    WindowGeometry.ACTION_COLLAPSE -> R.drawable.ic_collapse
                    WindowGeometry.ACTION_CLOSE -> R.drawable.ic_close_24
                    WindowGeometry.ACTION_NONE -> null
                    else -> R.drawable.ic_picture_in_picture_alt_24
                }
                val previewLabel = when (snapAction) {
                    WindowGeometry.ACTION_FULLSCREEN -> R.string.fullscreen
                    WindowGeometry.ACTION_MINIMIZE -> R.string.minimize
                    WindowGeometry.ACTION_BACKGROUND -> R.string.minimize_background
                    WindowGeometry.ACTION_PIN -> R.string.pin_on_top
                    WindowGeometry.ACTION_KEYBOARD -> R.string.show_keyboard
                    WindowGeometry.ACTION_COLLAPSE -> R.string.collapse
                    WindowGeometry.ACTION_CLOSE -> R.string.close
                    WindowGeometry.ACTION_NONE -> R.string.action_none
                    else -> R.string.small_window
                }
                if (previewIcon != null) {
                    Icon(
                        painter = painterResource(previewIcon),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(previewLabel),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            } else {
                if (taskIcon != null) {
                    Image(
                        bitmap = remember(taskIcon) { taskIcon.asImageBitmap() },
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(16.dp)
                            .clip(RoundedCornerShape(4.dp))
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.work_icon),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (showTitleLabel) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = taskLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Box {
            IconButton(
                onClick = { menuOpen = true },
                modifier = Modifier.size(TITLE_BAR_HEIGHT)
            ) {
                Icon(
                    painter = painterResource(R.drawable.three_dot_horiz),
                    contentDescription = stringResource(R.string.window_menu),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.minimize)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_minimize), contentDescription = null)
                    },
                    onClick = {
                        menuOpen = false
                        onMinimize()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.minimize_background)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_background), contentDescription = null)
                    },
                    onClick = {
                        menuOpen = false
                        onMinimizeBackground()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.small_window)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_picture_in_picture_alt_24), contentDescription = null)
                    },
                    trailingIcon = {
                        if (isSmall) {
                            Icon(painterResource(R.drawable.ic_round_check_circle_24), contentDescription = null)
                        }
                    },
                    onClick = {
                        menuOpen = false
                        onToggleSmall()
                    }
                )
                if (canRotate) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.rotate)) },
                        leadingIcon = {
                            Icon(
                                painterResource(R.drawable.baseline_restart_alt_24),
                                contentDescription = null
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onRotate()
                        }
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.screenshot)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_screenshot), contentDescription = null)
                    },
                    onClick = {
                        menuOpen = false
                        onScreenshot()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.pin_on_top)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_pin), contentDescription = null)
                    },
                    trailingIcon = {
                        if (isPinned) {
                            Icon(painterResource(R.drawable.ic_round_check_circle_24), contentDescription = null)
                        }
                    },
                    onClick = {
                        menuOpen = false
                        onTogglePin()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.show_keyboard)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_keyboard), contentDescription = null)
                    },
                    onClick = {
                        menuOpen = false
                        onShowKeyboard()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.fullscreen)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_maximize), contentDescription = null)
                    },
                    onClick = {
                        menuOpen = false
                        onFullscreen()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.collapse)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_collapse), contentDescription = null)
                    },
                    onClick = {
                        menuOpen = false
                        onCollapse()
                    }
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.close)) },
                    leadingIcon = {
                        Icon(painterResource(R.drawable.ic_close_24), contentDescription = null)
                    },
                    onClick = {
                        menuOpen = false
                        onClose()
                    }
                )
            }
        }
    }
}

@Composable
private fun DisplayContainer(
    surfaceView: View,
    widthDp: Dp,
    heightDp: Dp,
    cornerRadiusDp: Dp
) {
    Box(
        modifier = Modifier
            .size(widthDp, heightDp)
            .clip(
                RoundedCornerShape(
                    topStart = 0.dp,
                    topEnd = 0.dp,
                    bottomStart = cornerRadiusDp,
                    bottomEnd = cornerRadiusDp
                )
            )
    ) {
        AndroidView(
            factory = {
                (surfaceView.parent as? ViewGroup)?.removeView(surfaceView)
                surfaceView
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}
