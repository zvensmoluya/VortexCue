package io.github.zvensmoluya.vortexcue.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zvensmoluya.vortexcue.core.model.ActiveSession
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleCue
import io.github.zvensmoluya.vortexcue.subtitle.SubtitleTimeline
import io.github.zvensmoluya.vortexcue.synctext.TextPresentationMode
import io.github.zvensmoluya.vortexcue.ui.theme.*
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal data class SubtitleTracks(
    val primary: SubtitleTimeline,
    val secondary: SubtitleTimeline? = null,
    val paired: Boolean = false,
) {
    fun secondaryAt(index: Int): String? {
        val other = secondary ?: return null
        // A generated translation preserves source cue order, including overlapping lines.
        return if (paired) other.cues.getOrNull(index)?.text else other.resolve(primary.cues[index].startMs)?.text
    }
}

internal fun ActiveSession.subtitleTracks(embeddedSecondary: Boolean): SubtitleTracks? {
    val generated = generatedText
    val independent = secondarySubtitle?.timeline?.takeUnless { embeddedSecondary }
    val tracks =
        when {
            generated?.targetTimeline != null ->
                SubtitleTracks(
                    generated.targetTimeline,
                    generated.sourceTimeline.takeIf { generated.presentationMode == TextPresentationMode.SourceTarget },
                    paired = true,
                )
            generated != null -> SubtitleTracks(generated.sourceTimeline, independent)
            subtitle != null -> SubtitleTracks(subtitle.timeline, independent)
            independent != null -> SubtitleTracks(independent)
            else -> return null
        }
    return tracks.takeIf { it.primary.cues.isNotEmpty() }
}

private const val FollowDelayMs = 8_000L
private const val CountdownMs = 2_000
private const val FlingHandoffMs = 150L

private fun Modifier.observeSubtitlePress(
    list: LazyListState,
    isBrowsing: () -> Boolean,
    onPressed: (Boolean) -> Unit,
): Modifier = pointerInput(list) {
    var stopTapUntil = 0L
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        // The next down may arrive before the fling coroutine starts, especially on a busy UI thread.
        val stoppingFling = down.uptimeMillis < stopTapUntil || (isBrowsing() && list.isScrollInProgress)
        stopTapUntil = 0L
        onPressed(true)
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                for (change in event.changes) {
                    if (change.id != down.id || change.pressed) continue
                    val elapsed = change.uptimeMillis - down.uptimeMillis
                    val travel = abs(change.position.y - down.position.y)
                    if (travel > viewConfiguration.touchSlop) {
                        // Reserve only the first immediate tap after a fast swipe (at least 1 dp/ms).
                        if (travel >= elapsed * 1.dp.toPx()) stopTapUntil = change.uptimeMillis + FlingHandoffMs
                    } else if (stoppingFling || elapsed >= viewConfiguration.longPressTimeoutMillis) {
                        change.consume()
                    }
                }
            } while (event.changes.any { it.pressed })
        } finally {
            onPressed(false)
        }
    }
}

@Composable
internal fun SubtitleTimelineView(
    tracks: SubtitleTracks,
    positionMs: Long,
    liveSecondary: String?,
    isPlaying: Boolean,
    onSeek: (SubtitleCue) -> Unit,
) {
    // Hold the published revision while reading so a translation cannot replace the rows mid-drag.
    var reading by remember { mutableStateOf<SubtitleTracks?>(null) }
    val browsing = reading != null
    val shown = reading ?: tracks
    val primary = shown.primary
    val active = primary.activeIndex(positionMs)
    val focus = if (active >= 0) active else primary.nextIndex(positionMs)
    val list = remember { LazyListState(focus) }
    var pressed by remember { mutableStateOf(false) }
    var revealAhead by remember { mutableStateOf(false) }
    val latestTracks by rememberUpdatedState(tracks)
    val scrollObserver = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    if (reading == null) reading = latestTracks
                    if (available.y < 0f) revealAhead = true
                }
                return Offset.Zero
            }
        }
    }
    fun follow() {
        reading = null
        revealAhead = false
    }

    val opacity = remember { Animatable(1f) }
    LaunchedEffect(browsing, pressed, focus, active, primary) {
        if (!browsing && !pressed) list.followCue(focus, opacity)
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize().testTag("subtitleTimeline").nestedScroll(scrollObserver)) {
        val compact = maxHeight < 320.dp || LocalDensity.current.fontScale > 1.3f
        val half = maxHeight / 2
        val gap = !browsing && active < 0
        val next = if (active < 0) focus else active + 1
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            LazyColumn(
                state = list,
                contentPadding = PaddingValues(top = half, bottom = if (browsing) (half - 48.dp).coerceAtLeast(0.dp) else half),
                modifier = Modifier.fillMaxWidth().weight(1f)
                    .observeSubtitlePress(list, { reading != null }) { pressed = it }
                    .graphicsLayer { alpha = if (browsing || pressed) 1f else opacity.value }
                    .drawWithContent {
                        drawContent()
                        if (browsing) {
                            val edge = (28.dp.toPx() / size.height.coerceAtLeast(1f)).coerceAtMost(.35f)
                            drawRect(
                                Brush.verticalGradient(
                                    0f to AppBackground,
                                    edge to Color.Transparent,
                                    1f - edge to Color.Transparent,
                                    1f to AppBackground,
                                ),
                            )
                        }
                    }
                    .semantics {
                        if (!browsing) {
                            customActions = listOf(CustomAccessibilityAction("浏览字幕") {
                                reading = tracks
                                revealAhead = true
                                true
                            })
                        }
                    },
            ) {
                // A silent interval occupies the center, so a future line never looks active.
                items(primary.cues.size + if (gap) 1 else 0) { item ->
                    if (gap && item == focus) {
                        Box(Modifier.fillMaxWidth().heightIn(min = 60.dp), contentAlignment = Alignment.Center) {
                            liveSecondary?.let { CueText(it, AppSecondaryText, 17, 3) }
                        }
                        return@items
                    }
                    val index = if (gap && item > focus) item - 1 else item
                    val current = index == active
                    val visible =
                        if (browsing) revealAhead || index <= next
                        else current || (!compact && abs(item - focus) == 1)
                    if (!visible) {
                        Spacer(Modifier.height(64.dp))
                        return@items
                    }
                    val cue = primary.cues[index]
                    val second = when {
                        browsing -> shown.secondaryAt(index)
                        current -> liveSecondary
                        else -> null
                    }
                    SubtitleRow(cue, second, current, browsing, compact) {
                        onSeek(cue)
                        follow()
                    }
                }
            }
            if (browsing) {
                FollowButton(
                    countDown = isPlaying && !pressed && !list.isScrollInProgress,
                    onFollow = ::follow,
                )
            }
        }
    }
}

// With half a viewport of leading padding, offset zero is the center of the stage.
// Only measure the target row and its visible neighbors, even for very long recordings.
private suspend fun LazyListState.followCue(index: Int, opacity: Animatable<Float, *>) {
    var distant = layoutInfo.visibleItemsInfo.none { it.index == index }
    if (distant) {
        opacity.snapTo(0f)
        scrollToItem(index)
    } else {
        opacity.snapTo(1f)
    }
    snapshotFlow { layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size }
        .collectLatest { height ->
            if (height == null) return@collectLatest
            val item = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return@collectLatest
            val distance = item.offset + height / 2
            if (distant) {
                scrollToItem(index, height / 2)
                opacity.animateTo(1f, tween(160))
                distant = false
            } else if (abs(distance) > 1) {
                animateScrollBy(distance.toFloat(), tween(230))
            }
        }
}

@Composable
private fun FollowButton(countDown: Boolean, onFollow: () -> Unit) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(countDown) {
        progress.snapTo(0f)
        if (countDown) {
            delay(FollowDelayMs - CountdownMs)
            launch { progress.animateTo(1f, tween(CountdownMs, easing = LinearEasing)) }
            delay(CountdownMs.toLong())
            onFollow()
        }
    }
    OutlinedButton(
        onClick = onFollow,
        modifier = Modifier.heightIn(min = 48.dp),
        shape = CircleShape,
        border = BorderStroke(1.dp, AppHairline),
        colors = ButtonDefaults.outlinedButtonColors(containerColor = AppSurfaceRaised),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Icon(
            Icons.Outlined.GraphicEq,
            contentDescription = null,
            tint = AppSecondaryText,
            modifier = Modifier.size(20.dp).drawWithContent {
                drawContent()
                if (progress.value > 0f) {
                    drawArc(AppSecondaryText, -90f, 360f * progress.value, false, style = Stroke(1.dp.toPx()))
                }
            }.padding(3.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text("回到当前", fontSize = 13.sp, color = AppPrimaryText)
    }
}

@Composable
private fun SubtitleRow(
    cue: SubtitleCue,
    second: String?,
    current: Boolean,
    browsing: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(onClickLabel = "跳到这句", onClick = onClick)
            .semantics { if (current) stateDescription = "当前句" }
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (browsing) {
            if (current) {
                Icon(Icons.Outlined.GraphicEq, null, Modifier.align(Alignment.CenterStart).size(15.dp), tint = AppSecondaryText)
            }
            Column(Modifier.padding(horizontal = 17.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                CueText(cue.text, if (current) AppPrimaryText else Color(0xFFC9C6D2), 19, Int.MAX_VALUE)
                second?.let { CueText(it, AppSecondaryText, 15, Int.MAX_VALUE) }
            }
        } else if (current) {
            CurrentSubtitle(cue.text, second, true, compact)
        } else {
            CueText(cue.text, AppMutedText, 15, 3)
        }
    }
}

@Composable
internal fun CurrentSubtitle(primary: String?, secondary: String?, hasPrimary: Boolean, compact: Boolean = false) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (hasPrimary) {
            primary?.let { CueText(it, AppPrimaryText, 26, if (compact) 3 else 6) }
            secondary?.let { CueText(it, AppSecondaryText, 17, if (compact) 2 else 4) }
        } else {
            secondary?.let { CueText(it, AppPrimaryText, 24, if (compact) 3 else 6) }
        }
    }
}

@Composable
private fun CueText(text: String, color: Color, fontSize: Int, maxLines: Int) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        color = color,
        fontSize = fontSize.sp,
        lineHeight = (fontSize * 1.4f).sp,
        textAlign = TextAlign.Center,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
