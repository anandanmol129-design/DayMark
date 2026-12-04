package com.anmol.daymark

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Full-screen sheet for viewing and organizing a stacked notebook: rename it, manage its cover image,
 * reorder/move-out/share/pin/delete child notes with compact drag mode, or add a new note inside it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotebookSheet(
    notebook: BoardCard,
    children: List<BoardCard>,
    folderColumn: BoardColumn,
    onDismiss: () -> Unit,
    onUpdateNotebook: (BoardCard) -> Unit,
    onRemoveFromNotebook: (BoardCard, String) -> Unit,
    onUngroupNotebook: (BoardCard) -> Unit,
    onDeleteNotebook: (BoardCard) -> Unit,
    onAddNoteInNotebook: (BoardColumn, String) -> Unit,
    onEditNote: (BoardCard) -> Unit,
    onDeleteNote: (BoardCard) -> Unit,
    onTogglePinned: (BoardCard) -> Unit,
    onPlaceCards: (List<String>) -> Unit
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val drag = remember { TaskDragState(scope) }
    val compactPx = with(density) { 56.dp.toPx() }
    SideEffect { drag.compactDragHeightPx = compactPx }

    var menuOpen by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var renameText by remember(notebook.id, notebook.title) { mutableStateOf(notebook.title) }
    var cropUri by remember { mutableStateOf<Uri?>(null) }
    var sharing by remember { mutableStateOf<BoardCard?>(null) }
    var pinning by remember { mutableStateOf<BoardCard?>(null) }

    val latestRemove = rememberUpdatedState(onRemoveFromNotebook)
    val latestColumnId = rememberUpdatedState(notebook.columnId)
    val pickCover = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) cropUri = uri
    }
    fun chooseCover() = pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))

    drag.extraBins = remember {
        val confirm = { haptic.performHapticFeedback(HapticFeedbackType.Confirm) }
        listOf(
            DragBin(ZenIcon.ArrowUpRight, { TodoBlue }) { note ->
                confirm()
                latestRemove.value(note, latestColumnId.value)
            },
            DragBin(ZenIcon.Share, { CalendarBlue }) { note ->
                confirm()
                scope.launch { delay(230); sharing = note }
            },
            DragBin(ZenIcon.Pin, { TodoBlue }) { note ->
                confirm()
                scope.launch { delay(230); pinning = note }
            }
        )
    }
    drag.onTargetEnter = { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
    drag.onTrash = { note -> haptic.performHapticFeedback(HapticFeedbackType.Confirm); onDeleteNote(note) }
    drag.onSlotChange = { haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
    drag.onLand = { haptic.performHapticFeedback(HapticFeedbackType.GestureEnd) }
    drag.onPlace = { order, _ -> onPlaceCards(order) }

    val ordered = remember(children) { notesInOrder(children) }
    val order = ordered.map { it.id }
    SideEffect { if (drag.folderOrders[notebook.id] != order) drag.folderOrders[notebook.id] = order }

    val isSaved = folderColumn.pageId == DEFAULT_SAVED_PAGE_ID
    val listState = rememberLazyListState()
    val header = rememberSavedBitmap(notebook.imagePath)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = false,
        containerColor = GlassSheet.copy(alpha = 1f),
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            DragEffects(drag)
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 10.dp, top = 12.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HeaderIcon(ZenIcon.ChevronLeft, "Close notebook", onClick = onDismiss)
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { renameText = notebook.title; renaming = true }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .semantics { contentDescription = "Rename notebook" }
                    ) {
                        Text(
                            notebook.title.ifBlank { "Notebook" },
                            color = TodoText,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${ordered.size} ${if (isSaved) "save" else "note"}${if (ordered.size == 1) "" else "s"}",
                            color = TodoMuted,
                            fontSize = 12.sp
                        )
                    }
                    HeaderIcon(ZenIcon.Picture, "Change cover", onClick = ::chooseCover)
                    Box {
                        HeaderIcon(ZenIcon.More, "Notebook options") { menuOpen = true }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(if (notebook.imagePath.isBlank()) "Add cover" else "Change cover") },
                                onClick = { menuOpen = false; chooseCover() }
                            )
                            if (notebook.imagePath.isNotBlank()) {
                                DropdownMenuItem(
                                    text = { Text("Remove cover") },
                                    onClick = {
                                        menuOpen = false
                                        runCatching { File(notebook.imagePath).delete() }
                                        onUpdateNotebook(notebook.copy(imagePath = ""))
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(if (isSaved) "Ungroup saves" else "Ungroup notes") },
                                onClick = { menuOpen = false; onUngroupNotebook(notebook); onDismiss() }
                            )
                            DropdownMenuItem(
                                text = { Text("Delete notebook", color = Danger) },
                                onClick = { menuOpen = false; onDeleteNotebook(notebook); onDismiss() }
                            )
                        }
                    }
                }

                val isDragging = drag.card != null
                val slotsHere = isDragging && drag.reorderable && drag.slotPage == notebook.id

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth().dragScrollArea(drag, notebook.id, listState),
                    state = listState,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (header != null) {
                        item(key = "notebook-cover") {
                            Image(
                                header,
                                contentDescription = "Notebook cover",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp)
                                    .clip(RoundedCornerShape(18.dp))
                            )
                        }
                    }
                    if (ordered.isEmpty() && !slotsHere) {
                        item(key = "notebook-empty") {
                            Column(
                                Modifier.fillMaxWidth().padding(vertical = 48.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Glyph(ZenIcon.Book, TodoMuted.copy(alpha = .7f), 40.dp)
                                Spacer(Modifier.height(10.dp))
                                Text(if (isSaved) "No saves in this notebook" else "No notes in this notebook", color = TodoMuted, fontSize = 15.sp)
                            }
                        }
                    } else {
                        items(ordered, key = { it.id }) { note ->
                            Column(Modifier.animateItem()) {
                                if (slotsHere && note.id != drag.card?.id) {
                                    val index = drag.siblings.indexOf(note.id)
                                    DropSlot(drag, index, startOpen = !drag.switched && index == drag.originSlot)
                                }
                                val rowShape = if (isDragging) CompactNoteShape else NoteShape
                                Box(
                                    Modifier.fillMaxWidth().dragRow(drag, note, notebook.id, order, rowShape) { onEditNote(note) }
                                ) {
                                    if (isDragging) CompactNoteDragRow(note, 0, isStackTarget = false)
                                    else NoteTile(note, Modifier)
                                }
                            }
                        }
                        if (slotsHere) {
                            item(key = "slot-end-${notebook.id}") {
                                DropSlot(drag, drag.siblings.size, startOpen = !drag.switched && drag.originSlot == drag.siblings.size)
                            }
                        }
                    }
                    item(key = "notebook-add") {
                        TextButton(
                            onClick = { onAddNoteInNotebook(folderColumn, notebook.id) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Add note", color = TodoBlue)
                        }
                    }
                }
            }

            TaskDragLayer(drag, CompactNoteShape) { note ->
                CompactNoteDragRow(note, 0, isStackTarget = false, inCard = false)
            }
        }
    }

    if (renaming) {
        AlertDialog(
            onDismissRequest = { renaming = false },
            containerColor = GlassDialog,
            title = { DialogBlur(); Text("Rename notebook", color = TodoText) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    placeholder = { Text("Notebook name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val clean = renameText.trim()
                        if (clean.isNotEmpty()) onUpdateNotebook(notebook.copy(title = clean))
                        renaming = false
                    },
                    enabled = renameText.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = TodoBlue)
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renaming = false }) { Text("Cancel", color = TodoMuted) }
            }
        )
    }

    cropUri?.let { uri ->
        ImageCropDialog(
            uri = uri,
            defaultAspect = CropAspect.Wide,
            onCancel = { cropUri = null },
            onResult = { path ->
                cropUri = null
                if (notebook.imagePath.isNotBlank() && notebook.imagePath != path) {
                    runCatching { File(notebook.imagePath).delete() }
                }
                onUpdateNotebook(notebook.copy(imagePath = path))
            }
        )
    }

    sharing?.let { note -> NoteShareSheet(note) { sharing = null } }
    pinning?.let { note -> NotePinSheet(note, onToggleTopPin = { onTogglePinned(note) }) { pinning = null } }
}

/**
 * Bottom sheet opened from the floating Pin drag bin, letting the user pin/unpin a note or notebook
 * to the top of its folder, or (for regular non-private notes) pin it to the notification shade.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotePinSheet(
    card: BoardCard,
    onToggleTopPin: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = GlassSheet.copy(alpha = 1f),
        dragHandle = null,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 18.dp, end = 18.dp, top = 22.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("PIN", color = TodoBlue, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp, modifier = Modifier.padding(start = 4.dp))
            Text(
                card.displayTitle.ifBlank { if (card.isNotebook) "Notebook" else "Untitled note" },
                color = TodoText,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 4.dp, bottom = 6.dp)
            )
            PinOptionRow(
                icon = ZenIcon.Pin,
                label = if (card.pinned) "Unpin from top of folder" else "Pin to top of folder",
                hint = if (card.pinned) "Return to its regular spot in the folder" else "Keep this at the top of its folder",
                active = card.pinned,
                enabled = true
            ) {
                onToggleTopPin()
                onDismiss()
            }
            if (!card.isPrivate && !card.isNotebook) {
                val (notifPinned, toggleNotif) = rememberPinToggle(card.id)
                PinOptionRow(
                    icon = ZenIcon.Bell,
                    label = if (notifPinned) "Unpin from notifications" else "Pin to notifications",
                    hint = if (notifPinned) "Remove the ongoing notification" else "Keep an ongoing notification in your shade",
                    active = notifPinned,
                    enabled = true
                ) {
                    toggleNotif()
                    onDismiss()
                }
            } else {
                PinOptionRow(
                    icon = ZenIcon.BellOff,
                    label = "Pin to notifications",
                    hint = if (card.isPrivate) "Private notes can’t be pinned to notifications" else "Notebooks can’t be pinned to notifications",
                    active = false,
                    enabled = false
                ) {}
            }
        }
    }
}

@Composable
private fun PinOptionRow(
    icon: ZenIcon,
    label: String,
    hint: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else .5f)
            .clip(shape)
            .background(if (active) GlassAccent else TodoCard)
            .border(1.dp, TodoBorder, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(TodoBlue.copy(alpha = if (active) .24f else .14f)),
            contentAlignment = Alignment.Center
        ) {
            Glyph(icon, TodoBlue, 21.dp)
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(label, color = TodoText, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(hint, color = TodoMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 1.dp))
        }
        if (active) Glyph(ZenIcon.Check, TodoBlue, 18.dp) else if (enabled) Glyph(ZenIcon.ChevronRight, TodoMuted, 18.dp)
    }
}
