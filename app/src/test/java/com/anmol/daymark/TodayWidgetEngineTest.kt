package com.anmol.daymark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayWidgetEngineTest {

    @Test fun builtInWidgetsHaveValidTemplatesSchemasAndSampleData() {
        assertEquals(4, BuiltInWidgets.ALL.size)
        for (builtIn in BuiltInWidgets.ALL) {
            assertEquals(builtIn, BuiltInWidgets.byId(builtIn.id))
            assertEquals(builtIn.id, builtIn.defaultSpec.templateId)
            assertTrue("${builtIn.id} template should define window.renderWidget", builtIn.templateHtml.contains("window.renderWidget"))
            assertNotNull("${builtIn.id} sampleDataJson should be valid JSON", TodayWidgetSkill.extractJsonObject(builtIn.sampleDataJson))
            assertTrue("${builtIn.id} schema should be non-blank", builtIn.dataSchema.isNotBlank())
            val prompt = TodayWidgetSkill.dataUpdateSystemPrompt(builtIn.defaultSpec)
            assertTrue(prompt.contains(builtIn.defaultSpec.title))
            assertTrue(prompt.contains(builtIn.dataSchema))
        }
        assertNull(BuiltInWidgets.byId("nonexistent_template"))
    }

    @Test fun extractJsonObjectHandlesFencesAndSurroundingProse() {
        val fenced = """
            Sure, here is the refreshed JSON:
            ```json
            {
              "count": 2,
              "summary": "Two updates from {team}"
            }
            ```
            Let me know if you want changes.
        """.trimIndent()
        val parsed = TodayWidgetSkill.extractJsonObject(fenced)
        assertNotNull(parsed)
        assertTrue(Regex("\"count\"\\s*:\\s*2").containsMatchIn(parsed!!))
        assertTrue(parsed.contains("Two updates from {team}"))
        assertNull(TodayWidgetSkill.extractJsonObject("Not json {bad: json}"))
    }

    @Test fun extractChatDataUpdateStripsWidgetDataTag() {
        val reply = """
            I've marked the invoice email as urgent and hidden newsletters.
            <widget_data>
            {"headline":"1 urgent email","urgentCount":1}
            </widget_data>
        """.trimIndent()

        val (visible, data) = TodayWidgetSkill.extractChatDataUpdate(reply)
        assertEquals("I've marked the invoice email as urgent and hidden newsletters.", visible)
        assertNotNull(data)
        assertTrue(data!!.contains("\"urgentCount\":1"))
    }

    @Test fun buildPreviewHtmlEscapesScriptBreakoutSequences() {
        val maliciousData = """{"subject":"Hello </script><script>alert(1)</script>"}"""
        val html = TodayWidgetSkill.buildPreviewHtml(
            templateHtml = "<div id=\"app\"></div><script>window.renderWidget = function(){};</script>",
            dataJson = maliciousData,
            themeCss = TodayWidgetSkill.themeCss(light = false, accent = Accents.TODAY),
            talkable = true
        )
        assertFalse(html.contains("</script><script>alert(1)"))
        assertTrue(html.contains("<\\/script>"))
        assertTrue(html.contains("window.__WIDGET_TALKABLE__ = true;"))
        assertTrue(html.contains("id=\"dw-stage\""))
        assertTrue(html.contains("getBoundingClientRect().height"))
        assertFalse(html.contains("documentElement.scrollHeight"))
    }

    @Test fun parseRssAndAtomFeedsExtractsItemsCleanly() {
        val rss = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0">
              <channel>
                <title>Tech News</title>
                <item>
                  <title>Android <b>16</b> Update</title>
                  <description>&lt;p&gt;New widget APIs &amp;amp; improvements.&lt;/p&gt;</description>
                  <pubDate>Thu, 26 Nov 2026 08:00:00 GMT</pubDate>
                  <link>https://example.com/android</link>
                </item>
              </channel>
            </rss>
        """.trimIndent()
        val rssItems = WidgetFeedFetcher.parseRssOrAtom(rss)
        assertEquals(1, rssItems.size)
        assertEquals("Android 16 Update", rssItems[0].title)
        assertTrue(rssItems[0].summary.contains("New widget APIs"))
        assertEquals("https://example.com/android", rssItems[0].link)

        val atom = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>Release Notes</title>
                <link rel="alternate" href="https://example.com/release" />
                <updated>2026-11-26T09:00:00Z</updated>
                <summary>Everything runs locally.</summary>
              </entry>
            </feed>
        """.trimIndent()
        val atomItems = WidgetFeedFetcher.parseRssOrAtom(atom)
        assertEquals(1, atomItems.size)
        assertEquals("Release Notes", atomItems[0].title)
        assertEquals("https://example.com/release", atomItems[0].link)
        assertEquals("Everything runs locally.", atomItems[0].summary)
    }

    @Test fun notificationFilterMatchesMailMessagesAllAndCustom() {
        val gmail = CapturedNotification("1", "com.google.android.gm", "Gmail", "Flight", "Gate B4", 1000L)
        val whatsapp = CapturedNotification("2", "com.whatsapp", "WhatsApp", "Alex", "Lunch?", 1000L)
        val bank = CapturedNotification("3", "com.example.bank", "Example Bank", "Alert", "Deposit", 1000L)

        assertTrue(WidgetNotifications.matchesFilter(gmail, "mail"))
        assertFalse(WidgetNotifications.matchesFilter(whatsapp, "mail"))

        assertTrue(WidgetNotifications.matchesFilter(whatsapp, "messages"))
        assertFalse(WidgetNotifications.matchesFilter(gmail, "messages"))

        assertTrue(WidgetNotifications.matchesFilter(bank, "all"))
        assertTrue(WidgetNotifications.matchesFilter(bank, "bank, proton"))
        assertFalse(WidgetNotifications.matchesFilter(whatsapp, "bank, proton"))
    }

    @Test fun extractJsonObjectHandlesCommentsAndTrailingCommas() {
        val messy = """
            // comment line from model
            {"headline":"Mail","items":[{"title":"Invoice",},],}
        """.trimIndent()
        val data = TodayWidgetSkill.extractJsonObject(messy)
        assertNotNull(data)
        assertTrue(data!!.contains("Invoice"))
    }

    @Test fun widgetSpecDefaultsOnTodayAndBriefPromptUsesMarkdown() {
        val spec = TodayWidgetSpec(title = "Test", prompt = "Goal")
        assertTrue(spec.onToday)
        assertTrue(TodayBrief.system.contains("###"))
        assertTrue(TodayBrief.system.contains("**bold**"))
        assertTrue(TodayBrief.system.contains("- "))
    }

    @Test fun aiHomeWidgetKindAndEmptyDataAreSafe() {
        assertEquals("AI", WidgetKind.AI.title)
        assertTrue(WidgetKind.AI.usesTextSize)
        assertTrue(WidgetKind.AI.usesAccent)
        val mailSpec = BuiltInWidgets.byId(BuiltInWidgets.MAIL_SUMMARY)!!.defaultSpec
        assertTrue(AiHomeWidgetData.linesOf(mailSpec, null).isEmpty())
        assertTrue(AiHomeWidgetData.linesOf(mailSpec, "").isEmpty())
        assertTrue(AiHomeWidgetData.linesOf(mailSpec, "not json").isEmpty())
    }
}
