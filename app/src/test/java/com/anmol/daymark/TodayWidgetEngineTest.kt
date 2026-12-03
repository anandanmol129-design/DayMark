package com.anmol.daymark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodayWidgetEngineTest {

    @Test fun parseTemplateBuildExtractsSchemaTemplateAndData() {
        val reply = """
            Here is your widget:
            <schema>
            { "headline": "string", "items": [{"title": "string"}] }
            </schema>
            <template>
            ```html
            <style>.card { padding: 8px; }</style>
            <div id="app"></div>
            <script>window.renderWidget = function(data) {};</script>
            ```
            </template>
            <data>
            {"headline":"3 emails","items":[{"title":"Invoice due"}]}
            </data>
        """.trimIndent()

        val (schema, template, data) = TodayWidgetSkill.parseTemplateBuild(reply)
        assertNotNull(schema)
        assertTrue(schema!!.contains("headline"))
        assertNotNull(template)
        assertTrue(template!!.contains("window.renderWidget"))
        assertFalse(template.contains("```"))
        assertNotNull(data)
        assertTrue(data!!.contains("Invoice due"))
    }

    @Test fun parseTemplateBuildHandlesMalformedReplyGracefully() {
        val (schema, template, data) = TodayWidgetSkill.parseTemplateBuild("Just some plain prose with no tags or JSON.")
        assertNull(schema)
        assertNull(template)
        assertNull(data)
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

    @Test fun parseTemplateBuildHandlesUnclosedTagsAndTrailingCommas() {
        val messy = """
            <schema>
            {"headline":"string"}
            <template>
            <div id="app"></div><script>window.renderWidget = function(){};</script>
            <data>
            // comment line from model
            {"headline":"Mail","items":[{"title":"Invoice",},],}
        """.trimIndent()
        val (schema, template, data) = TodayWidgetSkill.parseTemplateBuild(messy)
        assertNotNull(schema)
        assertNotNull(template)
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
}
