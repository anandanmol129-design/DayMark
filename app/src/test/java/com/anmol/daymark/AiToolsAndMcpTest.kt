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
    }
}
