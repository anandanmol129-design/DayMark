package com.anmol.daymark

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Controls whether text fields inside the note editor may establish an IME session and show the keyboard. */
@Stable
internal class NoteKeyboardGate(initialAllowed: Boolean = false) {
    var allowed by mutableStateOf(initialAllowed); private set
    fun allow() { allowed = true }
    fun suppress() { allowed = false }
}

/**
 * Intercepts IME session startup and [SoftwareKeyboardController.show] inside [content] so long-press text
 * selection or programmatic focus never pops out the keyboard unless [gate] has been explicitly opened.
 */
@Composable
internal fun NoteKeyboardGateHost(gate: NoteKeyboardGate, content: @Composable () -> Unit) {
    val baseKeyboard = LocalSoftwareKeyboardController.current
    val gatedKeyboard = remember(gate, baseKeyboard) {
        object : SoftwareKeyboardController {
            override fun show() {
                if (gate.allowed) baseKeyboard?.show()
            }
            override fun hide() {
                baseKeyboard?.hide()
            }
        }
    }
    val interceptor = remember(gate) {
        PlatformTextInputInterceptor { request, nextHandler ->
            if (!gate.allowed) snapshotFlow { gate.allowed }.first { it }
            nextHandler.startInputMethod(request)
        }
    }
    InterceptPlatformTextInput(interceptor) {
        CompositionLocalProvider(LocalSoftwareKeyboardController provides gatedKeyboard) {
            content()
        }
    }
}

/** Opens [gate] on a genuine short tap while ignoring long-press selection, scrolls, or caller-excluded targets. */
internal fun Modifier.allowKeyboardOnTap(
    gate: NoteKeyboardGate,
    isScrolling: () -> Boolean = { false },
    onDown: () -> Unit = {},
    ignoreTap: () -> Boolean = { false }
): Modifier = pointerInput(gate) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        onDown()
        val downPos = down.position
        val downTime = down.uptimeMillis
        val wasScrolling = isScrolling()
        val slop = viewConfiguration.touchSlop
        val longPressMs = viewConfiguration.longPressTimeoutMillis
        var moved = false
        var upTime = downTime
        var cancelled = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null) {
                cancelled = true
                break
            }
            if ((change.position - downPos).getDistance() > slop) moved = true
            if (!change.pressed) {
                upTime = change.uptimeMillis
                break
            }
        }
        if (!cancelled && !moved && !wasScrolling && upTime - downTime < longPressMs && !ignoreTap()) {
            gate.allow()
        }
    }
}

/** Callbacks provided by the currently focused note editor field for the custom selection toolbar. */
internal class NoteSelectionActions {
    var hasSelection by mutableStateOf<() -> Boolean>({ false })
    var onShare by mutableStateOf<(() -> Unit)?>(null)
    var onRemove by mutableStateOf<(() -> Unit)?>(null)
    var onBold by mutableStateOf<(() -> Unit)?>(null)
    var onItalic by mutableStateOf<(() -> Unit)?>(null)
    var onHighlight by mutableStateOf<(() -> Unit)?>(null)
    var onStrike by mutableStateOf<(() -> Unit)?>(null)
    var onHeading by mutableStateOf<((Int) -> Unit)?>(null)
    var onBullet by mutableStateOf<(() -> Unit)?>(null)
    var onQuote by mutableStateOf<(() -> Unit)?>(null)
}

/** Suppresses the platform's fallback ActionMode toolbar when [NoteTextContextMenuHost] is active. */
private object NoOpTextToolbar : TextToolbar {
    override val status: TextToolbarStatus = TextToolbarStatus.Hidden
    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?
    ) = Unit

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
        onAutofillRequested: (() -> Unit)?
    ) = Unit

    override fun hide() = Unit
}

/** Public-API [TextContextMenuProvider] that holds the active selection session for [NoteTextContextMenuHost]. */
private class DaymarkTextContextMenuProvider : TextContextMenuProvider {
    class ActiveSession(
        val dataProvider: TextContextMenuDataProvider,
        private val continuation: CancellableContinuation<Unit>
    ) : TextContextMenuSession {
        override fun close() {
            if (continuation.isActive) continuation.resume(Unit)
        }
    }

    var activeSession by mutableStateOf<ActiveSession?>(null)
        private set

    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
        activeSession?.close()
        suspendCancellableCoroutine { cont ->
            val session = ActiveSession(dataProvider, cont)
            activeSession = session
            cont.invokeOnCancellation {
                if (activeSession === session) activeSession = null
            }
        }
        activeSession = null
    }

    fun cancel() {
        activeSession?.close()
        activeSession = null
    }
}

/**
 * Replaces Android's default floating text toolbar inside [content] with a DayMark-styled glass pill
 * offering standard clipboard actions alongside Remove and inline/block formatting when enabled in [actions].
 */
@Composable
internal fun NoteTextContextMenuHost(actions: NoteSelectionActions, content: @Composable () -> Unit) {
    val provider = remember { DaymarkTextContextMenuProvider() }
    var hostCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    DisposableEffect(provider) { onDispose { provider.cancel() } }

    CompositionLocalProvider(
        LocalTextToolbar provides NoOpTextToolbar,
        LocalTextContextMenuToolbarProvider provides provider
    ) {
        Box(Modifier.onGloballyPositioned { hostCoords = it }) {
            content()
            val session = provider.activeSession
            val coords = hostCoords
            if (session != null && coords != null && coords.isAttached) {
                NoteSelectionContextMenuPopup(
                    session = session,
                    dataProvider = session.dataProvider,
                    coords = coords,
                    actions = actions
                )
            }
        }
    }
}

@Composable
private fun NoteSelectionContextMenuPopup(
    session: TextContextMenuSession,
    dataProvider: TextContextMenuDataProvider,
    coords: LayoutCoordinates,
    actions: NoteSelectionActions
) {
    val rect = dataProvider.contentBounds(coords)
    val topLeft = coords.localToWindow(rect.topLeft)
    val bottomRight = coords.localToWindow(rect.bottomRight)
    val selectionLeft = minOf(topLeft.x, bottomRight.x).roundToInt()
    val selectionTop = minOf(topLeft.y, bottomRight.y).roundToInt()
    val selectionRight = maxOf(topLeft.x, bottomRight.x).roundToInt()
    val selectionBottom = maxOf(topLeft.y, bottomRight.y).roundToInt()

    val items = dataProvider.data().components.filterIsInstance<TextContextMenuItem>()
    val standard = listOf(
        TextContextMenuKeys.CutKey to "Cut",
        TextContextMenuKeys.CopyKey to "Copy",
        TextContextMenuKeys.PasteKey to "Paste",
        TextContextMenuKeys.SelectAllKey to "Select all"
    ).mapNotNull { (key, label) -> items.firstOrNull { it.key == key }?.let { label to it } }

    val hasSel = actions.hasSelection()
    val showShare = hasSel && actions.onShare != null
    val showRemove = hasSel && actions.onRemove != null
    val hasFormatting = hasSel && listOf(
        actions.onHighlight, actions.onHeading, actions.onBold,
        actions.onItalic, actions.onStrike, actions.onBullet, actions.onQuote
    ).any { it != null }
    if (standard.isEmpty() && !showShare && !showRemove && !hasFormatting) return

    var headingsExpanded by remember(session) { mutableStateOf(false) }
    val density = LocalDensity.current
    val marginPx = with(density) { 12.dp.roundToPx() }
    val gapPx = with(density) { 10.dp.roundToPx() }
    val padPx = with(density) { 12.dp.roundToPx() }
    val positionProvider = remember(selectionLeft, selectionTop, selectionRight, selectionBottom, marginPx, gapPx, padPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize
            ): IntOffset {
                val centerX = (selectionLeft + selectionRight) / 2
                val minX = marginPx - padPx
                val maxX = (windowSize.width - popupContentSize.width - marginPx + padPx).coerceAtLeast(minX)
                val x = (centerX - popupContentSize.width / 2).coerceIn(minX, maxX)
                val visibleH = popupContentSize.height - 2 * padPx
                val aboveTop = selectionTop - gapPx - visibleH
                val belowTop = selectionBottom + gapPx
                val maxTop = (windowSize.height - visibleH - marginPx).coerceAtLeast(marginPx)
                val visibleTop = (if (aboveTop >= marginPx) aboveTop else belowTop).coerceIn(marginPx, maxTop)
                return IntOffset(x, visibleTop - padPx)
            }
        }
    }

    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = { session.close() },
        properties = PopupProperties(focusable = false, dismissOnBackPress = false, dismissOnClickOutside = false)
    ) {
        val shape = RoundedCornerShape(18.dp)
        val maxWidth = LocalConfiguration.current.screenWidthDp.dp - 24.dp
        Box(
            Modifier
                .padding(12.dp)
                .widthIn(max = maxWidth)
                .shadow(14.dp, shape)
                .clip(shape)
                .background(SheetSolid)
                .border(GlassStroke, shape)
                .padding(horizontal = 6.dp, vertical = 5.dp)
        ) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                standard.forEach { (label, item) ->
                    MenuChip(label = label) { item.onClick(session) }
                }
                if (showShare) {
                    MenuChip(label = "Share") {
                        actions.onShare?.invoke()
                        session.close()
                    }
                }
                if (showRemove) {
                    MenuChip(
                        label = "Remove",
                        color = Danger,
                        background = Danger.copy(alpha = if (Look.light) .10f else .14f)
                    ) {
                        actions.onRemove?.invoke()
                        session.close()
                    }
                }
                if (hasFormatting) {
                    Box(
                        Modifier
                            .padding(horizontal = 3.dp)
                            .width(1.dp)
                            .height(18.dp)
                            .background(TodoBorder)
                    )
                    actions.onHighlight?.let { onHighlight ->
                        MenuChip(
                            label = "Highlight",
                            color = TodoText,
                            background = Amber.copy(alpha = if (Look.light) .26f else .22f),
                            onClick = onHighlight
                        )
                    }
                    actions.onHeading?.let { onHeading ->
                        MenuChip(
                            label = "H",
                            fontWeight = FontWeight.SemiBold,
                            background = if (headingsExpanded) GlassAccent else Color.Transparent
                        ) { headingsExpanded = !headingsExpanded }
                        if (headingsExpanded) {
                            listOf("H1" to 1, "H2" to 2, "H3" to 3, "Aa" to 0).forEach { (label, level) ->
                                MenuChip(
                                    label = label,
                                    fontWeight = if (level > 0) FontWeight.SemiBold else FontWeight.Medium,
                                    background = TodoCardRaised
                                ) {
                                    onHeading(level)
                                    headingsExpanded = false
                                }
                            }
                        }
                    }
                    actions.onBold?.let { onBold -> MenuChip(label = "B", fontWeight = FontWeight.Bold, onClick = onBold) }
                    actions.onItalic?.let { onItalic -> MenuChip(label = "I", fontStyle = FontStyle.Italic, onClick = onItalic) }
                    actions.onStrike?.let { onStrike -> MenuChip(label = "S", textDecoration = TextDecoration.LineThrough, onClick = onStrike) }
                    actions.onBullet?.let { onBullet -> MenuChip(label = "List", onClick = onBullet) }
                    actions.onQuote?.let { onQuote -> MenuChip(label = "Quote", onClick = onQuote) }
                }
            }
        }
    }
}

@Composable
private fun MenuChip(
    label: String,
    color: Color = TodoText,
    background: Color = Color.Transparent,
    fontWeight: FontWeight = FontWeight.Medium,
    fontStyle: FontStyle = FontStyle.Normal,
    textDecoration: TextDecoration? = null,
    onClick: () -> Unit
) {
    Text(
        text = label,
        color = color,
        fontSize = 13.sp,
        fontWeight = fontWeight,
        fontStyle = fontStyle,
        textDecoration = textDecoration,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(background)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp)
    )
}
