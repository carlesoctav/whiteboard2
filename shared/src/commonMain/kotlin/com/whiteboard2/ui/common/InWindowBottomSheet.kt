package com.whiteboard2.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

private enum class SheetAnchor {
    Expanded,
    Dismissed,
}

private const val SCRIM_MAX_ALPHA = 0.52f
private val DismissPositionalThreshold: (Float) -> Float = { totalDistance -> totalDistance * 0.35f }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InWindowBottomSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    maxWidth: Dp = 760.dp,
    heightFraction: Float = 0.92f,
    useImePadding: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    PlatformBackHandler(onBack = onDismiss)

    val dragState = remember {
        AnchoredDraggableState(
            initialValue = SheetAnchor.Expanded,
            anchors = DraggableAnchors {
                SheetAnchor.Expanded at 0f
            },
        )
    }
    val flingBehavior = AnchoredDraggableDefaults.flingBehavior(
        state = dragState,
        positionalThreshold = DismissPositionalThreshold,
    )

    val currentOnDismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(dragState) {
        snapshotFlow { dragState.settledValue }
            .first { it == SheetAnchor.Dismissed }
        currentOnDismiss()
    }

    val nestedScrollConnection = remember(dragState, flingBehavior) {
        object : NestedScrollConnection {
            private suspend fun settleWithFling(velocity: Float) {
                dragState.anchoredDrag { anchors ->
                    val scrollScope = object : ScrollScope {
                        override fun scrollBy(pixels: Float): Float {
                            val prev = dragState.requireOffset()
                            val next = (prev + pixels).coerceIn(anchors.minPosition(), anchors.maxPosition())
                            dragTo(next)
                            return next - prev
                        }
                    }
                    with(flingBehavior) {
                        scrollScope.performFling(velocity)
                    }
                }
            }

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val delta = available.y
                return if (delta < 0f && source == NestedScrollSource.UserInput) {
                    Offset(0f, dragState.dispatchRawDelta(delta))
                } else {
                    Offset.Zero
                }
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                return if (source == NestedScrollSource.UserInput) {
                    Offset(0f, dragState.dispatchRawDelta(available.y))
                } else {
                    Offset.Zero
                }
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val toFling = available.y
                return if (toFling < 0f && dragState.requireOffset() > dragState.anchors.minPosition()) {
                    settleWithFling(toFling)
                    available
                } else {
                    Velocity.Zero
                }
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (dragState.requireOffset() > dragState.anchors.minPosition()) {
                    settleWithFling(available.y)
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    val scrimColor = MaterialTheme.colorScheme.scrim

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawBehind {
                val dismissedPos = dragState.anchors.positionOf(SheetAnchor.Dismissed)
                val fraction = if (dismissedPos.isNaN() || dismissedPos <= 0f) {
                    0f
                } else {
                    (dragState.requireOffset() / dismissedPos).coerceIn(0f, 1f)
                }
                drawRect(scrimColor.copy(alpha = SCRIM_MAX_ALPHA * (1f - fraction)))
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = maxWidth)
                .fillMaxHeight(heightFraction)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .let { if (useImePadding) it.imePadding() else it }
                .onSizeChanged { size ->
                    val heightPx = size.height.toFloat()
                    if (heightPx > 0f) {
                        dragState.updateAnchors(
                            DraggableAnchors {
                                SheetAnchor.Expanded at 0f
                                SheetAnchor.Dismissed at heightPx
                            },
                        )
                    }
                }
                .offset { IntOffset(0, dragState.requireOffset().roundToInt()) }
                .nestedScroll(nestedScrollConnection)
                .anchoredDraggable(
                    state = dragState,
                    orientation = Orientation.Vertical,
                    flingBehavior = flingBehavior,
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                BottomSheetDefaults.DragHandle(
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
                content()
            }
        }
    }
}
