package dev.andreyneto.camerinha

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlin.math.roundToInt

/** Widest text blocks inside full-screen empty states. */
private val TextMax = 520.dp

/** Exact Elvan TV Home glide easing: PathInterpolator(0.2f, 0f, 0f, 1f). */
private val GlideEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private const val GLIDE_MS = 240
private const val TINT_MS = 200

/** Shared state for the single gliding #FFE8EAED pill behind a side panel's rows. */
class PanelHighlightState {
    var containerY by mutableFloatStateOf(0f)
    var targetY by mutableFloatStateOf(0f)
    var targetHeight by mutableFloatStateOf(0f)
    var visible by mutableStateOf(false)
}

private val LocalPanelHighlight = compositionLocalOf<PanelHighlightState?> { null }

/** D-pad scrolling: keeps the focused row comfortably near 30% down the viewport. */
@OptIn(ExperimentalFoundationApi::class)
private val PivotSpec = object : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val pivot = containerSize * 0.3f
        val target = if (size <= containerSize && containerSize - pivot < size) containerSize - size else pivot
        return offset - target
    }
}

private fun TextStyle.centered() = copy(platformStyle = PlatformTextStyle(includeFontPadding = false))

/**
 * Exact Elvan TV Home (Munnil TV) Google TV edge-to-edge side panel with the single
 * gliding #FFE8EAED highlight pill and synchronized text/icon cross-fade.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TwoPane(
    title: String,
    body: String?,
    scrollState: ScrollState = rememberScrollState(),
    actions: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val highlight = remember(title) { PanelHighlightState() }
    val density = LocalDensity.current
    val pillY by animateFloatAsState(
        targetValue = highlight.targetY,
        animationSpec = tween(durationMillis = GLIDE_MS, easing = GlideEasing),
        label = "pillY",
    )
    val pillHeightDp by animateDpAsState(
        targetValue = with(density) { highlight.targetHeight.toDp() },
        animationSpec = tween(durationMillis = 160, easing = GlideEasing),
        label = "pillH",
    )
    val pillAlpha by animateFloatAsState(
        targetValue = if (highlight.visible) 1f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "pillAlpha",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Tones.sidePanel)
            .padding(top = 34.dp, bottom = 20.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleLarge.copy(
                fontSize = 24.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.Bold,
            ).centered(),
            color = Tones.panelText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
        if (!body.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp, lineHeight = 16.sp).centered(),
                color = Tones.panelTextDim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 32.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        CompositionLocalProvider(
            LocalBringIntoViewSpec provides PivotSpec,
            LocalPanelHighlight provides highlight,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                // Single gliding highlight pill matching Elvan TV Home's menu_highlight.xml
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(pillHeightDp.coerceAtLeast(1.dp))
                        .offset { IntOffset(0, pillY.roundToInt()) }
                        .graphicsLayer { alpha = pillAlpha }
                        .background(Tones.panelFocusBg, RoundedCornerShape(28.dp)),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (actions != null) {
                        actions()
                        Spacer(Modifier.height(6.dp))
                    }
                    content()
                }
            }
        }
    }
}

/** Subtle 1dp divider between groups inside the side panel (matching Elvan TV Home). */
@Composable
fun PanelDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .height(1.dp)
            .background(Color(0x18FFFFFF)),
    )
}

/** Subtle section label matching Elvan TV Home's SettingsGroupLabel. */
@Composable
fun Section(@DrawableRes icon: Int, title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                lineHeight = 14.sp,
                letterSpacing = 0.9.sp,
                fontWeight = FontWeight.Medium,
            ).centered(),
            color = Tones.panelTextDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
        )
        content()
    }
}

/**
 * Transparent row whose position/height drives the shared gliding #FFE8EAED pill.
 * Fixed crisp heights + includeFontPadding=false ensure Tamil & English stay optically dead-center.
 */
@Composable
private fun GlidingRow(
    onClick: () -> Unit,
    modifier: Modifier,
    heightDp: Int,
    active: Boolean = false,
    content: @Composable RowScope.(mainColor: Color, dimColor: Color) -> Unit,
) {
    val highlight = LocalPanelHighlight.current
    var focused by remember { mutableStateOf(false) }
    var rowTopY by remember { mutableFloatStateOf(0f) }
    var rowHeightPx by remember { mutableFloatStateOf(0f) }

    val mainColor by animateColorAsState(
        targetValue = if (focused) Tones.panelFocusText else Tones.panelText,
        animationSpec = tween(TINT_MS),
        label = "rowMain",
    )
    val dimColor by animateColorAsState(
        targetValue = if (focused) Tones.panelFocusDim else Tones.panelTextDim,
        animationSpec = tween(TINT_MS),
        label = "rowDim",
    )

    val restBg = if (active) Color(0x22FFFFFF) else Color.Transparent

    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .onGloballyPositioned { coords ->
                rowTopY = coords.positionInParent().y
                rowHeightPx = coords.size.height.toFloat()
                if (focused && highlight != null && rowHeightPx > 0f) {
                    highlight.targetY = rowTopY
                    highlight.targetHeight = rowHeightPx
                    highlight.visible = true
                }
            }
            .onFocusChanged { state ->
                focused = state.isFocused
                if (state.isFocused && highlight != null && rowHeightPx > 0f) {
                    highlight.targetY = rowTopY
                    highlight.targetHeight = rowHeightPx
                    highlight.visible = true
                }
            },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(28.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = restBg,
            contentColor = Tones.panelText,
            focusedContainerColor = Color.Transparent,
            focusedContentColor = Tones.panelFocusText,
            pressedContainerColor = Color.Transparent,
            pressedContentColor = Tones.panelFocusText,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = Tones.panelText.copy(alpha = 0.38f),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = 0.99f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) { content(mainColor, dimColor) }
    }
}

/**
 * Leading 20dp icon, optically centered 15sp title, optional 12sp subtitle, optional trailing chevron or dot.
 */
@Composable
fun SettingsRow(
    @DrawableRes icon: Int,
    label: String,
    value: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    showChevron: Boolean = false,
    trailingText: String? = null,
    statusDotColor: Color? = null,
) {
    val twoLine = !value.isNullOrBlank()
    GlidingRow(onClick, modifier, heightDp = if (twoLine) 56 else 48, active = active) { mainColor, dimColor ->
        if (icon != 0) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = mainColor,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontSize = 15.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.Medium,
                ).centered(),
                color = mainColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (twoLine) {
                Spacer(Modifier.height(2.dp))
                Text(
                    value.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 12.sp,
                        lineHeight = 15.sp,
                    ).centered(),
                    color = dimColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (statusDotColor != null) {
            Box(Modifier.size(8.dp).background(statusDotColor, CircleShape))
        }
        if (!trailingText.isNullOrBlank()) {
            Text(
                trailingText,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp, lineHeight = 15.sp).centered(),
                color = dimColor,
                maxLines = 1,
            )
        }
        if (showChevron) {
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = dimColor,
            )
        }
    }
}

/** Form field row matching Elvan TV Home's gliding pill design. */
@Composable
fun FieldRow(
    label: String,
    value: String,
    placeholder: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    choice: Boolean = false,
) {
    GlidingRow(onClick, modifier, heightDp = 56) { mainColor, dimColor ->
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 11.5.sp, lineHeight = 14.sp).centered(),
                color = dimColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                value,
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium).centered(),
                color = if (placeholder) dimColor else mainColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            painterResource(if (choice) R.drawable.ic_arrow_drop_down else R.drawable.ic_edit),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = dimColor,
        )
    }
}

/** Box-free legal/about document section modeled after Udukkai's LegalScreen. */
@Composable
fun DocSection(heading: String, body: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            heading,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Bold,
            ).centered(),
            color = Tones.panelText,
        )
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            ).centered(),
            color = Tones.panelTextDim,
        )
    }
}

/** Row-shaped non-focusable status indicator. */
@Composable
fun PlaceholderRow(@DrawableRes icon: Int, text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = Tones.panelTextDim,
        )
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 14.sp, lineHeight = 18.sp).centered(),
            color = Tones.panelTextDim,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Error message block inside the side panel. */
@Composable
fun ErrorNote(text: String) {
    val c = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .background(c.errorContainer, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(painterResource(R.drawable.ic_error), contentDescription = null, modifier = Modifier.size(20.dp), tint = c.onErrorContainer)
        Text(text, style = MaterialTheme.typography.bodyMedium.centered(), color = c.onErrorContainer)
    }
}

/** Neutral helper/progress note inside the panel. */
@Composable
fun InfoText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.5.sp, lineHeight = 17.sp).centered(),
        color = Tones.panelTextDim,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/** Full-screen empty state when no cameras are saved yet. */
@Composable
fun EmptyState(
    @DrawableRes icon: Int,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    badge: Boolean = true,
    centered: Boolean = false,
) {
    Column(
        modifier = modifier.widthIn(max = TextMax),
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val badgeSize = if (badge) 96.dp else 72.dp
        Box(
            modifier = Modifier
                .size(badgeSize)
                .background(Tones.containerHigh, RoundedCornerShape(if (badge) 32.dp else 24.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(badgeSize / 2),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.size(4.dp))
        Text(
            title,
            style = MaterialTheme.typography.headlineSmall.centered(),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        )
        Text(
            body,
            style = MaterialTheme.typography.bodyLarge.centered(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        )
    }
}

/** Filled pill button matching Elvan TV Home's menu_highlight pill style. */
@Composable
fun PrimaryPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = ButtonDefaults.shape(RoundedCornerShape(28.dp)),
        scale = ButtonDefaults.scale(focusedScale = 1f, pressedScale = 0.98f),
        colors = ButtonDefaults.colors(
            containerColor = Tones.panelPillIdle,
            contentColor = Tones.panelText,
            focusedContainerColor = Tones.panelFocusBg,
            focusedContentColor = Tones.panelFocusText,
            pressedContainerColor = Tones.panelFocusBg,
            pressedContentColor = Tones.panelFocusText,
            disabledContainerColor = Tones.panelPillIdle,
            disabledContentColor = Tones.panelText.copy(alpha = 0.38f),
        ),
        content = content,
    )
}
