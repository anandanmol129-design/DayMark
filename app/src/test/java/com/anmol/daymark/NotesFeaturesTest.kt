package com.anmol.daymark

import org.junit.Assert.assertEquals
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
}
