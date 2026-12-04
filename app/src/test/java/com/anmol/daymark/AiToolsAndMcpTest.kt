package com.anmol.daymark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AiToolsAndMcpTest {

    @Test fun mcpProtocolBuildsValidJsonRpcAndResolvesUrls() {
        val req = McpProtocol.buildJsonRpcRequest(7, "tools/call", """{"name":"search","arguments":{"q":"hi"}}""")
        assertTrue(req.contains(""""jsonrpc":"2.0""""))
        assertTrue(req.contains(""""id":7"""))
        assertTrue(req.contains(""""method":"tools/call""""))
        assertTrue(req.contains(""""arguments":{"q":"hi"}"""))

        val notif = McpProtocol.buildJsonRpcNotification("notifications/initialized")
        assertTrue(notif.contains(""""method":"notifications/initialized""""))
        assertFalse(notif.contains(""""id""""))

        assertEquals(
            "https://mcp.example.com/messages?sessionId=abc",
            McpProtocol.resolveEndpointUrl("https://mcp.example.com/sse", "/messages?sessionId=abc")
        )
        assertEquals("my_notion_server", McpProtocol.sanitizeSlug("My Notion Server!"))
    }

    @Test fun mcpProtocolParsesSseResponsesAndLegacyEndpoint() {
        val sse = """
            : keepalive

            event: message
            data: {"jsonrpc":"2.0","id":1,
            data: "result":{"tools":[{"name":"list_emails"}]}}

        """.trimIndent()
        val json = McpProtocol.extractJsonRpcFromSse(sse)
        assertNotNull(json)
        assertTrue(json!!.contains("list_emails"))

        val endpointSse = "event: endpoint\ndata: /message?session=xyz123\n\n"
        assertEquals("/message?session=xyz123", McpProtocol.extractSseEndpointEvent(endpointSse))
        assertNull(McpProtocol.extractJsonRpcFromSse(endpointSse))
    }

    @Test fun aiToolsExtractsAndStripsToolCallsCleanly() {
        val modelReply = """
            Let me check your inbox for flights.
            <tool_call>{"name":"gmail_search","arguments":{"query":"flight OR airline","maxResults":5}}</tool_call>
            <tool_call>{"name":"gmail_labels"}</tool_call>
        """.trimIndent()

        val calls = AiTools.extractToolCalls(modelReply)
        assertEquals(2, calls.size)
        assertEquals("gmail_search", calls[0].name)
        assertTrue(calls[0].argumentsJson.contains("flight OR airline"))
        assertEquals("gmail_labels", calls[1].name)
        assertEquals("{}", calls[1].argumentsJson)

        val stripped = AiTools.stripToolCalls(modelReply)
        assertEquals("Let me check your inbox for flights.", stripped)

        val partialStream = "Looking it up now.\n<tool_call>{\"name\":\"gmail_search"
        assertEquals("Looking it up now.", AiTools.stripToolCalls(partialStream))
    }

    @Test fun gmailConnectorPkceBase64QueryParamsAndAuthUrlWork() {
        // RFC 7636 Appendix B test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, GmailConnector.generateCodeChallenge(verifier))

        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("Hello Daymark\nLine 2".toByteArray(Charsets.UTF_8))
        assertEquals("Hello Daymark\nLine 2", GmailConnector.decodeBase64Url(encoded))

        val params = GmailConnector.parseQueryParams("GET /oauth2redirect?code=abc123&state=xyz%3D1 HTTP/1.1")
        assertEquals("abc123", params["code"])
        assertEquals("xyz=1", params["state"])

        val authUrl = GmailConnector.buildAuthUrl(
            clientId = "123.apps.googleusercontent.com",
            redirectUri = "http://127.0.0.1:45678/oauth2redirect",
            codeChallenge = expectedChallenge,
            state = "state42"
        )
        assertTrue(authUrl.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
        assertTrue(authUrl.contains("code_challenge_method=S256"))
        assertTrue(authUrl.contains("gmail.readonly"))
        assertTrue(authUrl.contains("access_type=offline"))
    }

    @Test fun gmailConnectorResolvesBundledAndCustomClientCredentialsSafely() {
        // Uses bundled credentials when no custom ID is saved.
        val bundled = GmailConnector.resolveClientCredentials(
            customId = "",
            customSecret = null,
            bundledId = "bundled-id.apps.googleusercontent.com",
            bundledSecret = "bundled-secret"
        )
        assertEquals("bundled-id.apps.googleusercontent.com", bundled.first)
        assertEquals("bundled-secret", bundled.second)

        // Custom client ID overrides bundled ID and never leaks bundled secret.
        val customWithoutSecret = GmailConnector.resolveClientCredentials(
            customId = "custom-id.apps.googleusercontent.com",
            customSecret = "",
            bundledId = "bundled-id.apps.googleusercontent.com",
            bundledSecret = "bundled-secret"
        )
        assertEquals("custom-id.apps.googleusercontent.com", customWithoutSecret.first)
        assertNull(customWithoutSecret.second)

        // Custom client ID + custom secret uses both.
        val customWithSecret = GmailConnector.resolveClientCredentials(
            customId = "custom-id.apps.googleusercontent.com",
            customSecret = "custom-secret",
            bundledId = "bundled-id.apps.googleusercontent.com",
            bundledSecret = "bundled-secret"
        )
        assertEquals("custom-id.apps.googleusercontent.com", customWithSecret.first)
        assertEquals("custom-secret", customWithSecret.second)
    }

    @Test fun todayWidgetSpecConnectionDefaultsRemainBackwardsCompatible() {
        val spec = TodayWidgetSpec(title = "Test", prompt = "Summary")
        assertFalse(spec.includeGmail)
        assertEquals("newer_than:1d", spec.gmailQuery)
        assertTrue(spec.mcpServerIds.isEmpty())
        assertTrue(spec.mcpRefreshCalls.isEmpty())
        assertEquals("", spec.templateId)
    }

    @Test fun daymarkWriteToolsCreateUpdateCompleteDeleteAndRespectPrivateVault() {
        val today = DaymarkToolEngine.parseDate("2026-12-03")!!
        val baseSnapshot = BoardSnapshot(
            cards = listOf(
                BoardCard(
                    id = "priv-1",
                    workspace = Workspace.NOTES,
                    columnId = "col-notes",
                    kind = CardKind.NOTE,
                    title = "Secret Vault Note",
                    details = "Top secret",
                    isPrivate = true
                )
            ),
            columns = listOf(
                BoardColumn(id = "col-todo", workspace = Workspace.TODOS, name = "Inbox", pageId = DEFAULT_TODO_PAGE_ID),
                BoardColumn(id = "col-cal-today", workspace = Workspace.CALENDAR, name = "Today"),
                BoardColumn(id = "col-cal-week", workspace = Workspace.CALENDAR, name = "This week"),
                BoardColumn(id = "col-notes", workspace = Workspace.NOTES, name = "Inbox", pageId = DEFAULT_NOTES_PAGE_ID),
                BoardColumn(id = "col-habits", workspace = Workspace.TRACK, name = "Habits")
            ),
            views = Workspace.entries.associateWith { BoardView.LIST },
            todoPages = listOf(BoardPage(DEFAULT_TODO_PAGE_ID, "Inbox")),
            notesPages = listOf(BoardPage(DEFAULT_NOTES_PAGE_ID, "Inbox"))
        )

        // 1. Create a task
        val createdTask = DaymarkToolEngine.execute(
            baseSnapshot,
            "daymark_create_task",
            """{"title":"Pay electricity bill","dueDate":"2026-12-04","dueTime":"14:30","important":true,"repeat":"monthly"}""",
            today
        ).getOrThrow()
        assertTrue(createdTask.mutated)
        val task = createdTask.snapshot.cards.first { it.kind == CardKind.TASK }
        assertEquals("Pay electricity bill", task.title)
        assertEquals(today + 1, task.dueDay)
        assertEquals(14 * 60 + 30, task.dueMinute)
        assertTrue(task.important)
        assertEquals(Repeat.MONTHLY.id, task.repeat)

        // 2. Complete repeating task (spawns next occurrence) and reopen
        val completed = DaymarkToolEngine.execute(
            createdTask.snapshot,
            "daymark_complete_task",
            """{"id":"${task.id}","completed":true}""",
            today
        ).getOrThrow()
        assertTrue(completed.mutated)
        assertTrue(completed.snapshot.cards.first { it.id == task.id }.completed)
        assertEquals(2, completed.snapshot.cards.count { it.kind == CardKind.TASK })

        val reopened = DaymarkToolEngine.execute(
            completed.snapshot,
            "daymark_complete_task",
            """{"id":"${task.id}","completed":false}""",
            today
        ).getOrThrow()
        assertFalse(reopened.snapshot.cards.first { it.id == task.id }.completed)
        assertEquals(1, reopened.snapshot.cards.count { it.kind == CardKind.TASK })

        // 3. Create event & update it
        val createdEvent = DaymarkToolEngine.execute(
            reopened.snapshot,
            "daymark_create_event",
            """{"title":"Dentist","date":"2026-12-05","startTime":"10:00","durationMinutes":45}""",
            today
        ).getOrThrow()
        val event = createdEvent.snapshot.cards.first { it.kind == CardKind.EVENT }
        assertEquals("Dentist", event.title)
        assertEquals(today + 2, event.dueDay)
        assertEquals(600, event.dueMinute)
        assertEquals(45, event.durationMinutes)

        val updatedEvent = DaymarkToolEngine.execute(
            createdEvent.snapshot,
            "daymark_update_item",
            """{"id":"${event.id}","title":"Dentist Checkup","dueTime":"11:15"}""",
            today
        ).getOrThrow()
        val eventAfter = updatedEvent.snapshot.cards.first { it.id == event.id }
        assertEquals("Dentist Checkup", eventAfter.title)
        assertEquals(11 * 60 + 15, eventAfter.dueMinute)

        // 4. Create habit & check it in
        val createdHabit = DaymarkToolEngine.execute(
            updatedEvent.snapshot,
            "daymark_create_habit",
            """{"title":"Morning Run","time":"07:00"}""",
            today
        ).getOrThrow()
        val habit = createdHabit.snapshot.cards.first { it.kind == CardKind.HABIT }
        val checkedIn = DaymarkToolEngine.execute(
            createdHabit.snapshot,
            "daymark_check_in_habit",
            """{"id":"${habit.id}","done":true}""",
            today
        ).getOrThrow()
        assertTrue(checkedIn.snapshot.cards.first { it.id == habit.id }.checkedOn(today))

        // 5. Create note
        val createdNote = DaymarkToolEngine.execute(
            checkedIn.snapshot,
            "daymark_create_note",
            """{"title":"Trip Packing","body":"- Passport\n- Charger","pinned":true}""",
            today
        ).getOrThrow()
        val note = createdNote.snapshot.cards.first { it.kind == CardKind.NOTE && !it.isPrivate }
        assertEquals("Trip Packing", note.title)
        assertTrue(note.pinned)

        // 6. List items never exposes private vault notes
        val listed = DaymarkToolEngine.execute(
            createdNote.snapshot,
            "daymark_list_items",
            """{"kind":"all"}""",
            today
        ).getOrThrow()
        assertFalse(listed.mutated)
        assertTrue(listed.message.contains("Trip Packing"))
        assertFalse(listed.message.contains("Secret Vault Note"))

        // 7. Update & delete refuse private vault cards
        val updatePrivate = DaymarkToolEngine.execute(
            createdNote.snapshot,
            "daymark_update_item",
            """{"id":"priv-1","title":"Hacked"}""",
            today
        )
        assertTrue(updatePrivate.isFailure)

        val deletePrivate = DaymarkToolEngine.execute(
            createdNote.snapshot,
            "daymark_delete_item",
            """{"id":"priv-1"}""",
            today
        )
        assertTrue(deletePrivate.isFailure)

        // 8. Delete non-private task succeeds
        val deleted = DaymarkToolEngine.execute(
            createdNote.snapshot,
            "daymark_delete_item",
            """{"id":"${task.id}"}""",
            today
        ).getOrThrow()
        assertTrue(deleted.mutated)
        assertTrue(deleted.snapshot.cards.none { it.id == task.id })
    }
}
