package com.anmol.daymark

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.height

import androidx.compose.foundation.layout.width

import androidx.compose.foundation.layout.fillMaxHeight

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun rememberSavedBitmap(path: String): ImageBitmap? {
    val bitmap by produceState<ImageBitmap?>(null, path) {
        value = if (path.isBlank()) null else withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 1000) sample *= 2
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
            }.getOrNull()
        }
    }
    return bitmap
}

/**
 * Two-column masonry of saved images, links and snippets. Tap a save to open it (a bare picture opens full screen);
 * hold one to lift it, move it to rearrange the grid (others slide out of the way), hold over another card's center
 * to stack into a notebook, drag near the top or bottom to scroll, or drop on the share, pin, Private or trash bins.
 */
@Composable
internal fun SavedGrid(
    saves: List<BoardCard>,
    childrenByNotebook: Map<String, List<BoardCard>>,
    drag: TaskDragState,
    folderId: String,
    onOpen: (BoardCard) -> Unit,
    onOpenNotebook: (BoardCard) -> Unit,
    modifier: Modifier
) {
    var viewing by remember { mutableStateOf<BoardCard?>(null) }
    val gridState = rememberLazyStaggeredGridState()
    val folderOrder = remember(saves) { saves.map { it.id } }
    val gridDraggingHere = drag.card != null && drag.gridReorder && drag.slotPage == folderId
    val displaySaves = remember(saves, drag.card?.id, drag.activeSlot, gridDraggingHere) {
        if (gridDraggingHere) reorderCardsForDrag(saves, drag.card?.id, drag.activeSlot) else saves
    }
    val slotOutline = veil(.32f)
    val slotWash = veil(.05f)
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Fixed(2),
        state = gridState,
        modifier = modifier.dragScrollArea(drag, folderId, gridState),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 14.dp),
        verticalItemSpacing = 10.dp,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(displaySaves, key = { it.id }) { save ->
            val lifted = drag.card?.id == save.id
            val showSlotOutline = lifted && drag.gridReorder && drag.slot >= 0 && !drag.overBin && drag.stackTargetId == null
            Box(
                Modifier
                    .animateItem()
                    .drawBehind {
                        if (!showSlotOutline) return@drawBehind
                        val inset = 3.dp.toPx()
                        val r = CornerRadius(18.dp.toPx())
                        val box = Size(size.width - inset * 2, size.height - inset * 2)
                        if (box.width <= 0f || box.height <= 0f) return@drawBehind
                        drawRoundRect(slotWash, Offset(inset, inset), box, r)
                        drawRoundRect(
                            slotOutline,
                            Offset(inset, inset),
                            box,
                            r,
                            style = Stroke(
                                1.5.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))
                            )
                        )
                    }
            ) {
                val isTarget = drag.stackTargetId == save.id
                val rowModifier = Modifier.dragRow(
                    drag = drag,
                    card = save,
                    folderId = folderId,
                    folderOrder = folderOrder,
                    shape = SaveShape,
                    gridMode = true
                ) {
                    when {
                        save.isNotebook -> onOpenNotebook(save)
                        save.title.isBlank() && save.details.isBlank() && save.link.isBlank() && save.imagePath.isNotBlank() -> viewing = save
                        else -> onOpen(save)
                    }
                }
                if (save.isNotebook) {
                    SavedNotebookTile(save, childrenByNotebook[save.id].orEmpty(), isStackTarget = isTarget, modifier = rowModifier)
                } else {
                    SaveTile(save, isStackTarget = isTarget, modifier = rowModifier)
                }
            }
        }
    }
    viewing?.let { save -> SavedImageViewer(save) { viewing = null } }
}

internal val SaveShape = RoundedCornerShape(18.dp)

/** Full-screen view of a saved image; tap anywhere to close. */
@Composable
internal fun SavedImageViewer(save: BoardCard, onDismiss: () -> Unit) = ImageViewer(save.imagePath, onDismiss)

/** Full-screen view of a stored picture: pinch to zoom, drag to look around, tap to close. */
@Composable
internal fun ImageViewer(path: String, onDismiss: () -> Unit) {
    val bitmap = rememberSavedBitmap(path)
    var zoom by remember { mutableStateOf(1f) }
    var pan by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(Color(0xF0000000))
                .pointerInput(Unit) { detectTapGestures(onTap = { onDismiss() }, onDoubleTap = { zoom = if (zoom > 1f) 1f else 2.5f; pan = androidx.compose.ui.geometry.Offset.Zero }) }
                .pointerInput(Unit) {
                    detectTransformGestures { _, move, scale, _ ->
                        zoom = (zoom * scale).coerceIn(1f, 6f)
                        pan = if (zoom == 1f) androidx.compose.ui.geometry.Offset.Zero else pan + move
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            bitmap?.let {
                Image(
                    it, contentDescription = null, contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(16.dp).graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y }
                )
            }
        }
    }
}

@Composable
private fun SaveTile(save: BoardCard, isStackTarget: Boolean, modifier: Modifier) {
    val border = if (isStackTarget) BorderStroke(2.dp, TodoBlue) else GlassStroke
    val bg = if (isStackTarget) GlassAccent else TodoCard
    Surface(color = bg, shape = SaveShape, border = border, modifier = modifier.glassBlur(SaveShape).fillMaxWidth()) {
        SaveTileContent(save)
    }
}

/** A stacked notebook card inside the Saved grid, showing its cover (or child preview) and stacked bottom strips. */
@Composable
private fun SavedNotebookTile(
    notebook: BoardCard,
    children: List<BoardCard>,
    isStackTarget: Boolean,
    modifier: Modifier
) {
    val border = if (isStackTarget) BorderStroke(2.dp, TodoBlue) else GlassStroke
    val bg = if (isStackTarget) GlassAccent else TodoCard
    Column(modifier.fillMaxWidth()) {
        Surface(color = bg, shape = SaveShape, border = border, modifier = Modifier.glassBlur(SaveShape).fillMaxWidth()) {
            SavedNotebookTileContent(notebook, children)
        }
        val stripShape = RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp)
        Box(
            Modifier
                .padding(horizontal = 12.dp)
                .fillMaxWidth()
                .height(5.dp)
                .clip(stripShape)
                .background(TodoCard)
                .border(GlassStroke, stripShape)
        )
        Box(
            Modifier
                .padding(horizontal = 22.dp)
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp))
                .background(TodoCard.copy(alpha = TodoCard.alpha * .65f))
        )
    }
}

/** Inner content of a Saved notebook tile, also drawn when lifted during drag. */
@Composable
internal fun SavedNotebookTileContent(notebook: BoardCard, children: List<BoardCard>) {
    val orderedChildren = remember(children) { notesInOrder(children) }
    val coverPath = notebook.imagePath.ifBlank { orderedChildren.firstOrNull { it.imagePath.isNotBlank() }?.imagePath.orEmpty() }
    val bitmap = rememberSavedBitmap(coverPath)
    val countText = "${children.size} save${if (children.size == 1) "" else "s"}"
    Column {
        bitmap?.let { Image(it, contentDescription = null, contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxWidth()) }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier
                        .clip(CircleShape)
                        .background(TodoBlue.copy(alpha = .14f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Glyph(ZenIcon.Book, TodoBlue, 12.dp)
                    Text(countText, color = TodoBlue, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                if (notebook.pinned) Glyph(ZenIcon.Pin, TodoBlue, 12.dp)
            }
            Text(
                notebook.title.ifBlank { "Notebook" },
                color = TodoText,
                fontSize = 15.sp,
                lineHeight = 20.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (coverPath.isBlank() && orderedChildren.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    orderedChildren.take(3).forEach { child ->
                        val label = child.title.ifBlank {
                            child.link.takeIf { it.isNotBlank() }?.let(Saves::domainOf) ?: child.displayTitle
                        }
                        Text(
                            "• $label",
                            color = TodoText.copy(alpha = .75f),
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (orderedChildren.size > 3) {
                        Text(
                            "+ ${orderedChildren.size - 3} more",
                            color = TodoMuted,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}

/** What a save shows: its picture, then title, a short preview, your comment and the link. Also drawn while it's held. */
@Composable
internal fun SaveTileContent(save: BoardCard) {
    val bitmap = rememberSavedBitmap(save.imagePath)
    Column {
        bitmap?.let { Image(it, contentDescription = null, contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxWidth()) }
        if (save.title.isNotBlank() || save.link.isNotBlank() || save.details.isNotBlank() || save.comment.isNotBlank()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (save.title.isNotBlank()) Text(save.title, color = TodoText, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                val body = remember(save.details) { Markdown.preview(Transcripts.withoutTranscript(save.details), 220) }
                if (body.isNotBlank()) Text(body, color = TodoText.copy(alpha = .7f), fontSize = 13.sp, lineHeight = 18.sp, maxLines = 6, overflow = TextOverflow.Ellipsis)
                if (save.comment.isNotBlank()) CommentPreview(save.comment, 4)
                if (save.link.isNotBlank()) androidx.compose.foundation.layout.Row(Modifier.padding(top = 2.dp)) {
                    Glyph(ZenIcon.Link, TodoBlue, 12.dp, modifier = Modifier.padding(top = 3.dp, end = 5.dp))
                    Text(save.link, color = TodoBlue, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

internal fun openLink(context: android.content.Context, url: String) {
    if (url.isBlank()) return
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** A remark shown under saved content: sand accent bar, slightly italic, so it reads as yours. */
@Composable
internal fun CommentPreview(text: String, maxLines: Int, modifier: Modifier = Modifier) {
    androidx.compose.foundation.layout.Row(modifier.padding(top = 4.dp).height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
        Box(Modifier.padding(end = 8.dp).width(2.dp).fillMaxHeight().background(Amber.copy(alpha = .7f)))
        Text(text, color = Amber, fontSize = 13.sp, lineHeight = 18.sp, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}
