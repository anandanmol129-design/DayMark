package com.anmol.daymark

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

@Composable
internal fun NotesPagesScreen(
    pages: List<BoardPage>,
    allColumns: List<BoardColumn>,
    cards: List<BoardCard>,
    selectedPageId: String,
    onSelectPage: (String) -> Unit,
    onNewPage: () -> Unit,
    onDeletePage: (BoardPage) -> Unit,
    onRenamePage: (BoardPage) -> Unit = {},
    onEditCard: (BoardCard) -> Unit,
    onPickImages: () -> Unit,
    onAddCard: (BoardColumn) -> Unit,
    onMoveCard: (BoardCard, BoardColumn) -> Unit,
    onToggleImportant: (BoardCard) -> Unit,
    onDelete: (BoardCard) -> Unit,
    privateOpen: Boolean = false,
    onTogglePrivate: (BoardCard) -> Unit = {},
    onLockPrivate: () -> Unit = {},
    onPlaceCards: (List<String>, String?, BoardColumn?) -> Unit = { _, _, _ -> },
    onMovePage: (String, Int) -> Unit = { _, _ -> },
    onTogglePinned: (BoardCard) -> Unit = {},
    onStackNotes: (BoardCard, BoardCard) -> Unit = { _, _ -> },
    onUpdateNotebook: (BoardCard) -> Unit = {},
    onRemoveFromNotebook: (BoardCard, String) -> Unit = { _, _ -> },
    onUngroupNotebook: (BoardCard) -> Unit = {},
    onAddNoteInNotebook: (BoardColumn, String) -> Unit = { _, _ -> }
) {
    val columnsMode = Layouts.columns(Layouts.NOTES)
    val selectedIndex = pages.indexOfFirst { it.id == selectedPageId }.coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = selectedIndex, pageCount = { pages.size.coerceAtLeast(1) })
    val scope = rememberCoroutineScope()
    val latestPages = rememberUpdatedState(pages)
    val chips = rememberLazyListState()
    val barState = rememberFolderBarState(chips)

    val saved = remember(pages) { pages.firstOrNull { it.id == DEFAULT_SAVED_PAGE_ID } }
    val folders = remember(pages) { pages.filter { it.id != DEFAULT_SAVED_PAGE_ID } }
    val listPager = rememberPagerState(
        initialPage = if (saved != null && selectedPageId == saved.id) 1 else 0,
        pageCount = { if (saved != null) 2 else 1 }
    )
    val notesListState = rememberLazyListState()
    var programmaticListScroll by remember { mutableStateOf(false) }

    val lastIds = remember { arrayOf(pages.map { it.id }) }
    LaunchedEffect(selectedPageId, pages, columnsMode) {
        val ids = pages.map { it.id }
        val reordered = ids != lastIds[0] && ids.toSet() == lastIds[0].toSet()
        lastIds[0] = ids
        val target = ids.indexOf(selectedPageId)
        if (target >= 0 && target != pagerState.currentPage && columnsMode) {
            if (reordered) pagerState.scrollToPage(target)
            else pagerState.animateScrollToPage(target, animationSpec = PageSpring)
        }
    }
    LaunchedEffect(pagerState, columnsMode) {
        if (!columnsMode) return@LaunchedEffect
        snapshotFlow { pagerState.currentPage }.drop(1).collect { pageIndex ->
            latestPages.value.getOrNull(pageIndex)?.let { onSelectPage(it.id) }
            runCatching { chips.animateScrollToItem(pageIndex) }
        }
    }

    // Hold a note to lift it: drop it between notes to reorder, on another note/notebook to stack,
    // on a folder chip or screen edge to move it, or on the share, pin, lock or trash bins under the list.
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val drag = remember { TaskDragState(scope) }
    var sharing by remember { mutableStateOf<BoardCard?>(null) }
    var pinning by remember { mutableStateOf<BoardCard?>(null) }
    var openNotebookId by remember { mutableStateOf<String?>(null) }
    val togglePrivate = rememberUpdatedState(onTogglePrivate)
    val latestStackNotes = rememberUpdatedState(onStackNotes)
    val latestCards = rememberUpdatedState(cards)

    val childrenByNotebook = remember(cards) {
        cards.filter { it.notebookId.isNotBlank() }.groupBy { it.notebookId }
    }
    val savedColumns = remember(allColumns) {
        allColumns.filter { it.pageId == DEFAULT_SAVED_PAGE_ID }.map { it.id }.toSet()
    }
    val savedCardIds = remember(cards, savedColumns) {
        cards.filter { it.columnId in savedColumns }.map { it.id }.toSet()
    }

    val notesByFolder = remember(cards, folders, allColumns) {
        folders.map { page ->
            val ids = allColumns.filter { it.pageId == page.id }.map { it.id }.toSet()
            page to notesInOrder(cards.filter { it.columnId in ids && it.notebookId.isBlank() })
        }
    }
    val sectionItemIndices = remember(notesByFolder, drag.card, drag.reorderable, drag.slotPage) {
        var idx = 0
        HashMap<String, Int>(notesByFolder.size).apply {
            notesByFolder.forEach { (page, notes) ->
                put(page.id, idx)
                idx += 1 // SectionLabel
                if (notes.isEmpty() && !(drag.card != null && drag.reorderable && drag.slotPage == page.id)) idx += 1
                idx += notes.size
                idx += 1 // slot-end
            }
        }
    }
    val visibleListPageId by remember(saved, folders) {
        derivedStateOf {
            if (listPager.currentPage == 1 && saved != null) saved.id
            else folders.lastOrNull { (sectionItemIndices[it.id] ?: Int.MAX_VALUE) <= notesListState.firstVisibleItemIndex }?.id
                ?: folders.firstOrNull()?.id.orEmpty()
        }
    }
    LaunchedEffect(columnsMode) {
        if (columnsMode) return@LaunchedEffect
        snapshotFlow { visibleListPageId }.drop(1).collect { id ->
            if (!programmaticListScroll && id.isNotEmpty()) {
                onSelectPage(id)
                val chipIdx = latestPages.value.indexOfFirst { it.id == id }
                if (chipIdx >= 0) runCatching { chips.animateScrollToItem(chipIdx) }
            }
        }
    }

    val current = pages.getOrNull(pagerState.currentPage)
    val selectedChipId = if (columnsMode) current?.id.orEmpty()
    else if (listPager.currentPage == 1 && saved != null) saved.id
    else selectedPageId.takeIf { id -> pages.any { it.id == id } } ?: folders.firstOrNull()?.id.orEmpty()

    val compactHeightPx = with(density) { 56.dp.toPx() }
    val onSavedPage = if (columnsMode) current?.id == DEFAULT_SAVED_PAGE_ID else listPager.currentPage == 1
    val isNoteDrag = drag.card != null && drag.card?.columnId !in savedColumns
    val wantCompactPx = if (drag.card != null) {
        if (isNoteDrag) compactHeightPx else 0f
    } else {
        if (!onSavedPage) compactHeightPx else 0f
    }
    SideEffect { drag.compactDragHeightPx = wantCompactPx }

    drag.extraBins = remember {
        val confirm = { haptic.performHapticFeedback(HapticFeedbackType.Confirm) }
        listOf(
            // The sheets open once the note has flown into the bin.
            DragBin(ZenIcon.Share, { CalendarBlue }) { note -> confirm(); scope.launch { delay(230); sharing = note } },
            DragBin(ZenIcon.Pin, { TodoBlue }) { note -> confirm(); scope.launch { delay(230); pinning = note } },
            DragBin(ZenIcon.Lock, { Amber }) { note -> confirm(); togglePrivate.value(note) }
        )
    }
    drag.onTargetEnter = { haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }
    drag.onTrash = { note -> haptic.performHapticFeedback(HapticFeedbackType.Confirm); onDelete(note) }
    drag.onSlotChange = { haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
    drag.onLand = { haptic.performHapticFeedback(HapticFeedbackType.GestureEnd) }
    drag.onPlace = { order, toPage ->
        val moved = drag.card?.id.takeIf { toPage != null }
        onPlaceCards(order, moved, toPage?.let { id -> allColumns.firstOrNull { it.pageId == id } })
    }
    drag.canStack = { dragged, targetId ->
        !dragged.isNotebook &&
            dragged.id != targetId &&
            ((dragged.columnId in savedColumns) == (targetId in savedCardIds))
    }
    drag.onStack = { dragged, targetId ->
        val target = latestCards.value.firstOrNull { it.id == targetId }
        if (target != null) {
            haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            latestStackNotes.value(dragged, target)
            drag.rowBounds[targetId]?.center
        } else null
    }

    // In the stacked list, a held note's slot follows the folder section under the finger.
    val sectionTops = remember { HashMap<String, Float>() }
    DragEffects(
        drag,
        pager = if (columnsMode) pagerState else null,
        pageIds = pages.map { it.id },
        canTurnTo = { it != DEFAULT_SAVED_PAGE_ID }, // saves are links and pictures, not a place for notes
        // A save stays in Saved (rearranging, stacking, or dropping on bins), and the left column sits in the edge zone, so held saves never turn the page.
        blockTurn = { drag.card?.columnId in savedColumns || barState.inChipBand(it) },
        onFrame = {
            barState.autoScrollChips(drag)
            if (drag.hasMoved && !columnsMode && drag.card?.columnId !in savedColumns && !barState.inChipBand(drag.finger)) {
                pages.filter { it.id != DEFAULT_SAVED_PAGE_ID && (sectionTops[it.id] ?: Float.MAX_VALUE) <= drag.finger.y }
                    .maxByOrNull { sectionTops[it.id] ?: 0f }?.let { drag.enterFolder(it.id) }
            }
        }
    )

    Box(Modifier.fillMaxSize()) {
        // No folder-colour wash: the page takes the tab's own glow from the backdrop, like every other tab.
        Column(Modifier.fillMaxSize()) {
            androidx.compose.animation.AnimatedVisibility(privateOpen) { PrivateBanner(onLockPrivate) }
            Row(
                Modifier.fillMaxWidth().padding(start = 22.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PageTitle(
                    if (columnsMode) current?.name ?: "Inbox" else "Notes",
                    deletable = false,
                    onDelete = {},
                    size = 34.sp,
                    modifier = Modifier.weight(1f)
                )
                LayoutToggle(Layouts.NOTES)
                SettingsButton()
            }
            FolderChipBar(
                pages = pages,
                selectedPageId = selectedChipId,
                drag = drag,
                chipsState = chips,
                barState = barState,
                cardColumnToPage = { card -> allColumns.firstOrNull { it.id == card.columnId }?.pageId },
                countFor = { page ->
                    val ids = allColumns.filter { it.pageId == page.id }.map { it.id }.toSet()
                    cards.count { it.columnId in ids && !it.isNotebook }
                },
                deleteLabel = { _, count -> if (count > 0) "Delete · $count note${if (count == 1) "" else "s"}" else "Delete" },
                canDelete = { !privateOpen && it.id != DEFAULT_NOTES_PAGE_ID && it.id != DEFAULT_SAVED_PAGE_ID && pages.size > 1 },
                canRename = { !privateOpen && it.id != DEFAULT_SAVED_PAGE_ID },
                canReorder = { it.id != DEFAULT_SAVED_PAGE_ID },
                canDropCard = { card, target -> card.columnId !in savedColumns && target.id != DEFAULT_SAVED_PAGE_ID },
                allowNew = !privateOpen,
                onSelectPage = { page, index ->
                    scope.launch {
                        if (columnsMode) {
                            pagerState.animateScrollToPage(index, animationSpec = PageSpring)
                        } else if (page.id == DEFAULT_SAVED_PAGE_ID && saved != null) {
                            programmaticListScroll = true
                            try {
                                onSelectPage(page.id)
                                listPager.animateScrollToPage(1, animationSpec = PageSpring)
                            } finally {
                                programmaticListScroll = false
                            }
                        } else {
                            programmaticListScroll = true
                            try {
                                onSelectPage(page.id)
                                if (listPager.currentPage != 0) listPager.animateScrollToPage(0, animationSpec = PageSpring)
                                sectionItemIndices[page.id]?.let { targetIdx ->
                                    notesListState.animateScrollToItem(targetIdx)
                                }
                            } finally {
                                programmaticListScroll = false
                            }
                        }
                    }
                },
                onMovePage = onMovePage,
                onRenamePage = onRenamePage,
                onDeletePage = onDeletePage,
                onNewPage = onNewPage,
                onDropCardOnPage = { card, page ->
                    allColumns.firstOrNull { it.pageId == page.id }?.let { target -> onMoveCard(card, target) }
                }
            )
            Spacer(Modifier.height(6.dp))
            val pageFor: @Composable (BoardPage?, Modifier) -> Unit = { page, modifier ->
                NotesFolderPage(
                    page = page,
                    allColumns = allColumns,
                    cards = cards,
                    childrenByNotebook = childrenByNotebook,
                    modifier = modifier,
                    onEditCard = onEditCard,
                    onOpenNotebook = { openNotebookId = it.id },
                    onAddCard = onAddCard,
                    privateOpen = privateOpen,
                    compactDrag = isNoteDrag,
                    drag = drag
                )
            }
            androidx.compose.animation.Crossfade(
                columnsMode,
                Modifier.weight(1f).fillMaxWidth(),
                animationSpec = androidx.compose.animation.core.tween(260),
                label = "notesLayout"
            ) { columnsShown ->
                if (columnsShown) {
                    Column(Modifier.fillMaxSize()) {
                        HorizontalPager(
                            state = pagerState,
                            flingBehavior = rubberFling(pagerState),
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            pageSpacing = 16.dp,
                            // A held note's own folder must stay composed while the pager turns away from it, or its drag would end.
                            beyondViewportPageCount = if (drag.card != null) pages.size else 0,
                            key = { index -> pages.getOrNull(index)?.id ?: "empty" }
                        ) { pageIndex ->
                            pageFor(pages.getOrNull(pageIndex), Modifier.fillMaxSize().bounce(pagerState, pageIndex))
                        }
                    }
                } else {
                    NotesListLayout(
                        saved = saved,
                        listPager = listPager,
                        notesListState = notesListState,
                        notesByFolder = notesByFolder,
                        childrenByNotebook = childrenByNotebook,
                        onEditCard = onEditCard,
                        onOpenNotebook = { openNotebookId = it.id },
                        privateOpen = privateOpen,
                        compactDrag = isNoteDrag,
                        drag = drag,
                        sectionTops = sectionTops
                    ) { savedPage, modifier ->
                        pageFor(savedPage, modifier)
                    }
                }
            }
        }
        // A held save is drawn as its tile, a held note/notebook as a compact row.
        TaskDragLayer(drag, if (isNoteDrag) CompactNoteShape else SaveShape) { note ->
            if (note.columnId in savedColumns) {
                if (note.isNotebook) SavedNotebookTileContent(note, childrenByNotebook[note.id].orEmpty())
                else SaveTileContent(note)
            } else CompactNoteDragRow(note, childrenByNotebook[note.id]?.size ?: 0, isStackTarget = false, inCard = false)
        }
    }

    sharing?.let { note -> NoteShareSheet(note) { sharing = null } }
    pinning?.let { card -> NotePinSheet(card, onToggleTopPin = { onTogglePinned(card) }) { pinning = null } }
    openNotebookId?.let { nbId ->
        val notebook = cards.firstOrNull { it.id == nbId && it.isNotebook }
        if (notebook == null) {
            LaunchedEffect(nbId) { openNotebookId = null }
        } else {
            val folderColumn = allColumns.firstOrNull { it.id == notebook.columnId }
                ?: allColumns.firstOrNull { it.pageId == selectedChipId }
                ?: allColumns.firstOrNull()
            if (folderColumn != null) {
                NotebookSheet(
                    notebook = notebook,
                    children = childrenByNotebook[notebook.id].orEmpty(),
                    folderColumn = folderColumn,
                    onDismiss = { openNotebookId = null },
                    onUpdateNotebook = onUpdateNotebook,
                    onRemoveFromNotebook = onRemoveFromNotebook,
                    onUngroupNotebook = onUngroupNotebook,
                    onDeleteNotebook = onDelete,
                    onAddNoteInNotebook = onAddNoteInNotebook,
                    onEditNote = onEditCard,
                    onDeleteNote = onDelete,
                    onTogglePinned = onTogglePinned,
                    onPlaceCards = { order -> onPlaceCards(order, null, null) }
                )
            }
        }
    }
}

internal val NoteShape = RoundedCornerShape(22.dp)
internal val CompactNoteShape = RoundedCornerShape(16.dp)

/**
 * Compact 1-line label for a note or notebook while in drag-and-move mode.
 * Uses the trimmed title if set, `"Notebook"` for untitled notebooks, or the first 2 words of the
 * first non-blank plain line (with `"…"` if longer), falling back to `"Untitled note"`.
 */
internal fun noteDragLabel(note: BoardCard): String {
    if (note.title.isNotBlank()) return note.title.trim()
    if (note.isNotebook) return "Notebook"
    val firstLine = Transcripts.withoutTranscript(note.details)
        .lineSequence()
        .map(Markdown::plain)
        .firstOrNull { it.isNotBlank() }
        ?: return "Untitled note"
    val words = firstLine.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return "Untitled note"
    return words.take(2).joinToString(" ") + if (words.size > 2) "…" else ""
}

/** Pinned items first; within each group, hand-placed order then newest first. */
internal fun notesInOrder(notes: List<BoardCard>): List<BoardCard> =
    notes.sortedWith(
        compareByDescending<BoardCard> { it.pinned }
            .thenBy { it.listOrder != null }
            .thenBy { it.listOrder ?: 0 }
            .thenByDescending { it.createdAt }
    )

/**
 * A folder's notes for a lazy list: each note or notebook (with the drop slot above it while one is held over this folder)
 * and the slot after the last. The held item's own row folds away while it's carried.
 */
private fun androidx.compose.foundation.lazy.LazyListScope.noteRows(
    folderId: String,
    notes: List<BoardCard>,
    childrenByNotebook: Map<String, List<BoardCard>>,
    drag: TaskDragState,
    compactDrag: Boolean,
    onEditCard: (BoardCard) -> Unit,
    onOpenNotebook: (BoardCard) -> Unit
) {
    val order = notes.map { it.id }
    items(notes, key = { it.id }) { note ->
        Column(Modifier.animateItem()) {
            if (drag.card != null && drag.reorderable && drag.slotPage == folderId && note.id != drag.card?.id) {
                val index = drag.siblings.indexOf(note.id)
                DropSlot(drag, index, startOpen = !drag.switched && index == drag.originSlot)
            }
            val rowShape = if (compactDrag) CompactNoteShape else NoteShape
            val children = childrenByNotebook[note.id].orEmpty()
            // Keep dragRow on a stable outer Box so switching to CompactNoteDragRow never disposes pointerInput.
            Box(
                Modifier.fillMaxWidth().dragRow(drag, note, folderId, order, rowShape) {
                    if (note.isNotebook) onOpenNotebook(note) else onEditCard(note)
                }
            ) {
                when {
                    compactDrag -> CompactNoteDragRow(note, children.size, isStackTarget = drag.stackTargetId == note.id)
                    note.isNotebook -> NotebookTile(note, children, isStackTarget = drag.stackTargetId == note.id, modifier = Modifier)
                    else -> NoteTile(note, Modifier)
                }
            }
        }
    }
    item(key = "slot-end-$folderId") {
        if (drag.card != null && drag.reorderable && drag.slotPage == folderId) {
            DropSlot(drag, drag.siblings.size, startOpen = !drag.switched && drag.originSlot == drag.siblings.size)
        }
    }
}

@Composable
internal fun ColumnListScreen(
    workspace: Workspace,
    snapshot: BoardSnapshot,
    timerTick: Long,
    onSwitchView: () -> Unit,
    onAddColumn: () -> Unit,
    onAddCard: (BoardColumn) -> Unit,
    onMoveCard: (BoardCard, BoardColumn) -> Unit,
    onToggleImportant: (BoardCard) -> Unit,
    onComplete: (BoardCard) -> Unit,
    onHabitCheckIn: (BoardCard) -> Unit,
    onToggleTimer: (BoardCard) -> Unit,
    onLaunchApp: (BoardCard) -> Unit,
    onDelete: (BoardCard) -> Unit
) {
    val columns = snapshot.columnsFor(workspace)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("DAYMARK · ${todayLabel()}", color = Green, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                    Spacer(Modifier.height(5.dp))
                    Text(workspace.title, color = Ink, fontSize = 30.sp, lineHeight = 35.sp, fontWeight = FontWeight.SemiBold)
                }
                ViewToggle(BoardView.LIST, onSwitchView)
                SettingsButton()
            }
            Spacer(Modifier.height(5.dp))
            Text(workspaceSubtitle(workspace, snapshot.cardsFor(workspace)), color = Muted, fontSize = 13.sp)
            TextButton(onClick = onAddColumn, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) { Text("Add column", color = Green, fontSize = 12.sp) }
        }
        items(columns, key = { it.id }) { column ->
            BoardColumnCard(column, snapshot, timerTick, onMoveCard, onToggleImportant, onComplete, onHabitCheckIn, onToggleTimer, onLaunchApp, onDelete, { onAddCard(column) })
        }
    }
}

/** Compact 56dp pill shown for every note and notebook while a note is being dragged. */
@Composable
internal fun CompactNoteDragRow(
    card: BoardCard,
    childCount: Int,
    isStackTarget: Boolean,
    modifier: Modifier = Modifier,
    inCard: Boolean = true
) {
    val content: @Composable (Modifier) -> Unit = { rowModifier ->
        Row(
            rowModifier.fillMaxWidth().height(56.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Glyph(
                if (card.isNotebook) ZenIcon.Book else ZenIcon.Note,
                if (isStackTarget || card.isNotebook) TodoBlue else TodoMuted,
                18.dp
            )
            Spacer(Modifier.width(12.dp))
            Text(
                noteDragLabel(card),
                color = TodoText,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (card.pinned) {
                Spacer(Modifier.width(8.dp))
                Glyph(ZenIcon.Pin, TodoBlue, 14.dp)
            }
            if (card.isNotebook) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "$childCount",
                    color = TodoBlue,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            } else if (isStackTarget) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "Stack",
                    color = TodoBlue,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
    if (inCard) {
        val border = if (isStackTarget) BorderStroke(2.dp, TodoBlue) else GlassStroke
        val bg = if (isStackTarget) GlassAccent else TodoCard
        Surface(
            color = bg,
            shape = CompactNoteShape,
            border = border,
            modifier = modifier.glassBlur(CompactNoteShape).fillMaxWidth().height(56.dp)
        ) {
            content(Modifier)
        }
    } else {
        content(modifier)
    }
}

/** A stacked notebook card inside a folder: optional cover or bullet list of child note titles. */
@Composable
private fun NotebookTile(
    notebook: BoardCard,
    children: List<BoardCard>,
    isStackTarget: Boolean,
    modifier: Modifier
) {
    val countText = "${children.size} note${if (children.size == 1) "" else "s"}"
    val border = if (isStackTarget) BorderStroke(2.dp, TodoBlue) else GlassStroke
    val orderedChildren = remember(children) { notesInOrder(children) }
    Column(modifier.fillMaxWidth()) {
        Surface(
            color = TodoCard,
            shape = NoteShape,
            border = border,
            modifier = Modifier.glassBlur(NoteShape).fillMaxWidth()
        ) {
            val header = rememberSavedBitmap(notebook.imagePath)
            Column {
                header?.let {
                    Image(
                        it,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().height(150.dp)
                    )
                }
                Column(Modifier.padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 18.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            Modifier
                                .clip(CircleShape)
                                .background(TodoBlue.copy(alpha = .14f))
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Glyph(ZenIcon.Book, TodoBlue, 13.dp)
                            Text(countText, color = TodoBlue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        if (notebook.pinned) Glyph(ZenIcon.Pin, TodoBlue, 13.dp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        notebook.title.ifBlank { "Notebook" },
                        color = TodoText,
                        fontSize = 19.sp,
                        lineHeight = 25.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (notebook.imagePath.isBlank() && orderedChildren.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            orderedChildren.take(5).forEach { child ->
                                Text(
                                    "• ${child.displayTitle}",
                                    color = TodoText.copy(alpha = .82f),
                                    fontSize = 14.sp,
                                    lineHeight = 20.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (orderedChildren.size > 5) {
                                Text(
                                    "+ ${orderedChildren.size - 5} more",
                                    color = TodoMuted,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
        val stripShape = RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp)
        Box(
            Modifier
                .padding(horizontal = 14.dp)
                .fillMaxWidth()
                .height(5.dp)
                .clip(stripShape)
                .background(TodoCard)
                .border(GlassStroke, stripShape)
        )
        Box(
            Modifier
                .padding(horizontal = 26.dp)
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp))
                .background(TodoCard.copy(alpha = TodoCard.alpha * .65f))
        )
    }
}

/** A note as a small page: header image if any, a clear title, the date, then a 5-line styled preview. Hold to drag it. */
@Composable
internal fun NoteTile(note: BoardCard, modifier: Modifier) {
    Surface(color = TodoCard, shape = NoteShape, border = GlassStroke, modifier = modifier.glassBlur(NoteShape).fillMaxWidth()) {
        NoteTileContent(note)
    }
}

@Composable
internal fun NoteTileContent(note: BoardCard) {
    val header = rememberSavedBitmap(note.imagePath)
    Column {
        header?.let {
            Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxWidth().height(150.dp))
        }
        Column(Modifier.padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 18.dp)) {
            if (note.title.isNotBlank()) {
                Text(
                    note.title,
                    color = TodoText,
                    fontSize = 19.sp,
                    lineHeight = 25.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                if (note.pinned) Glyph(ZenIcon.Pin, TodoBlue, 12.dp, modifier = Modifier.padding(end = 5.dp))
                Text(
                    noteDate(note.createdAt),
                    color = TodoMuted.copy(alpha = .8f),
                    fontSize = 12.sp,
                    letterSpacing = .3.sp
                )
            }
            if (note.link.isNotBlank()) MetaLine(note.link, TodoBlue, 13.sp, Modifier.padding(top = 10.dp), leading = ZenIcon.Link)
            val body = remember(note.details) { Transcripts.withoutTranscript(note.details) }
            val preview = remember(body, note.title) { Markdown.styledPreview(body, skipHeading = note.title) }
            if (preview.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    preview,
                    color = TodoText.copy(alpha = .86f),
                    fontSize = 15.sp,
                    lineHeight = 22.sp,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (note.comment.isNotBlank()) CommentPreview(note.comment, 2, Modifier.padding(top = 10.dp))
        }
    }
}

/** Sits above the folders while Private is open, with a quick way to lock it again. */
@Composable
private fun PrivateBanner(onLock: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 16.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(ZenIcon.Lock, Amber, 15.dp)
        Spacer(Modifier.width(7.dp))
        Text("PRIVATE", color = Amber, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp, modifier = Modifier.weight(1f))
        GlassPill(ZenIcon.Lock, "Lock", onLock)
    }
}

private fun noteDate(millis: Long): String {
    val date = java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
    val today = java.time.LocalDate.now()
    return when {
        date == today -> "Today"
        date == today.minusDays(1) -> "Yesterday"
        date.year == today.year -> date.format(java.time.format.DateTimeFormatter.ofPattern("d MMMM", java.util.Locale.getDefault()))
        else -> date.format(java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.getDefault()))
    }
}

/** One folder as a page: note/save count subtitle, then its notes & notebooks (or the Saved grid). */
@Composable
private fun NotesFolderPage(
    page: BoardPage?,
    allColumns: List<BoardColumn>,
    cards: List<BoardCard>,
    childrenByNotebook: Map<String, List<BoardCard>>,
    modifier: Modifier,
    onEditCard: (BoardCard) -> Unit,
    onOpenNotebook: (BoardCard) -> Unit,
    onAddCard: (BoardColumn) -> Unit,
    privateOpen: Boolean,
    compactDrag: Boolean,
    drag: TaskDragState
) {
    val folder = page?.let { target -> allColumns.firstOrNull { it.pageId == target.id } }
    val isSaved = page?.id == DEFAULT_SAVED_PAGE_ID
    val folderNotes = cards.filter { it.columnId == folder?.id && it.notebookId.isBlank() }.let(::notesInOrder)
    val folderId = page?.id.orEmpty()
    if (page != null) {
        val order = folderNotes.map { it.id }
        SideEffect { if (drag.folderOrders[folderId] != order) drag.folderOrders[folderId] = order }
    }
    val slotsHere = !isSaved && drag.card != null && drag.reorderable && drag.slotPage == folderId

    Column(modifier) {
        val displayCount = cards.count { it.columnId == folder?.id && !it.isNotebook }
        Text(
            (if (privateOpen) "$displayCount private " else "$displayCount ") +
                if (isSaved) "save${if (displayCount == 1) "" else "s"}" else "note${if (displayCount == 1) "" else "s"}",
            color = TodoMuted,
            fontSize = 13.sp,
            modifier = Modifier.padding(start = 22.dp, bottom = 4.dp)
        )
        if (isSaved && folderNotes.isNotEmpty()) {
            SavedGrid(
                saves = folderNotes,
                childrenByNotebook = childrenByNotebook,
                drag = drag,
                folderId = folderId,
                onOpen = onEditCard,
                onOpenNotebook = onOpenNotebook,
                modifier = Modifier.weight(1f).fillMaxWidth()
            )
        } else if (folderNotes.isEmpty() && !slotsHere) {
            Column(Modifier.weight(1f).fillMaxWidth().padding(bottom = 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Glyph(if (privateOpen) ZenIcon.Lock else if (isSaved) ZenIcon.Bookmark else ZenIcon.Note, TodoMuted.copy(alpha = .7f), 44.dp)
                Spacer(Modifier.height(12.dp))
                Text(if (privateOpen) (if (isSaved) "No private saves" else "No private notes here") else if (isSaved) "Nothing saved yet" else "No notes in this folder", color = TodoMuted, fontSize = 16.sp)
                if (privateOpen) Text("Hold a note or save and drop it on the lock", color = TodoMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                else if (isSaved) Text("Share a link or image to “Add to saves”", color = TodoMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                folder?.let { TextButton(onClick = { onAddCard(it) }) { Text("Add note", color = TodoBlue) } }
            }
        } else {
            val listState = rememberLazyListState()
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().dragScrollArea(drag, folderId, listState),
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                noteRows(folderId, folderNotes, childrenByNotebook, drag, compactDrag, onEditCard, onOpenNotebook)
                folder?.let { currentFolder ->
                    item {
                        TextButton(onClick = { onAddCard(currentFolder) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Add note", color = TodoBlue)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Notes as one list: every folder's notes one under another, under the folder's name. Saved stays
 * on its own page to the side, a swipe away (or reachable via its folder chip).
 */
@Composable
private fun NotesListLayout(
    saved: BoardPage?,
    listPager: PagerState,
    notesListState: LazyListState,
    notesByFolder: List<Pair<BoardPage, List<BoardCard>>>,
    childrenByNotebook: Map<String, List<BoardCard>>,
    onEditCard: (BoardCard) -> Unit,
    onOpenNotebook: (BoardCard) -> Unit,
    privateOpen: Boolean,
    compactDrag: Boolean,
    drag: TaskDragState,
    sectionTops: HashMap<String, Float>,
    savedPage: @Composable (BoardPage, Modifier) -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        HorizontalPager(
            state = listPager,
            flingBehavior = rubberFling(listPager),
            beyondViewportPageCount = if (saved != null) 1 else 0,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            pageSpacing = 16.dp
        ) { index ->
            if (index == 1 && saved != null) {
                savedPage(saved, Modifier.fillMaxSize().bounce(listPager, index))
            } else {
                Column(Modifier.fillMaxSize().bounce(listPager, index)) {
                    notesByFolder.forEach { (page, notes) ->
                        val order = notes.map { it.id }
                        SideEffect { if (drag.folderOrders[page.id] != order) drag.folderOrders[page.id] = order }
                    }
                    val total = notesByFolder.sumOf { (_, items) ->
                        items.sumOf { item -> if (item.isNotebook) childrenByNotebook[item.id]?.size ?: 0 else 1 }
                    }
                    Text(
                        (if (privateOpen) "$total private " else "$total ") + "note${if (total == 1) "" else "s"}",
                        color = TodoMuted,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(start = 22.dp, bottom = 4.dp)
                    )
                    LazyColumn(
                        modifier = notesByFolder.fold(Modifier.weight(1f).fillMaxWidth() as Modifier) { m, (page, _) ->
                            m.dragScrollArea(drag, page.id, notesListState)
                        },
                        state = notesListState,
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        notesByFolder.forEach { (page, notes) ->
                            val folderCount = notes.sumOf { item -> if (item.isNotebook) childrenByNotebook[item.id]?.size ?: 0 else 1 }
                            item(key = "label-" + page.id) {
                                SectionLabel(
                                    page.name,
                                    folderCount.takeIf { it > 0 }?.toString(),
                                    modifier = Modifier.animateItem().padding(top = 8.dp)
                                        .onGloballyPositioned { sectionTops[page.id] = it.positionInRoot().y }
                                )
                            }
                            // An empty folder says so, unless a held note's slot is open in it.
                            if (notes.isEmpty() && !(drag.card != null && drag.reorderable && drag.slotPage == page.id)) {
                                item(key = "empty-" + page.id) {
                                    Text("No notes yet", color = TodoMuted, fontSize = 14.sp, modifier = Modifier.animateItem().padding(start = 8.dp, bottom = 4.dp))
                                }
                            }
                            noteRows(page.id, notes, childrenByNotebook, drag, compactDrag, onEditCard, onOpenNotebook)
                        }
                    }
                }
            }
        }
    }
}
