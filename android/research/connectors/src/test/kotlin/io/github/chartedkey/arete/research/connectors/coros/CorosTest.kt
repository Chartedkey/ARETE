package io.github.chartedkey.arete.research.connectors.coros

import io.github.chartedkey.arete.research.core.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CorosTest {
    private val eu = "https://mcpeu.coros.com"
    private val us = "https://mcpus.coros.com"
    private val device = """{"name":"queryDevices","inputSchema":{"type":"object","properties":{}}}"""
    private val server = JSONObject("""{
        "issuer":"$eu","authorization_endpoint":"$eu/login","token_endpoint":"$eu/token",
        "registration_endpoint":"$eu/register","userinfo_endpoint":"$eu/owner",
        "response_types_supported":["code"],"grant_types_supported":["authorization_code","refresh_token"],
        "code_challenge_methods_supported":["S256"],"token_endpoint_auth_methods_supported":["none"]
    }""")
    private var subject = "test-one"
    private var now = 1000L
    private var offline = false
    private var userInfoOffline = false
    private var rejected = false
    private var refreshes = 0
    private val requests = mutableListOf<Request>()
    private val http = CorosTransport { req ->
        if (offline) throw CorosFailure(CorosProblem.NETWORK)
        requests += req
        when (req.url) {
            "$GATEWAY/.well-known/oauth-protected-resource/mcp", "$eu/.well-known/oauth-protected-resource/mcp" ->
                Reply(200, """{"resource":"$eu/mcp","authorization_servers":["$eu"]}""")
            "$eu/.well-known/oauth-authorization-server" -> Reply(200, server.toString())
            "$eu/register" -> {
                assertEquals("none", json(req.body!!).string("token_endpoint_auth_method"))
                Reply(201, """{"client_id":"fixture"}""")
            }
            "$eu/token" -> {
                val body = req.body!!
                if ("grant_type=refresh_token" in body) {
                    assertTrue(body.contains("refresh_token=renew-$refreshes"))
                    refreshes++
                } else assertTrue("code_verifier=" in body)
                Reply(200, """{"access_token":"access-$refreshes","refresh_token":"renew-$refreshes","expires_in":120}""")
            }
            "$eu/owner" -> if (userInfoOffline) throw CorosFailure(CorosProblem.NETWORK) else Reply(200, """{"sub":"$subject"}""")
            "$eu/mcp" -> {
                assertEquals("access-$refreshes", req.bearer)
                if (rejected) Reply(401) else rpc(json(req.body!!))
            }
            else -> error("unexpected destination")
        }
    }

    private fun rpc(body: JSONObject): Reply {
        assertEquals("2.0", body.string("jsonrpc"))
        val method = body.string("method")
        val params = body.getJSONObject("params")
        val result = when (method) {
            "initialize" -> """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}}}"""
            "notifications/initialized" -> {
                assertFalse(body.has("id"))
                return Reply(202)
            }
            "tools/list" -> if (!params.has("cursor")) {
                """{"tools":[$device,{"name":"createWorkout","inputSchema":{"type":"object"}}],"nextCursor":"more"}"""
            } else {
                assertEquals("more", params.string("cursor"))
                """{"tools":[{"name":"querySportRecords","inputSchema":{"type":"object","required":["limit"],
                "properties":{"limit":{"type":"integer"}}}},{"name":"querySleepHrv","inputSchema":{"type":"object"},
                "annotations":{"readOnlyHint":false}}]}"""
            }
            "tools/call" -> when (params.string("name")) {
                "queryDevices" -> """{"structuredContent":{"devices":[{"model":"Synthetic watch"},{"unknown":11}]}}"""
                "querySportRecords" -> """{"content":[]}"""
                else -> error("unexpected tool")
            }
            else -> error("unexpected method")
        }
        val json = """{"id":${body.getInt("id")},"jsonrpc":"2.0","result":$result}"""
        return if (method == "tools/call") Reply(200, ": ping\n\ndata: $json\n\n", sse = true) else Reply(200, json)
    }

    private class Memory : CorosStore {
        var row: String? = null
        var flow: String? = null
        var selected: AccountRef? = null
        var authRequired = false
        override suspend fun owner(issuer: String, subject: String) = AccountRef("$issuer/$subject")
        override suspend fun active() = row
        override suspend fun pending() = flow
        override suspend fun savePending(encoded: String?) { flow = encoded }
        override suspend fun verify(owner: AccountRef): ConnectionId {
            expect(selected == owner, CorosProblem.ACCOUNT_MISMATCH)
            return ConnectionId(owner.value)
        }
        override suspend fun bind(owner: AccountRef, grant: String): ConnectionId {
            row = grant
            selected = owner
            return verify(owner)
        }
        override suspend fun devices(connection: ConnectionId, models: List<String?>) { check(connection.value == selected?.value) }
        override suspend fun requireAuthorization() { authRequired = true }
        override suspend fun disconnect() { row = null; flow = null; selected = null }
    }

    private val store = Memory()
    private fun client() = CorosClient(store, http, { now })
    private suspend fun start(switch: Boolean = false): Pending {
        val url = client().start(switch)
        val pending = Pending.read(json(store.flow!!))
        assertTrue(url.startsWith("$eu/login?"))
        assertTrue("code_challenge=${challenge(pending.verifier)}" in url && "code_challenge_method=S256" in url)
        assertFalse(pending.verifier in url)
        return pending
    }

    private suspend fun connect(switch: Boolean = false): CorosConnection {
        val pending = start(switch)
        return client().finish("${pending.redirect}?state=${pending.state}&code=ok")
    }

    private suspend fun fails(reason: CorosProblem, block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertEquals(reason, (failure as? CorosFailure)?.problem)
    }

    @Test fun discoveryPinsEndpointsAndRejectsDowngrades() = runBlocking {
        val discovery = Discovery(http)
        assertEquals("$eu/mcp", discovery.discover().resource)
        server.put("token_endpoint", "$us/token")
        fails(CorosProblem.METADATA) { discovery.discover(eu) }
        server.put("token_endpoint", "$eu/token").put("code_challenge_methods_supported", org.json.JSONArray().put("plain"))
        fails(CorosProblem.METADATA) { discovery.discover() }
        fails(CorosProblem.METADATA) { discovery.discover("https://mcpeu.coros.com.invalid") }
        assertTrue(requests.all { it.bearer == null && it.method == "GET" })
    }

    @Test fun cimdNeedsRealConfigurationAndRegistrationNeverGuessesAnEndpoint() = runBlocking {
        server.put("client_id_metadata_document_supported", true).remove("registration_endpoint")
        fails(CorosProblem.REGISTRATION) { start() }
        val url = CorosClient(store, http, { now }, "https://fixture.invalid/client.json").start(true)
        assertTrue("fixture.invalid" in url)
        assertTrue(requests.all { it.method == "GET" })
    }

    @Test fun pkceAndExactCallbackSurviveRestartAndRejectReplay() = runBlocking {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val flow = start()
        val ok = "${flow.redirect}?state=${flow.state}&code=fixture"
        for (url in listOf(ok.replace("mcpeu", "mcpus"), ok.replace(flow.state, "invalid"), "$ok&state=extra",
            "$ok#fragment", "$ok&iss=$us", "$ok%zz")) fails(CorosProblem.CALLBACK) { client().finish(url) }
        assertFalse(requests.any { it.url == "$eu/token" })
        client().finish(ok)
        fails(CorosProblem.CALLBACK) { client().finish(ok) }
        val cancel = start()
        fails(CorosProblem.CONSENT_DENIED) { client().finish("${cancel.redirect}?state=${cancel.state}&error=access_denied") }
        assertNull(store.flow)
        assertNotNull(store.row)
    }

    @Test fun statelessInitializationDiscoveryAndReadOnlyCalls() = runBlocking {
        val info = connect()
        assertEquals(setOf("queryDevices", "querySportRecords"), info.tools)
        assertEquals(listOf("Synthetic watch", null), info.models)
        val methods = requests.filter { it.url == "$eu/mcp" }.map { json(it.body!!).string("method") }
        assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call"), methods)
        val count = requests.size
        fails(CorosProblem.TOOL_UNAVAILABLE) { client().read(info.id, "createWorkout", JSONObject()) }
        fails(CorosProblem.ACCOUNT_MISMATCH) { client().read(ConnectionId("another"), "queryDevices", JSONObject()) }
        assertEquals(count, requests.size)
        for (name in listOf("querySleepHrv", "queryDailyHealthData", "querySportRecords")) {
            fails(CorosProblem.TOOL_UNAVAILABLE) { client().read(info.id, name, JSONObject()) }
        }
        assertTrue(client().read(info.id, "querySportRecords", JSONObject().put("limit", 1)).has("content"))
    }

    @Test fun offlineRestartRotationAndOneRetryOnly() = runBlocking {
        val info = connect()
        val saved = store.row
        now += 130
        offline = true
        fails(CorosProblem.NETWORK) { client().restore() }
        assertEquals(saved, store.row)
        offline = false
        userInfoOffline = true
        fails(CorosProblem.NETWORK) { client().restore() }
        assertTrue(Grant.read(json(store.row!!)).needsConfirmation)
        userInfoOffline = false
        assertEquals(info.id, client().restore()?.id)
        assertFalse(Grant.read(json(store.row!!)).needsConfirmation)
        assertEquals("renew-1", json(store.row!!).string("refresh"))
        assertEquals("access-1", json(store.row!!).string("access"))
        rejected = true
        fails(CorosProblem.AUTH_REQUIRED) { client().restore() }
        assertTrue(store.authRequired)
        assertEquals(2, refreshes)
    }

    @Test fun refreshAndReauthorizationRejectOwnerOrIssuerChange() = runBlocking {
        val info = connect()
        val calls = requests.count { it.url == "$eu/mcp" }
        now += 121
        server.put("issuer", us)
        fails(CorosProblem.METADATA) { client().restore() }
        assertEquals(0, refreshes)
        server.put("issuer", eu)
        subject = "test-two"
        fails(CorosProblem.ACCOUNT_MISMATCH) { client().restore() }
        fails(CorosProblem.ACCOUNT_MISMATCH) { connect() }
        assertTrue(Grant.read(json(store.row!!)).needsConfirmation)
        assertEquals(calls, requests.count { it.url == "$eu/mcp" })
        assertNotEquals(info.id, connect(true).id)
        client().disconnect()
        assertNull(client().restore())
    }

    @Test fun errorsNeverIncludeServerMessagesOrCredentials() = runBlocking {
        val secret = "synthetic-private-value"
        for ((code, problem) in mapOf(401 to CorosProblem.AUTH_REQUIRED, 403 to CorosProblem.PERMISSION,
            429 to CorosProblem.RATE_LIMIT, 503 to CorosProblem.SERVER)) {
            val response = Reply(code, secret, retryAfter = secret)
            val failure = runCatching { response.checked() }.exceptionOrNull() as CorosFailure
            assertEquals(problem, failure.problem)
            assertNull(failure.retryAfter)
            assertFalse(secret in failure.stackTraceToString() + response + Request(eu, secret, bearer = secret))
        }
        fails(CorosProblem.PROTOCOL) { json(secret) }
    }

    @Test fun sseStopsOnTheMatchingEventAndCountsBytesAcrossEvents() = runBlocking {
        val events = ": ping\r\n\r\ndata: {\"id\":1}\n\ndata: {\"id\":2}\n\n"
        val stream = (events + "never parse this").byteInputStream()
        assertEquals(2, sseResult(readResponse(stream, 2), 2)?.getInt("id"))
        fails(CorosProblem.RESPONSE_SIZE) { readResponse(events.byteInputStream(), 2, events.length - 1) }
        fails(CorosProblem.RESPONSE_SIZE) { readResponse(events.byteInputStream(), null, 4) }
    }

    @Test fun idTokenRequiresIssuerAudienceExpiryAndLoginNonce() = runBlocking {
        val flow = start()
        val claims = JSONObject().put("sub", subject).put("aud", flow.client.id).put("exp", now + 600)
            .put("iss", eu).put("nonce", flow.nonce)
        fun encode(text: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(text.encodeToByteArray())
        val tokenEndpoint = CorosTransport { request ->
            assertEquals("$eu/token", request.url)
            val header = encode("""{"alg":"RS256"}""")
            val token = "$header.${encode(claims.toString())}.fixture"
            Reply(200, """{"id_token":"$token","access_token":"fixture-a","refresh_token":"fixture-r","expires_in":600}""")
        }
        val oauth = OAuth(tokenEndpoint, { now })
        val meta = Discovery(http).discover(eu)
        assertEquals(subject, oauth.exchange(meta, flow, "ok").subject)
        for ((field, invalid) in mapOf("iss" to us, "aud" to "another-client", "exp" to now, "nonce" to "replayed")) {
            val expected = claims.get(field)
            claims.put(field, invalid)
            fails(CorosProblem.ACCOUNT_MISMATCH) { oauth.exchange(meta, flow, "ok") }
            claims.put(field, expected)
        }
    }

    @Test fun cancellingRestoreReleasesLockAndPreservesGrant() = runBlocking {
        connect()
        val started = CompletableDeferred<Unit>()
        var stall = true
        val client = CorosClient(store, CorosTransport { request ->
            if (stall) {
                started.complete(Unit)
                awaitCancellation()
            }
            http.send(request)
        }, { now })
        val saved = store.row
        withTimeout(5_000) {
            val operation = launch { client.restore() }
            started.await()
            operation.cancelAndJoin()
            assertEquals(saved, store.row)
            stall = false
            assertNotNull(client.restore())
        }
    }

    @Test fun untrustedMetadataRedirectAndParserDiagnosticsAreContained() = runBlocking {
        val marker = "synthetic-private-value"
        val redirected = CorosTransport { Reply(302, location = "https://example.invalid/.well-known/openid-configuration") }
        fails(CorosProblem.METADATA) { CorosClient(store, redirected, { now }).start(true) }
        val broken = CorosTransport { request ->
            if (request.url == "$eu/token") Reply(200,
                """{"access_token":"fixture","refresh_token":"fixture","expires_in":"$marker"}""") else http.send(request)
        }
        val flow = start()
        val failure = runCatching {
            CorosClient(store, broken, { now }).finish("${flow.redirect}?code=x&state=${flow.state}")
        }.exceptionOrNull()
        assertEquals(CorosProblem.PROTOCOL, (failure as CorosFailure).problem)
        assertFalse(marker in failure.stackTraceToString())
        assertNull(store.row)
    }
}
