package com.anmol.daymark

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteRunsTest {
    private val typical = listOf(
        "# Groceries\n- milk\n- **eggs**\n  - free range\n\nSome *notes* here\n1. one\n2. two\n- [ ] call mum\n- [x] done\n> quoted",
        "Intro\n![](/data/img/a.img)\n- after picture\n---\n| a | b |\n| --- | --- |\n| 1 | 2 |\ntail",
        "-\n- \n* star item\n3) three\n\n\n",
        "[📎 file.pdf](/data/files/file.pdf)\nplain"
    )

    private fun runOf(blocks: List<NoteBlock>, n: Int = 0) = NoteRuns.runs(blocks)[n]
    private fun runText(blocks: List<NoteBlock>, n: Int = 0) = runOf(blocks, n).let { NoteRuns.text(blocks.subList(it.first, it.last + 1)) }
    private fun md(blocks: List<NoteBlock>) = NoteBlocks.serialize(blocks)

    @Test fun roundTripIsUnchanged() {
        typical.forEach { source ->
            val blocks = NoteBlocks.parse(source)
            assertEquals(source, md(blocks))
            // Feeding each run its own text back changes nothing.
            NoteRuns.runs(blocks).forEach { run -> assertNull(NoteRuns.edit(blocks, run, NoteRuns.text(blocks.subList(run.first, run.last + 1)), 0)) }
        }
    }

    @Test fun runsSplitAroundNonTextBlocks() {
        val blocks = NoteBlocks.parse(typical[1])
        val runs = NoteRuns.runs(blocks)
        assertEquals(3, runs.size) // Intro | - after picture | tail
        assertEquals("Intro", runText(blocks, 0))
        assertEquals("after picture", runText(blocks, 1))
        assertEquals("tail", runText(blocks, 2))
        val first = NoteBlocks.parse(typical[0])
        assertEquals(1, NoteRuns.runs(first).size)
        assertEquals("Groceries\nmilk\n**eggs**\nfree range\n\nSome *notes* here\none\ntwo\ncall mum\ndone\nquoted", runText(first))
    }

    @Test fun typingKeepsKindsAndIsExact() {
        val blocks = NoteBlocks.parse("- milk\n- eggs")
        val r = NoteRuns.edit(blocks, runOf(blocks), "milk\neggsx", 10)!!
        assertTrue(r.exact)
        assertEquals("- milk\n- eggsx", md(r.blocks))
    }

    @Test fun enterContinuesListAndEndsOnEmptyItem() {
        var blocks = NoteBlocks.parse("- milk\n1. one")
        var r = NoteRuns.edit(blocks, runOf(blocks), "milk\n\none", 5)!!
        assertEquals("- milk\n- \n1. one", md(r.blocks))
        blocks = r.blocks
        assertEquals(blocks[1].id, r.focus!!.id)
        // Enter again on the empty item ends the list.
        r = NoteRuns.edit(blocks, runOf(blocks), "milk\n\n\none", 6)!!
        assertEquals("- milk\n\n1. one", md(r.blocks))
        blocks = NoteBlocks.parse("1. one")
        r = NoteRuns.edit(blocks, runOf(blocks), "one\n", 4)!!
        assertEquals("1. one\n2. ", md(r.blocks))
    }

    @Test fun enterSplitsLineBeforeEmptyOne() {
        val blocks = NoteBlocks.parse("- a\n")
        val r = NoteRuns.edit(blocks, runOf(blocks), "a\n\n", 2)!!
        assertEquals("- a\n- \n", md(r.blocks))
    }

    @Test fun enterOnRuleMakesDivider() {
        val typed = NoteBlocks.parse("x\n").let { NoteRuns.edit(it, runOf(it), "x\n---", 5)!! }
        assertTrue(typed.exact) // "---" stays words until Enter
        val blocks = typed.blocks
        val r = NoteRuns.edit(blocks, runOf(blocks), "x\n---\n", 6)!!
        assertEquals("x\n---\n", md(r.blocks))
        assertEquals(BlockKind.DIVIDER, r.blocks[1].kind)
        assertEquals(2, NoteRuns.runs(r.blocks).size)
    }

    @Test fun backspaceAtItemStartDropsMarkerThenJoins() {
        var blocks = NoteBlocks.parse("- milk\n- eggs")
        var r = NoteRuns.edit(blocks, runOf(blocks), "milkeggs", 4)!!
        assertEquals("- milk\neggs", md(r.blocks))
        assertEquals(BlockFocus(blocks[1].id, 0), r.focus)
        blocks = r.blocks
        r = NoteRuns.edit(blocks, runOf(blocks), "milkeggs", 4)!!
        assertEquals("- milkeggs", md(r.blocks))
    }

    @Test fun deleteAcrossItemsKeepsFirstKind() {
        val blocks = NoteBlocks.parse("- milk\n- eggs\n- [ ] jam\ntail")
        // Select "lk\neggs\nj" and delete.
        val r = NoteRuns.edit(blocks, runOf(blocks), "miam\ntail", 2)!!
        assertEquals("- miam\ntail", md(r.blocks))
    }

    @Test fun selectAllDeleteLeavesOneEmptyLine() {
        val blocks = NoteBlocks.parse("# T\n- a\n- b")
        val r = NoteRuns.edit(blocks, runOf(blocks), "", 0)!!
        assertEquals(1, r.blocks.size)
        assertEquals("", r.blocks[0].text)
    }

    @Test fun pasteReadsLaterLinesAsMarkdown() {
        val blocks = NoteBlocks.parse("start")
        val r = NoteRuns.edit(blocks, runOf(blocks), "start\n- a\n- b", 13)!!
        assertEquals("start\n- a\n- b", md(r.blocks))
        assertEquals(BlockKind.BULLET, r.blocks[2].kind)
        assertEquals(BlockFocus(r.blocks[2].id, 1), r.focus)
    }

    @Test fun typedMarkerBecomesBullet() {
        val blocks = NoteBlocks.parse("x\n")
        val r = NoteRuns.edit(blocks, runOf(blocks), "x\n- ", 4)!!
        assertFalse(r.exact)
        assertEquals("x\n- ", md(r.blocks))
        assertEquals(BlockKind.BULLET, r.blocks[1].kind)
        assertEquals(BlockFocus(r.blocks[1].id, 0), r.focus)
    }

    @Test fun toggleAppliesToEverySelectedLine() {
        val blocks = NoteBlocks.parse("a\nb\nc")
        val on = NoteRuns.toggle(blocks, runOf(blocks), 0, 3, BlockKind.BULLET)
        assertEquals("- a\n- b\nc", md(on))
        val numbered = NoteRuns.toggle(blocks, runOf(blocks), 0, 5, BlockKind.NUMBERED)
        assertEquals("1. a\n2. b\n3. c", md(numbered))
        val off = NoteRuns.toggle(on, runOf(on), 0, 3, BlockKind.BULLET)
        assertEquals("a\nb\nc", md(off))
    }

    @Test fun copyKeepsMarkersAcrossLines() {
        val blocks = NoteBlocks.parse("- milk\n- [x] eggs\n1. jam")
        val lines = blocks.subList(0, blocks.size)
        assertEquals("ilk", NoteRuns.markdown(lines, 1, 4))
        assertEquals("- milk\n- [x] eggs\n1. jam", NoteRuns.markdown(lines, 0, NoteRuns.text(lines).length))
        assertEquals("lk\n- [x] eg", NoteRuns.markdown(lines, 2, 7))
        // A pasted copy rebuilds the list.
        val target = NoteBlocks.parse("")
        val pasted = NoteRuns.edit(target, runOf(target), "- milk\n- [x] eggs\n1. jam", 21)!!
        assertEquals("- milk\n- [x] eggs\n1. jam", md(pasted.blocks))
    }

    @Test fun highlightSyntaxInSpansStyledAndPlain() {
        val line = "Keep ==important== and `==code==` and [==link==](https://example.com)"
        val spans = Markdown.inlineSpans(line)
        val highlights = spans.filter { it.kind == InlineKind.HIGHLIGHT }
        assertEquals(1, highlights.size)
        assertEquals(5..17, highlights[0].whole)
        assertEquals(listOf(5..6, 16..17), highlights[0].markers)

        val styled = Markdown.styled("Hello ==world==!")
        assertEquals("Hello world!", styled.text)
        assertTrue(styled.spanStyles.any { it.start == 6 && it.end == 11 })

        assertEquals("Hello world!", Markdown.plain("Hello ==world==!"))
        assertEquals("a", Markdown.styled("==a==").text)
    }

    @Test fun styledPreviewFormatsBlocksAndSkipsTitleImagesRules() {
        val source = """
            # My Note
            ## ==Focus==
            ![]( /tmp/pic.png )
            ---
            - milk
            - [ ] call mum
            - [x] done
            1. first
            > wise quote
            [📎 notes.pdf](/data/files/notes.pdf)
            | Name | Role |
            | --- | --- |
            | Ada | Eng |
            Tail **bold** ==hi==
        """.trimIndent()
        val preview = Markdown.styledPreview(source, skipHeading = "my note")
        assertEquals(
            "Focus\n• milk\n☐ call mum\n☑ done\n1. first\n│ wise quote\n📎 notes.pdf\nName · Role\nTail bold hi",
            preview.text
        )
        assertTrue(preview.spanStyles.any { it.start == 0 && it.end == 5 && it.item.background.alpha > 0f })
    }

    @Test fun toggleInlineWrapsUnwrapsStacksAndHandlesMultiLine() {
        val blocks = NoteBlocks.parse("hello world")
        val wrapped = NoteRuns.toggleInline(blocks, runOf(blocks), 0, 5, "**")
        assertEquals("**hello** world", md(wrapped.blocks))
        assertEquals(0, wrapped.selectionStart)
        assertEquals(9, wrapped.selectionEnd)

        // Stack highlight on top of bold using the returned selection.
        val stacked = NoteRuns.toggleInline(wrapped.blocks, runOf(wrapped.blocks), wrapped.selectionStart, wrapped.selectionEnd, "==")
        assertEquals("==**hello**== world", md(stacked.blocks))
        assertEquals(0, stacked.selectionStart)
        assertEquals(13, stacked.selectionEnd)

        // Unwrap inside selection and unwrap around selection.
        val unwrappedInside = NoteRuns.toggleInline(wrapped.blocks, runOf(wrapped.blocks), 0, 9, "**")
        assertEquals("hello world", md(unwrappedInside.blocks))
        assertEquals(0, unwrappedInside.selectionStart)
        assertEquals(5, unwrappedInside.selectionEnd)

        val unwrappedAround = NoteRuns.toggleInline(wrapped.blocks, runOf(wrapped.blocks), 2, 7, "**")
        assertEquals("hello world", md(unwrappedAround.blocks))
        assertEquals(0, unwrappedAround.selectionStart)
        assertEquals(5, unwrappedAround.selectionEnd)

        // Bold + Italic stacking on selected inner word does not strip bold.
        val boldItalic = NoteRuns.toggleInline(wrapped.blocks, runOf(wrapped.blocks), 2, 7, "*")
        assertEquals("***hello*** world", md(boldItalic.blocks))

        // Multi-line skips empty slices and toggles each line separately.
        val multi = NoteBlocks.parse("- alpha\n- \n- beta")
        val multiText = runText(multi)
        val multiOn = NoteRuns.toggleInline(multi, runOf(multi), 0, multiText.length, "==")
        assertEquals("- ==alpha==\n- \n- ==beta==", md(multiOn.blocks))
        val multiOff = NoteRuns.toggleInline(multiOn.blocks, runOf(multiOn.blocks), multiOn.selectionStart, multiOn.selectionEnd, "==")
        assertEquals("- alpha\n- \n- beta", md(multiOff.blocks))
    }

    @Test fun removeSelectionDeletesRange() {
        val blocks = NoteBlocks.parse("hello world")
        assertNull(NoteRuns.removeSelection(blocks, runOf(blocks), 3, 3))
        val removed = NoteRuns.removeSelection(blocks, runOf(blocks), 5, 11)!!
        assertEquals("hello", md(removed.blocks))
        assertTrue(removed.exact)

        val multi = NoteBlocks.parse("- milk\n- eggs\n- jam")
        // Delete "lk\neggs\nja" (2..12 in "milk\neggs\njam").
        val multiRemoved = NoteRuns.removeSelection(multi, runOf(multi), 2, 12)!!
        assertEquals("- mim", md(multiRemoved.blocks))
    }

    @Test fun styledForEditingHiddenHighlightsHidesMarkersAndMapsOffsetsMonotonically() {
        val raw = "Hi ==world== and **bold**!"
        val transform = Markdown.styledForEditingHiddenHighlights(raw, Color.White)
        assertEquals("Hi world and **bold**!", transform.text.text)
        assertTrue(transform.text.spanStyles.any { it.start == 3 && it.end == 8 && it.item.background.alpha > 0f })

        // Selecting "world" in transformed text (3..8) maps to "==world==" in raw text (3..12).
        assertEquals(3, transform.transToOrig[3])
        assertEquals(12, transform.transToOrig[8])
        // Both arrays are monotonically non-decreasing and within valid bounds.
        for (i in 1 until transform.origToTrans.size) {
            assertTrue(transform.origToTrans[i] >= transform.origToTrans[i - 1])
            assertTrue(transform.origToTrans[i] <= transform.text.length)
        }
        for (i in 1 until transform.transToOrig.size) {
            assertTrue(transform.transToOrig[i] >= transform.transToOrig[i - 1])
            assertTrue(transform.transToOrig[i] <= raw.length)
        }

        // Adjacent highlights stay cleanly separated.
        val adj = Markdown.styledForEditingHiddenHighlights("==a====b==", Color.White)
        assertEquals("ab", adj.text.text)
        assertEquals(0, adj.transToOrig[0])
        assertEquals(5, adj.transToOrig[1])
        assertEquals(10, adj.transToOrig[2])

        // Multi-line mapping stays monotonic across line breaks.
        val multi = "first ==hi==\nsecond ==there=="
        val mapping = Markdown.hiddenHighlightOffsetMapping(multi)
        val transLen = multi.split('\n').joinToString("\n") { Markdown.styledForEditingHiddenHighlights(it, Color.White).text.text }.length
        assertEquals(0, mapping.originalToTransformed(0))
        assertEquals(transLen, mapping.originalToTransformed(multi.length))
        assertEquals(multi.length, mapping.transformedToOriginal(transLen))
        var prevO = 0
        for (i in 0..multi.length) {
            val mapped = mapping.originalToTransformed(i)
            assertTrue(mapped in prevO..transLen)
            prevO = mapped
        }
        var prevT = 0
        for (i in 0..transLen) {
            val mapped = mapping.transformedToOriginal(i)
            assertTrue(mapped in prevT..multi.length)
            prevT = mapped
        }
    }

    @Test fun toggleInlineTrimsWhitespaceAndBackspaceEditsInsideHighlight() {
        // Trailing space in selection does not prevent valid ==word== span.
        val blocks = NoteBlocks.parse("hello world")
        val wrapped = NoteRuns.toggleInline(blocks, runOf(blocks), 0, 6, "==")
        assertEquals("==hello== world", md(wrapped.blocks))
        assertEquals(0, wrapped.selectionStart)
        assertEquals(9, wrapped.selectionEnd)

        // Backspace right after closing `==` deletes last inner character instead of breaking `==`.
        val afterBs = NoteRuns.edit(wrapped.blocks, runOf(wrapped.blocks), "==hello= world", 8)!!
        assertEquals("==hell== world", md(afterBs.blocks))
        assertFalse(afterBs.exact)
        assertEquals(8, afterBs.focus!!.cursor)

        // Backspace on 1-char highlight unwraps it cleanly.
        val single = NoteBlocks.parse("==a==")
        val cleared = NoteRuns.edit(single, runOf(single), "==a=", 4)!!
        assertEquals("", md(cleared.blocks))
        assertEquals(0, cleared.focus!!.cursor)
    }
}
