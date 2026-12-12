package com.anmol.daymark

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotesFeaturesTest {
    private fun note(
        id: String = "n1",
        title: String = "",
        details: String = "",
        createdAt: Long = 1000L,
        listOrder: Int? = null,
        pinned: Boolean = false,
        isNotebook: Boolean = false
    ) = BoardCard(
        id = id,
        workspace = Workspace.NOTES,
        columnId = "col-inbox",
        kind = CardKind.NOTE,
        title = title,
        details = details,
        createdAt = createdAt,
        listOrder = listOrder,
        pinned = pinned,
        isNotebook = isNotebook
    )

    @Test
    fun dragLabelUsesTrimmedTitleWhenPresent() {
        assertEquals("Meeting Notes", noteDragLabel(note(title = "  Meeting Notes  ", details = "Ignore body")))
        assertEquals("Recipes", noteDragLabel(note(title = " Recipes ", isNotebook = true)))
    }

    @Test
    fun dragLabelFallsBackToNotebookForUntitledNotebook() {
        assertEquals("Notebook", noteDragLabel(note(title = "   ", details = "", isNotebook = true)))
    }

    @Test
    fun dragLabelFormatsOneTwoAndManyWordUntitledNotes() {
        assertEquals("Ideas", noteDragLabel(note(details = "Ideas")))
        assertEquals("Grocery list", noteDragLabel(note(details = "Grocery list")))
        assertEquals("Buy fresh…", noteDragLabel(note(details = "Buy fresh organic apples")))
    }

    @Test
    fun dragLabelStripsMarkdownAndSkipsBlankOrImageLines() {
        assertEquals("Project plan…", noteDragLabel(note(details = "# **Project** plan for Q4")))
        assertEquals("Buy milk", noteDragLabel(note(details = "- Buy milk")))
        assertEquals("Call mom…", noteDragLabel(note(details = "- [ ] Call mom tomorrow")))
        assertEquals("Sunset photo…", noteDragLabel(note(details = "![](/tmp/a.jpg)\n\nSunset photo from hike")))
    }

    @Test
    fun dragLabelFallsBackToUntitledWhenBlankOrTranscriptOnly() {
        assertEquals("Untitled note", noteDragLabel(note(details = "   \n\n  ")))
        assertEquals("Untitled note", noteDragLabel(note(details = "## Transcript\n\nSpoken words here")))
    }

    @Test
    fun notesInOrderPlacesPinnedItemsFirstThenManualAndNewestOrder() {
        val unpinnedNew = note(id = "unpinned-new", createdAt = 5000L, listOrder = null, pinned = false)
        val unpinnedOrdered0 = note(id = "unpinned-ord0", createdAt = 4000L, listOrder = 0, pinned = false)
        val unpinnedOrdered1 = note(id = "unpinned-ord1", createdAt = 9000L, listOrder = 1, pinned = false)
        val pinnedOld = note(id = "pinned-old", createdAt = 1000L, listOrder = 5, pinned = true)
        val pinnedUnordered = note(id = "pinned-unord", createdAt = 2000L, listOrder = null, pinned = true, isNotebook = true)
        val pinnedOrdered0 = note(id = "pinned-ord0", createdAt = 500L, listOrder = 0, pinned = true)

        val ordered = notesInOrder(
            listOf(unpinnedOrdered1, unpinnedOrdered0, pinnedOld, unpinnedNew, pinnedOrdered0, pinnedUnordered)
        ).map { it.id }

        assertEquals(
            listOf(
                "pinned-unord",
                "pinned-ord0",
                "pinned-old",
                "unpinned-new",
                "unpinned-ord0",
                "unpinned-ord1"
            ),
            ordered
        )
    }

    @Test
    fun bringIntoViewDeltaScrollsNormallyClampsAndAvoidsTightViewportJitter() {
        // Cursor well inside visible area -> no scroll.
        assertEquals(0f, calculateNoteBringIntoViewDelta(100f, 30f, 600f, 100f, 24f, 50, 500), 0.01f)

        // Cursor below visible bottom minus margin -> scrolls down.
        assertEquals(14f, calculateNoteBringIntoViewDelta(460f, 30f, 600f, 100f, 24f, 50, 500), 0.01f)

        // Clamped to remaining scroll range when near bottom.
        assertEquals(5f, calculateNoteBringIntoViewDelta(460f, 30f, 600f, 100f, 24f, 495, 500), 0.01f)

        // Tight viewport where margins would overlap: effective margin shrinks so cursor stays settled without oscillation.
        val tight = calculateNoteBringIntoViewDelta(20f, 30f, 200f, 130f, 48f, 100, 500)
        assertEquals(0f, tight, 0.01f)

        // Deadzone suppresses sub-pixel jitter.
        assertEquals(0f, calculateNoteBringIntoViewDelta(23.5f, 30f, 600f, 100f, 24f, 50, 500), 0.01f)
    }

    @Test
    fun reorderCardsForDragMovesDraggedCardToActiveSlot() {
        val cards = listOf(note(id = "a"), note(id = "b"), note(id = "c"), note(id = "d"))
        assertEquals(listOf("b", "c", "a", "d"), reorderCardsForDrag(cards, "a", 2).map { it.id })
        assertEquals(listOf("d", "a", "b", "c"), reorderCardsForDrag(cards, "d", 0).map { it.id })
        assertEquals(listOf("a", "b", "c", "d"), reorderCardsForDrag(cards, null, 2).map { it.id })
        assertEquals(listOf("b", "c", "d", "a"), reorderCardsForDrag(cards, "a", 99).map { it.id })
    }

    @Test
    fun resolveGridDragTargetDistinguishesCenterStackFromEdgeReorderAndBoundaries() {
        // 2-column grid: dragged "a" is currently at slot 0; siblings are b(top-right), c(mid-left), d(mid-right).
        val siblings = listOf("b", "c", "d")
        val bounds = mapOf(
            "b" to Rect(220f, 100f, 400f, 260f),
            "c" to Rect(20f, 280f, 200f, 520f),
            "d" to Rect(220f, 280f, 400f, 380f)
        )

        // Finger in inner center of b -> Stack on b.
        val centerHit = resolveGridDragTarget(
            finger = Offset(310f, 180f),
            siblings = siblings,
            currentSlot = 0,
            rowBounds = bounds,
            canStackWith = { true },
            allowStack = true,
            lastStackTargetId = null,
            maxStackInsetPx = 44f
        )
        assertEquals(GridDragHit.Stack("b"), centerHit)

        // Finger in left edge margin of b (entering for first time) -> non-immediate Reorder to slot 1.
        val edgeEnter = resolveGridDragTarget(
            finger = Offset(230f, 180f),
            siblings = siblings,
            currentSlot = 0,
            rowBounds = bounds,
            canStackWith = { true },
            allowStack = true,
            lastStackTargetId = null,
            maxStackInsetPx = 44f
        )
        assertEquals(GridDragHit.Reorder("b", newSlot = 1, immediate = false), edgeEnter)

        // Finger exiting b's center into its right edge -> immediate Reorder to slot 1.
        val edgeExit = resolveGridDragTarget(
            finger = Offset(390f, 180f),
            siblings = siblings,
            currentSlot = 0,
            rowBounds = bounds,
            canStackWith = { true },
            allowStack = true,
            lastStackTargetId = "b",
            maxStackInsetPx = 44f
        )
        assertEquals(GridDragHit.Reorder("b", newSlot = 1, immediate = true), edgeExit)

        // Non-stackable (e.g. dragging a notebook) -> immediate Reorder even in the center.
        val notebookCenter = resolveGridDragTarget(
            finger = Offset(310f, 180f),
            siblings = siblings,
            currentSlot = 0,
            rowBounds = bounds,
            canStackWith = { false },
            allowStack = true,
            lastStackTargetId = null,
            maxStackInsetPx = 44f
        )
        assertEquals(GridDragHit.Reorder("b", newSlot = 1, immediate = true), notebookCenter)

        // While auto-scrolling -> never stacks, immediate Reorder.
        val whileScrolling = resolveGridDragTarget(
            finger = Offset(310f, 180f),
            siblings = siblings,
            currentSlot = 0,
            rowBounds = bounds,
            canStackWith = { true },
            allowStack = false,
            lastStackTargetId = null,
            maxStackInsetPx = 44f
        )
        assertEquals(GridDragHit.Reorder("b", newSlot = 1, immediate = true), whileScrolling)

        // Dragging into open space below shorter right column (d ends at 380, c extends to 520) -> Boundary at end.
        val shorterColBottom = resolveGridDragTarget(
            finger = Offset(310f, 460f),
            siblings = siblings,
            currentSlot = 0,
            rowBounds = bounds,
            canStackWith = { true },
            allowStack = true,
            lastStackTargetId = null,
            maxStackInsetPx = 44f
        )
        assertEquals(GridDragHit.Boundary(3), shorterColBottom)

        // Dragging above all visible items -> Boundary at 0.
        val aboveAll = resolveGridDragTarget(
            finger = Offset(100f, 50f),
            siblings = siblings,
            currentSlot = 2,
            rowBounds = bounds,
            canStackWith = { true },
            allowStack = true,
            lastStackTargetId = null,
            maxStackInsetPx = 44f
        )
        assertEquals(GridDragHit.Boundary(0), aboveAll)
    }

    @Test
    fun dragEdgeScrollPushScrollsNearTopAndBottomAndRespectsBinsAndChips() {
        // Middle of viewport -> no scroll.
        assertEquals(0f, dragEdgeScrollPush(500f, 100f, 900f, 88f, 120f, overBin = false, overChip = false), 0.001f)

        // Near top edge -> negative push (scroll up).
        val up = dragEdgeScrollPush(144f, 100f, 900f, 88f, 120f, overBin = false, overChip = false)
        assertEquals(-0.5f, up, 0.01f)

        // Above top edge -> clamped to -1f.
        assertEquals(-1f, dragEdgeScrollPush(40f, 100f, 900f, 88f, 120f, overBin = false, overChip = false), 0.001f)

        // Over a folder chip -> suppressed at top.
        assertEquals(0f, dragEdgeScrollPush(40f, 100f, 900f, 88f, 120f, overBin = false, overChip = true), 0.001f)

        // Near bottom edge -> positive push (scroll down).
        val down = dragEdgeScrollPush(840f, 100f, 900f, 88f, 120f, overBin = false, overChip = false)
        assertEquals(0.5f, down, 0.01f)

        // Over a bin -> suppressed at bottom.
        assertEquals(0f, dragEdgeScrollPush(880f, 100f, 900f, 88f, 120f, overBin = true, overChip = false), 0.001f)
        assertTrue(down > 0f && up < 0f)
    }
}
