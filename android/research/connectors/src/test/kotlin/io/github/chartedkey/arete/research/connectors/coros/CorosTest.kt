package io.github.chartedkey.arete.research.connectors.coros

import io.github.chartedkey.arete.research.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CorosTest {
    private val euCallback = "http://127.0.0.1:43123/callback/eu"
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
    private var onRefresh: (JSONObject) -> Unit = {}
    private val requests = mutableListOf<Request>()
    private val http = CorosTransport { req ->
        if (offline) throw CorosFailure(CorosProblem.NETWORK)
        requests += req
        if (req.probe) {
            assertTrue(req.url in setOf("$GATEWAY/mcp", "$eu/mcp"))
            assertEquals("GET", req.method)
            assertNull(req.bearer)
            Reply(401, challenges = listOf("Bearer realm=\"test\""))
        } else when (req.url) {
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
                val pair = JSONObject().put("access_token", "access-$refreshes")
                    .put("refresh_token", "renew-$refreshes").put("expires_in", 120)
                if ("grant_type=refresh_token" in body) onRefresh(pair)
                Reply(200, pair.toString())
            }
            "$eu/owner" -> if (userInfoOffline) throw CorosFailure(CorosProblem.NETWORK) else Reply(200, """{"sub":"$subject"}""")
            "$eu/mcp" -> {
                assertEquals("access-$refreshes", req.bearer)
                val body = json(req.body!!)
                when {
                    rejected -> Reply(401)
                    req.session == null && body.string("method") == "notifications/initialized" -> Reply(400)
                    else -> rpc(body)
                }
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
        override val authorizationLock = Mutex()
        var row: String? = null
        var flow: String? = null
        var selected: AccountRef? = null
        var authRequired = false
        var snapshot: List<String?>? = null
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
        override suspend fun devices(connection: ConnectionId, models: List<String?>) {
            check(connection.value == selected?.value)
            snapshot = models
        }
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
        return client().finish("${pending.redirect}?state=${pending.state}&iss=$eu&code=ok")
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

    @Test fun configuredCimdTakesPriorityWithoutRegistrationEndpoint() = runBlocking {
        server.put("client_id_metadata_document_supported", true).remove("registration_endpoint")
        val url = CorosClient(store, http, { now }, "https://fixture.invalid/client.json").start(true)
        assertTrue("fixture.invalid" in url)
        assertTrue(requests.all { it.method == "GET" })
    }

    @Test fun pkceAndExactCallbackSurviveRestartAndRejectReplay() = runBlocking {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val flow = start()
        val ok = "${flow.redirect}?state=${flow.state}&iss=$eu&code=fixture"
        for (url in listOf(ok.replace("mcpeu", "mcpus"), ok.replace(flow.state, "invalid"), "$ok&state=extra",
            "$ok#fragment", "$ok&iss=$us", "$ok%zz")) fails(CorosProblem.CALLBACK) { client().finish(url) }
        assertFalse(requests.any { it.url == "$eu/token" })
        client().finish(ok)
        fails(CorosProblem.CALLBACK) { client().finish(ok) }
        val cancel = start()
        fails(CorosProblem.CONSENT_DENIED) { client().finish("${cancel.redirect}?state=${cancel.state}&iss=$eu&error=access_denied") }
        assertNull(store.flow)
        assertNotNull(store.row)
    }

    @Test fun statelessInitializationDiscoveryAndReadOnlyCalls() = runBlocking {
        val info = connect()
        assertEquals(setOf("queryDevices", "querySportRecords"), info.tools)
        assertEquals(listOf("Synthetic watch", null), info.models)
        val methods = requests.filter { it.url == "$eu/mcp" && it.bearer != null }.map { json(it.body!!).string("method") }
        assertEquals(listOf("initialize", "tools/list", "tools/list", "tools/call"), methods)
        assertTrue(requests.all { it.session == null && it.method != "DELETE" })
        assertEquals(info.id, client().restore()?.id)
        assertEquals(1, requests.count { it.url == "$eu/token" })
        val count = requests.size
        fails(CorosProblem.TOOL_UNAVAILABLE) { client().read(info.id, "createWorkout", JSONObject()) }
        fails(CorosProblem.ACCOUNT_MISMATCH) { client().read(ConnectionId("another"), "queryDevices", JSONObject()) }
        assertEquals(count, requests.size)
        for (name in listOf("querySleepHrv", "queryDailyHealthData", "querySportRecords")) {
            fails(CorosProblem.TOOL_UNAVAILABLE) { client().read(info.id, name, JSONObject()) }
        }
        assertTrue(client().read(info.id, "querySportRecords", JSONObject().put("limit", 1)).has("content"))
    }

    @Test fun explicitSessionSendsInitializedAndClosesOnce() = runBlocking {
        val methods = mutableListOf<String>()
        val transport = CorosTransport { req ->
            if (req.url != "$eu/mcp" || req.probe) return@CorosTransport http.send(req)
            val method = req.body?.let { json(it).string("method") } ?: req.method
            methods += method
            if (method == "initialize") {
                assertNull(req.session)
                Reply(200, http.send(req).body, session = "synthetic-session")
            } else {
                assertEquals("synthetic-session", req.session)
                if (method == "DELETE") Reply(204) else http.send(req)
            }
        }
        val pending = start()
        val instance = CorosClient(store, transport, { now })
        instance.finish("${pending.redirect}?code=fixture&state=${pending.state}")
        assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call", "DELETE"), methods)
        assertNull(instance.lastMcpFailure)
    }

    @Test fun protocolFailuresAfterBindingPreserveAccessAndIdentifyOnlySafeStage() = runBlocking {
        val marker = "synthetic-private-marker"
        for ((stage, method) in mapOf(CorosMcpStage.INITIALIZE to "initialize",
            CorosMcpStage.TOOLS_LIST to "tools/list", CorosMcpStage.TOOL_CALL to "tools/call")) {
            store.disconnect()
            requests.clear()
            var broken = true
            val transport = CorosTransport { req ->
                if (!broken || req.bearer == null || req.url != "$eu/mcp" ||
                    json(req.body!!).string("method") != method) return@CorosTransport http.send(req)
                val id = req.responseId
                when (stage) {
                    CorosMcpStage.INITIALIZE -> Reply(400, marker)
                    CorosMcpStage.TOOLS_LIST -> Reply(200, """{"jsonrpc":"2.0","id":$id,"result":{"tools":"$marker"}}""")
                    else -> Reply(200, """{"jsonrpc":"2.0","id":$id,"result":{"isError":true}}""")
                }
            }
            val session = CorosClient(store, transport, { now })
            val flow = start()
            fails(CorosProblem.PROTOCOL) { session.finish("${flow.redirect}?code=fixture&state=${flow.state}") }
            val saved = store.row
            assertNotNull(saved)
            val status = if (stage == CorosMcpStage.INITIALIZE) 400 else 200
            val expected = CorosMcpFailure(stage, status, CorosProblem.PROTOCOL)
            assertEquals(expected, session.lastMcpFailure)
            fails(CorosProblem.PROTOCOL) { session.restore() }
            assertEquals(expected, session.lastMcpFailure)
            for (secret in listOf(marker, subject, flow.state, eu, "access-0", "renew-0")) {
                assertFalse(secret in session.lastMcpFailure.toString())
            }
            assertEquals(saved, store.row)
            assertFalse(store.authRequired)
            broken = false
            assertEquals(listOf("Synthetic watch", null), session.restore()?.models)
            assertNull(session.lastMcpFailure)
            assertEquals(1, requests.count { it.url == "$eu/token" })
        }
    }

    @Test fun unknownDeviceFormatKeepsAccessToolsAndSnapshotUntilExplicitEmptyList() = runBlocking {
        val marker = "synthetic-private-marker"
        var response = """{"content":[{"type":"text","text":"$marker"}]}"""
        val session = CorosClient(store, CorosTransport { req ->
            if (req.bearer != null && req.url == "$eu/mcp" && json(req.body!!).string("method") == "tools/call") {
                Reply(200, """{"jsonrpc":"2.0","id":${req.responseId},"result":$response}""")
            } else http.send(req)
        }, { now })
        val flow = start()
        val first = session.finish("${flow.redirect}?code=fixture&state=${flow.state}")
        assertNull(first.models)
        assertTrue("queryDevices" in first.tools)
        assertNull(store.snapshot)
        val saved = checkNotNull(store.row)
        val warning = CorosMcpFailure(CorosMcpStage.DEVICE_FORMAT, 200, CorosProblem.PROTOCOL, DeviceFormat.TEXT)
        assertEquals(warning, session.lastMcpFailure)
        assertEquals(first.id, session.restore()?.id)
        assertEquals(warning, session.lastMcpFailure)
        val beforeRead = requests.size
        val records = client().read(first.id, "querySportRecords", JSONObject().put("limit", 1))
        assertTrue(records.has("content"))
        val calls = requests.drop(beforeRead).mapNotNull { it.body?.let(::json)?.optJSONObject("params")?.opt("name") }
        assertEquals(listOf("querySportRecords"), calls)
        response = """{"structuredContent":{"deviceName":"Synthetic watch"}}"""
        assertEquals(listOf("Synthetic watch"), session.restore()?.models)
        assertNull(session.lastMcpFailure)
        response = """{"structuredContent":{"$marker":"$marker"}}"""
        assertNull(checkNotNull(session.restore()).models)
        assertEquals(listOf("Synthetic watch"), store.snapshot)
        assertEquals(DeviceFormat.STRUCTURED, session.lastMcpFailure?.deviceFormat)
        for (secret in listOf(marker, subject, flow.state, eu, "access-0", "renew-0", "Synthetic watch")) {
            assertFalse(secret in session.lastMcpFailure.toString())
        }
        response = """{"structuredContent":{"devices":[]}}"""
        assertTrue(checkNotNull(session.restore()?.models).isEmpty())
        assertEquals(emptyList<String>(), store.snapshot)
        assertNull(session.lastMcpFailure)
        assertFalse(store.authRequired)
        assertEquals(saved, store.row)
        assertEquals(1, requests.count { it.url == "$eu/token" })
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
        val calls = requests.count { it.url == "$eu/mcp" && it.bearer != null }
        now += 121
        server.put("issuer", us)
        fails(CorosProblem.METADATA) { client().restore() }
        assertEquals(0, refreshes)
        server.put("issuer", eu)
        subject = "test-two"
        fails(CorosProblem.ACCOUNT_MISMATCH) { client().restore() }
        fails(CorosProblem.ACCOUNT_MISMATCH) { connect() }
        assertTrue(Grant.read(json(store.row!!)).needsConfirmation)
        assertEquals(calls, requests.count { it.url == "$eu/mcp" && it.bearer != null })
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
            .put("iss", eu).put("nonce", flow.nonce).put("iat", now)
        val tokenEndpoint = CorosTransport { request ->
            assertEquals("$eu/token", request.url)
            val token = idToken(claims)
            Reply(200, """{"id_token":"$token","access_token":"fixture-a","refresh_token":"fixture-r","expires_in":600}""")
        }
        val oauth = OAuth(tokenEndpoint, { now })
        val meta = Discovery(http).discover(eu)
        assertEquals(subject, oauth.exchange(meta, flow, "ok").subject)
        assertEquals(CorosIdentityStatus(true, true, CorosSubjectSource.ID_TOKEN), oauth.identity)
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
            CorosClient(store, broken, { now }).finish("${flow.redirect}?code=x&iss=$eu&state=${flow.state}")
        }.exceptionOrNull()
        assertEquals(CorosProblem.PROTOCOL, (failure as CorosFailure).problem)
        assertFalse(marker in failure.stackTraceToString())
        assertNull(store.row)
    }

    private fun field(form: String, name: String): String =
        URLDecoder.decode(form.split('&').single { it.substringBefore('=') == name }.substringAfter('='), "UTF-8")

    @Test fun exactResourceInBothTokenGrantsAndLoopbackInRegistration() = runBlocking {
        val flow = start()
        val registration = json(requests.single { it.url == "$eu/register" }.body!!)
        assertEquals(listOf(euCallback), registration.getJSONArray("redirect_uris").strings())
        assertFalse(registration.has("client_secret"))
        client().finish("$euCallback?state=${flow.state}&iss=$eu&code=ok")
        now += 121
        client().restore()
        assertTrue(requests.any { !it.probe && it.url == "$eu/.well-known/oauth-protected-resource/mcp" })
        val forms = requests.filter { it.url == "$eu/token" }.map { it.body!! }
        assertEquals(listOf("authorization_code", "refresh_token"), forms.map { field(it, "grant_type") })
        assertEquals(euCallback, field(forms.first(), "redirect_uri"))
        for (form in forms) {
            assertEquals("$eu/mcp", field(form, "resource"))
            assertFalse(form.contains("client_secret"))
        }
    }

    @Test fun requiredMetadataCannotBeMissingEmptyOrPlain() = runBlocking {
        for (key in listOf("code_challenge_methods_supported", "response_types_supported", "token_endpoint_auth_methods_supported")) {
            val original = server.remove(key)
            fails(CorosProblem.METADATA) { start() }
            server.put(key, org.json.JSONArray().put("plain"))
            fails(CorosProblem.METADATA) { start() }
            server.put(key, original)
        }
        assertTrue(requests.all { it.method == "GET" && it.bearer == null })
    }

    @Test fun bearerChallengeSelectsDocumentAndRegionWithoutCredentials() = runBlocking {
        val urls = mutableListOf<String>()
        val discovery = Discovery { req ->
            urls += req.url
            assertNull(req.bearer)
            assertEquals("GET", req.method)
            when (req.url) {
                "$GATEWAY/mcp" -> Reply(307, location = "$eu/mcp")
                "$eu/mcp" -> Reply(401, challenges = listOf("Basic realm=\"ignore\"",
                    """bEaReR realm="test, one", resource_metadata = "$eu/custom/resource"""".trim()))
                "$eu/custom/resource" -> Reply(200, """{"resource":"$eu/mcp","authorization_servers":["$eu"]}""")
                "$eu/.well-known/oauth-authorization-server" -> Reply(200, server.toString())
                else -> error("unexpected metadata fallback")
            }
        }
        assertEquals(eu, discovery.discover().issuer)
        assertEquals("$GATEWAY/mcp", urls.first())
        assertTrue("$eu/custom/resource" in urls)
    }

    @Test fun missingChallengeParameterFallsBackToBothWellKnownLocations() = runBlocking {
        val urls = mutableListOf<String>()
        val discovery = Discovery { req ->
            urls += req.url
            when (req.url) {
                "$eu/mcp" -> Reply(401, challenges = listOf("Bearer realm=\"COROS\""))
                "$eu/.well-known/oauth-protected-resource/mcp" -> Reply(404)
                "$eu/.well-known/oauth-protected-resource" -> Reply(200, """{"resource":"$eu/mcp","authorization_servers":["$eu"]}""")
                else -> http.send(req)
            }
        }
        assertEquals("$eu/mcp", discovery.discover(eu).resource)
        assertEquals(listOf("$eu/mcp", "$eu/.well-known/oauth-protected-resource/mcp",
            "$eu/.well-known/oauth-protected-resource"), urls.take(3))
    }

    @Test fun invalidChallengeCannotRedirectOrFallBack() = runBlocking {
        for (url in listOf("http://mcpeu.coros.com/test", "https://mcpeu.coros.com.invalid/test", "$us/test",
            "$eu@fixture.invalid/test", "$eu:444/test", "$eu/test#fragment", "/relative", "https://%", "")) {
            val discovery = Discovery { request ->
                assertEquals("$eu/mcp", request.url)
                Reply(401, challenges = listOf("Bearer resource_metadata=\"$url\""))
            }
            fails(CorosProblem.METADATA) { discovery.discover(eu) }
        }
        val redirect = Discovery { req ->
            when (req.url) {
                "$eu/mcp" -> Reply(401, challenges = listOf("Bearer resource_metadata=\"$eu/resource\""))
                "$eu/resource" -> Reply(302, location = "https://not-coros.invalid/metadata")
                else -> error("untrusted redirect followed")
            }
        }
        fails(CorosProblem.METADATA) { redirect.discover(eu) }
    }

    @Test fun protectedMetadataIsRequiredAndMustMatchRegion() = runBlocking {
        for (body in listOf("", "{}", """{"resource":"$eu/mcp"}""",
            """{"resource":"$eu/mcp","authorization_servers":[]}""",
            """{"resource":"$eu/mcp/","authorization_servers":["$eu"]}""",
            """{"resource":"$eu/mcp","authorization_servers":["$us"]}""",
            """{"resource":"$us/mcp","authorization_servers":["$eu"]}""")) {
            val discovery = Discovery { req ->
                if (req.url == "$eu/mcp") Reply(401) else if (body.isEmpty()) Reply(404) else Reply(200, body)
            }
            fails(CorosProblem.METADATA) { discovery.discover(eu) }
        }
    }

    @Test fun registrationUsesDeclaredEndpointBeforeFallbackAndCimdBeforeBoth() = runBlocking {
        start()
        assertEquals(listOf("$eu/register"), requests.filter { it.method == "POST" }.map { it.url })
        requests.clear()
        server.put("client_id_metadata_document_supported", true)
        val url = CorosClient(store, http, { now }, "https://fixture.invalid/doc.json").start(true)
        assertEquals("https://fixture.invalid/doc.json", field(url.substringAfter('?'), "client_id"))
        assertTrue(requests.all { it.method == "GET" })
    }

    @Test fun officialFallbackOnlyForTrustedIssuerWithNoDeclaredRegistration() = runBlocking {
        server.remove("registration_endpoint")
        var posts = 0
        val transport = CorosTransport { req ->
            if (req.url == "$eu/connect/register") {
                posts++
                val body = json(req.body!!)
                assertEquals("POST", req.method)
                assertEquals("none", body.string("token_endpoint_auth_method"))
                assertEquals(listOf(euCallback), body.getJSONArray("redirect_uris").strings())
                assertEquals(listOf("authorization_code", "refresh_token"), body.getJSONArray("grant_types").strings())
                assertFalse(body.has("client_secret"))
                Reply(201, """{"client_id":"public-test"}""")
            } else http.send(req)
        }
        val url = CorosClient(store, transport, { now }).start(true)
        assertEquals("public-test", field(url.substringAfter('?'), "client_id"))
        assertEquals("$eu/mcp", field(url.substringAfter('?'), "resource"))
        assertEquals("S256", field(url.substringAfter('?'), "code_challenge_method"))
        assertEquals(1, posts)
        val foreign = "https://not-coros.invalid"
        server.put("registration_endpoint", "$foreign/register")
        fails(CorosProblem.METADATA) { CorosClient(store, transport, { now }).start(true) }
        val untrusted = Metadata(foreign, "$foreign/login", "$foreign/token", null, null, false, "$foreign/mcp", ResponseIssuerSupport.ABSENT)
        fails(CorosProblem.METADATA) { OAuth(transport, { now }).start(untrusted, null) }
        assertEquals(1, posts)
    }

    @Test fun onlyConfirmedSubjectMayBindAndDiagnosticsContainFlagsOnly() = runBlocking {
        val instance = client()
        suspend fun authorize() {
            val pending = start()
            instance.finish("$euCallback?iss=$eu&state=${pending.state}&code=private-fixture")
        }
        server.remove("userinfo_endpoint")
        fails(CorosProblem.IDENTITY_UNCONFIRMED) { authorize() }
        assertEquals(CorosIdentityStatus(false, false), instance.identityStatus)
        assertNull(store.row)
        server.put("userinfo_endpoint", "$eu/owner")
        subject = " "
        fails(CorosProblem.IDENTITY_UNCONFIRMED) { authorize() }
        assertEquals(CorosIdentityStatus(false, true), instance.identityStatus)
        assertNull(store.row)
        subject = "synthetic-subject"
        authorize()
        assertEquals(CorosIdentityStatus(false, true, CorosSubjectSource.USER_INFO), instance.identityStatus)
        for (marker in listOf(subject, eu, "access-0", "renew-0", "private-fixture", euCallback)) {
            assertFalse(instance.identityStatus.toString().contains(marker))
        }
    }

    private val local = InetSocketAddress("127.0.0.1", 43123)
    private fun send(target: String, host: String = "127.0.0.1:43123", method: String = "GET") =
        raw("$method $target HTTP/1.1\r\nHost: $host\r\n\r\n")

    private fun raw(request: String) = Socket().apply {
        soTimeout = 2000
        connect(local, 1000)
        getOutputStream().write(request.encodeToByteArray())
    }

    private fun assertReleased() {
        ServerSocket().use { it.reuseAddress = true; it.bind(local) }
    }

    @Test fun realLoopbackIsListeningBeforeBrowserAndAcceptsOnlyOneCallback() = runBlocking {
        lateinit var socket: Socket
        val result = client().authorize(true) { url ->
            val params = url.substringAfter('?')
            assertEquals(euCallback, field(params, "redirect_uri"))
            assertEquals("$eu/mcp", field(params, "resource"))
            socket = send("/callback/eu?state=${field(params, "state")}&iss=$eu&code=synthetic-private-code")
        }
        val response = socket.use { it.getInputStream().bufferedReader().readText() }
        assertTrue(response.startsWith("HTTP/1.1 200"))
        assertFalse(response.contains("synthetic-private-code"))
        assertEquals(eu, result.issuer)
        assertNull(store.flow)
        assertTrue(runCatching { send("/callback/eu?code=again").close() }.isFailure)
        assertEquals(1, requests.count { it.url == "$eu/token" })
        assertReleased()
    }

    private suspend fun exerciseListener(
        expected: CorosProblem? = null,
        browser: suspend (String) -> Unit,
    ) {
        withTimeout(12_000) {
            val ready = CompletableDeferred<String>()
            val outcome = async {
                runCatching {
                    client().authorize(true) { url -> ready.complete(field(url.substringAfter('?'), "state")) }
                }
            }
            browser(ready.await())
            val result = outcome.await()
            if (expected == null) {
                assertEquals(eu, result.getOrThrow().issuer)
            } else {
                assertEquals(expected, (result.exceptionOrNull() as? CorosFailure)?.problem)
            }
        }
        assertNull(store.flow)
        assertEquals(if (expected == null) 1 else 0, requests.count { it.url == "$eu/token" })
        assertReleased()
    }

    private fun Socket.response(status: Int, state: String): String = use {
        val text = it.getInputStream().bufferedReader().readText()
        assertTrue(text.startsWith("HTTP/1.1 $status "))
        assertTrue("Cache-Control: no-store" in text)
        for (secret in listOf(state, "synthetic-private-code", eu, "/callback/eu?")) {
            assertFalse(secret in text)
        }
        text
    }

    private fun validTarget(state: String) = "/callback/eu?state=$state&iss=$eu&code=synthetic-private-code"

    private fun retryAfter(invalid: (String) -> Socket) = runBlocking {
        exerciseListener { state ->
            invalid(state).response(400, state)
            assertNotNull(store.flow)
            send(validTarget(state)).response(200, state)
        }
    }

    @Test fun wrongHostThenValidCallback() = retryAfter { send(validTarget(it), "other.invalid") }
    @Test fun wrongPathThenValidCallback() = retryAfter { send(validTarget(it).replace("/callback/eu?", "/callback/eu/?")) }
    @Test fun wrongStateThenValidCallback() = retryAfter { send(validTarget("wrong")) }
    @Test fun wrongIssuerThenValidCallback() = retryAfter { send(validTarget(it).replace(eu, us)) }
    @Test fun advertisedIssuerIsRequiredThenValidCallback() {
        server.put("authorization_response_iss_parameter_supported", true)
        retryAfter { send(validTarget(it).replace("&iss=$eu", "")) }
    }
    @Test fun wrongMethodThenValidCallback() = retryAfter { send(validTarget(it), method = "POST") }
    @Test fun malformedHttpThenValidCallback() = retryAfter {
        raw("GET ${validTarget(it)} HTTP/1.1\r\nHost: 127.0.0.1:43123\r\nnot-a-header\r\n\r\n")
    }

    @Test fun invalidErrorResponsesDoNotCancelAuthorization() = runBlocking {
        server.put("authorization_response_iss_parameter_supported", true)
        exerciseListener { state ->
            val denied = "/callback/eu?state=$state&iss=$eu&error=access_denied"
            for (invalid in listOf(denied.replace(state, "wrong"), denied.replace(eu, us),
                denied.replace("&iss=$eu", ""), "$denied&code=synthetic-private-code",
                "$denied&state=$state", denied.replace("access_denied", "unknown"))) {
                send(invalid).response(400, state)
            }
            send(validTarget(state)).response(200, state)
        }
    }

    @Test fun verifiedDenialClosesListenerAndClearsOnlyPendingAuthorization() = runBlocking {
        connect()
        val previous = store.row
        requests.clear()
        exerciseListener(CorosProblem.CONSENT_DENIED) { state ->
            send("/callback/eu?state=wrong&iss=$eu&error=access_denied").response(400, state)
            val text = send("/callback/eu?state=$state&iss=$eu&error=access_denied").response(200, state)
            assertTrue(text.contains("отменена"))
        }
        assertTrue(previous == store.row)
    }

    @Test fun invalidConnectionLimitEndsAuthorizationWithoutExchange() = runBlocking {
        exerciseListener(CorosProblem.CALLBACK_LIMIT) { state ->
            repeat(8) { send("/wrong").response(400, state) }
        }
    }

    @Test fun lastAvailableAttemptCanStillSucceed() = runBlocking {
        exerciseListener { state ->
            repeat(7) { send("/wrong").response(400, state) }
            send(validTarget(state)).response(200, state)
        }
    }

    @Test fun interruptedConnectionThenValidCallback() = runBlocking {
        exerciseListener { state ->
            raw("GET /callback/eu HTTP/1.1\r\n").close()
            send(validTarget(state)).response(200, state)
        }
    }

    @Test fun slowConnectionTimesOutThenValidCallback() = runBlocking {
        exerciseListener { state ->
            raw("GET /callback/eu HTTP/1.1\r\n").apply { soTimeout = 5_000 }.response(400, state)
            send(validTarget(state)).response(200, state)
        }
    }

    @Test fun occupiedPortNeverOpensBrowser() = runBlocking {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(local)
            fails(CorosProblem.LOOPBACK_UNAVAILABLE) { client().authorize(true) { fail("browser launched") } }
        }
        assertNull(store.flow)
        assertReleased()
    }

    @Test fun cancellationDuringReadClosesListenerAndClearsPendingRequest() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        val task = launch { client().authorize(true) { opened.complete(Unit) } }
        withTimeout(5000) { opened.await() }
        send("/wrong").response(400, "wrong-state")
        raw("GET /callback/eu HTTP/1.1\r\n").use { socket ->
            delay(100)
            task.cancelAndJoin()
            assertEquals(-1, socket.getInputStream().read())
        }
        assertNull(store.flow)
        assertFalse(requests.any { it.url == "$eu/token" })
        assertReleased()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun invalidAndSlowRequestsCannotExtendTheTenMinuteDeadline() = runTest {
        val pending = Pending(Client(eu, "test", "$eu/mcp"), "state", "verifier", "nonce", now + 600)
        val listener = async {
            fails(CorosProblem.CALLBACK_TIMEOUT) {
                CorosLoopback { now + testScheduler.currentTime / 1000 }.receive(pending) {}
            }
        }
        testScheduler.advanceTimeBy(598_000)
        val invalid = send("/wrong")
        testScheduler.advanceTimeBy(1_000)
        invalid.response(400, "private-state")
        raw("GET /callback/eu HTTP/1.1\r\n").use { peer ->
            listener.await()
            assertEquals(600_000L, testScheduler.currentTime)
            assertEquals(-1, peer.getInputStream().read())
        }
        assertReleased()
        fails(CorosProblem.CALLBACK) { pending.code("$euCallback?state=state&iss=$eu&code=ok", pending.expires) }
    }

    private fun idToken(claims: JSONObject): String {
        fun encode(value: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(value.encodeToByteArray())
        val header = encode("""{"alg":"RS256"}""")
        return "$header.${encode(claims.toString())}.fixture"
    }

    private fun claims() = JSONObject().put("iss", eu).put("aud", "fixture").put("azp", "fixture")
        .put("sub", subject).put("iat", now).put("exp", now + 300)

    @Test fun strictClaimsRequireNumericDatesAndPrintableAsciiSubject() = runBlocking {
        val pending = start()
        val meta = Discovery(http).discover(eu)
        var payload = claims().put("nonce", pending.nonce)
        val oauth = OAuth(CorosTransport {
            Reply(200, JSONObject().put("id_token", idToken(payload)).put("access_token", "fixture-a")
                .put("refresh_token", "fixture-r").put("expires_in", 120).toString())
        }, { now })
        suspend fun exchange() = oauth.exchange(meta, pending, "fixture")
        for (field in listOf("iat", "exp", "iss", "aud", "sub", "nonce")) {
            payload = claims().put("nonce", pending.nonce).also { it.remove(field) }
            assertTrue(runCatching { exchange() }.exceptionOrNull() is CorosFailure)
        }
        for ((field, bad) in listOf("iat" to now.toString(), "iat" to false, "iat" to (now + 61), "iat" to -1,
            "exp" to (now + 300).toString(), "exp" to now, "azp" to "wrong", "aud" to org.json.JSONArray().put(123),
            "sub" to " ", "sub" to "x".repeat(256), "sub" to "ü", "sub" to "a\nb", "sub" to 123)) {
            payload = claims().put("nonce", pending.nonce).put(field, bad)
            assertTrue(runCatching { exchange() }.exceptionOrNull() is CorosFailure)
        }
        payload = claims().put("nonce", pending.nonce).put("iat", now + 60).put("sub", "x".repeat(255))
        assertEquals(255, exchange().subject.length)
    }

    @Test fun refreshWithoutIdentityEndpointsKeepsOnlyTheOriginalGrantOwner() = runBlocking {
        val info = connect()
        val initial = Grant.read(json(store.row!!))
        server.remove("userinfo_endpoint")
        now += 121
        val instance = client()
        assertEquals(info.id, instance.restore()?.id)
        val saved = Grant.read(json(store.row!!))
        assertEquals(initial.subject, saved.subject)
        assertEquals(initial.client.json().toString(), saved.client.json().toString())
        assertEquals(initial.nonce, saved.nonce)
        assertNotEquals(initial.refresh, saved.refresh)
        assertFalse(store.authRequired)
        assertEquals(CorosIdentityStatus(false, false, CorosSubjectSource.EXISTING_GRANT), instance.identityStatus)
        now += 121
        assertEquals(info.id, client().restore()?.id)
        assertEquals(2, refreshes)
    }

    @Test fun rotatedIdTokenWithOrWithoutNonceMatchesOriginalRequestAcrossRestarts() = runBlocking {
        val info = connect()
        val nonce = checkNotNull(Grant.read(json(store.row!!)).nonce)
        userInfoOffline = true
        for (includeNonce in listOf(false, true)) {
            now += 121
            onRefresh = { pair ->
                val token = claims()
                if (includeNonce) token.put("nonce", nonce)
                pair.put("id_token", idToken(token))
            }
            val instance = client()
            assertEquals(info.id, instance.restore()?.id)
            assertEquals(CorosSubjectSource.ID_TOKEN, instance.identityStatus?.confirmedBy)
            assertEquals(nonce, Grant.read(json(store.row!!)).nonce)
        }
        assertEquals(2, refreshes)
    }

    @Test fun refreshRejectsWrongSubjectNonceOrIssuerBeforeMcp() = runBlocking {
        for ((key, value) in listOf("sub" to "another", "nonce" to "wrong", "iss" to us, "aud" to "other-client",
            "azp" to "other-client")) {
            connect(true)
            now += 121
            onRefresh = { it.put("id_token", idToken(claims().put(key, value))) }
            requests.clear()
            fails(CorosProblem.ACCOUNT_MISMATCH) { client().restore() }
            fails(CorosProblem.AUTH_REQUIRED) { client().restore() }
            assertTrue(store.authRequired)
            assertFalse(requests.any { it.bearer != null })
            assertEquals(1, requests.count { it.url == "$eu/token" })
        }
    }

    @Test fun missingBlankOrUnchangedRefreshTokenStopsProtocolAndCannotBeReplayed() = runBlocking {
        for (value in listOf(null, "", "same")) {
            connect(true)
            now += 121
            val previous = Grant.read(json(store.row!!))
            onRefresh = { it.put("refresh_token", if (value == "same") previous.refresh else value) }
            requests.clear()
            fails(CorosProblem.PROTOCOL) { client().restore() }
            assertTrue(store.authRequired)
            fails(CorosProblem.AUTH_REQUIRED) { client().restore() }
            assertEquals(1, requests.count { it.url == "$eu/token" })
            assertTrue(requests.none { it.bearer != null })
        }
    }

    @Test fun userInfoOutageAfterRotationPersistsBothTokensAndBlocksMcpUntilConfirmed() = runBlocking {
        val info = connect()
        now += 121
        requests.clear()
        userInfoOffline = true
        fails(CorosProblem.NETWORK) { client().restore() }
        val rotated = Grant.read(json(store.row!!))
        assertTrue(rotated.refresh == "renew-1" && rotated.access == "access-1" && rotated.needsConfirmation)
        fails(CorosProblem.NETWORK) { client().read(info.id, "queryDevices", JSONObject()) }
        assertFalse(requests.any { it.url == "$eu/mcp" && it.bearer != null })
        userInfoOffline = false
        val instance = client()
        assertEquals(info.id, instance.restore()?.id)
        assertEquals(CorosSubjectSource.USER_INFO, instance.identityStatus?.confirmedBy)
        assertEquals(1, refreshes)
        assertFalse(Grant.read(json(store.row!!)).needsConfirmation)
    }

    @Test fun interruptedRefreshPreservesPairAndBlocksReplayWhenDeliveryIsUncertain() = runBlocking {
        connect()
        now += 121
        val before = store.row
        var started = false
        val failedHttp = CorosTransport { req ->
            if (req.url == "$eu/token") throw CorosFailure(CorosProblem.NETWORK, bodyStarted = started)
            http.send(req)
        }
        fails(CorosProblem.NETWORK) { CorosClient(store, failedHttp, { now }).restore() }
        assertTrue(before == store.row)
        started = true
        fails(CorosProblem.NETWORK) { CorosClient(store, failedHttp, { now }).restore() }
        val interrupted = Grant.read(json(store.row!!))
        val original = Grant.read(json(before!!))
        assertTrue(interrupted.access == original.access && interrupted.refresh == original.refresh)
        assertTrue(interrupted.rotationPending)
        fails(CorosProblem.AUTH_REQUIRED) { client().restore() }
        assertEquals(0, refreshes)
    }

    @Test fun concurrentReadersRotateOnlyOnce() = runBlocking {
        val info = connect()
        now += 121
        listOf(async { client().restore() }, async { client().restore() }).awaitAll().forEach {
            assertEquals(info.id, it?.id)
        }
        assertEquals(1, refreshes)
    }

    @Test fun issuerAdvertisementControlsMissingIssAndDoesNotExposeSecrets() = runBlocking {
        val field = "authorization_response_iss_parameter_supported"
        for ((flag, expected) in listOf(null to ResponseIssuerSupport.ABSENT, false to ResponseIssuerSupport.DISABLED,
            true to ResponseIssuerSupport.SUPPORTED)) {
            if (flag == null) server.remove(field) else server.put(field, flag)
            val instance = client()
            instance.start(true)
            assertEquals(expected, instance.responseIssuerSupport)
            val pending = Pending.read(json(store.flow!!))
            val callback = "$euCallback?state=${pending.state}&code=synthetic-private"
            fails(CorosProblem.CALLBACK) { instance.finish("$callback&iss=$us") }
            if (flag == true) {
                fails(CorosProblem.CALLBACK) { client().finish(callback) }
                instance.finish("$callback&iss=$eu")
            } else {
                instance.finish(callback)
            }
            val diagnostics = "${instance.identityStatus} ${instance.responseIssuerSupport}"
            for (secret in listOf(eu, subject, pending.nonce, pending.verifier, pending.state, "access-0",
                "renew-0", "synthetic-private")) assertFalse(secret in diagnostics)
        }
        server.put(field, "false")
        fails(CorosProblem.METADATA) { start() }
    }

    @Test fun missingIssOnRegionalLoopbackOnlyAcceptsExactPendingRequest() = runBlocking {
        exerciseListener { state ->
            val params = "?code=synthetic-private-code&state=$state"
            for (path in listOf("/callback", "/callback/us", "/callback/global", "/callback/%65u")) {
                send(path + params).response(400, state)
            }
            send("/callback/eu$params&iss=").response(400, state)
            send("/callback/eu$params&iss=$us").response(400, state)
            send("/callback/eu?code=synthetic-private-code&state=wrong").response(400, state)
            send("/callback/eu$params").response(200, state)
        }
        val body = requests.single { it.url == "$eu/token" }.body!!
        assertEquals(euCallback, field(body, "redirect_uri"))
        assertEquals("$eu/mcp", field(body, "resource"))
        assertEquals(AccountRef("$eu/$subject"), store.selected)
    }

    @Test fun denialWithoutIssIsBoundToStateAndRegion() = runBlocking {
        exerciseListener(CorosProblem.CONSENT_DENIED) { state ->
            send("/callback/us?error=access_denied&state=$state").response(400, state)
            send("/callback/eu?error=access_denied&state=wrong").response(400, state)
            send("/callback/eu?error=access_denied&state=$state").response(200, state)
        }
    }

    @Test fun eachIssuerRegistersOneDistinctRedirectAndRejectsAllOthers() = runBlocking {
        val regions = mapOf(GATEWAY to "global", eu to "eu", us to "us", "https://mcpcn.coros.com" to "cn")
        for ((issuer, region) in regions) {
            val expected = "http://127.0.0.1:43123/callback/$region"
            val transport = CorosTransport { request ->
                assertEquals("$issuer/register", request.url)
                val uris = json(request.body!!).getJSONArray("redirect_uris")
                assertEquals(listOf(expected), uris.strings())
                Reply(201, JSONObject().put("client_id", "fixture").put("redirect_uris", uris).toString())
            }
            val meta = Metadata(issuer, "$issuer/login", "$issuer/token", "$issuer/register",
                null, false, "$issuer/mcp", ResponseIssuerSupport.ABSENT)
            val (pending, url) = OAuth(transport, { now }).start(meta, null)
            assertEquals(expected, field(url.substringAfter('?'), "redirect_uri"))
            val restored = Pending.read(json(pending.json().toString()))
            for (other in regions.values) {
                val callback = "$LOOPBACK/callback/$other?code=test&state=${pending.state}"
                if (region == other) assertEquals("test", restored.code(callback, now))
                else fails(CorosProblem.CALLBACK) { restored.code(callback, now) }
            }
        }
    }

    @Test fun ambiguousRegistrationAndSharedCimdCannotEnableIssuerOmission() = runBlocking {
        for (uris in listOf("null", "1", "[]", """["$LOOPBACK/callback/us"]""",
            """["$euCallback","$LOOPBACK/callback/us"]""")) {
            val bad = CorosTransport { req ->
                if (req.url == "$eu/register") Reply(201, """{"client_id":"test","redirect_uris":$uris}""")
                else http.send(req)
            }
            fails(CorosProblem.REGISTRATION) { CorosClient(store, bad, { now }).start(true) }
            assertNull(store.flow)
        }
        server.put("client_id_metadata_document_supported", true)
        val cimd = CorosClient(store, http, { now }, "https://fixture.invalid/doc.json")
        val params = cimd.start(true).substringAfter('?')
        assertEquals(euCallback, field(params, "redirect_uri"))
        val callback = "$euCallback?state=${field(params, "state")}&code=test"
        fails(CorosProblem.CALLBACK) { cimd.finish(callback) }
        assertEquals(eu, cimd.finish("$callback&iss=$eu").issuer)
    }

    @Test fun upgradeKeepsOldGrantUntilRegionalReauthorizationSucceeds() = runBlocking {
        val previous = connect()
        val grant = json(store.row!!)
        grant.getJSONObject("client").apply {
            put("redirect", "$LOOPBACK/callback")
            remove("regionalDcr")
        }
        store.row = grant.toString()
        requests.clear()
        now += 121
        assertEquals(previous.id, client().restore()!!.id)
        assertFalse(requests.any { it.url == "$eu/register" })
        val refreshed = store.row
        val flow = start()
        assertEquals(1, requests.count { it.url == "$eu/register" })
        val params = "?state=${flow.state}&code=test"
        fails(CorosProblem.CALLBACK) { client().finish("$LOOPBACK/callback$params&iss=$eu") }
        assertEquals(refreshed, store.row)
        assertEquals(previous.id, client().finish("$euCallback$params").id)
        fails(CorosProblem.CALLBACK) { client().finish("$euCallback$params") }
        start()
        assertEquals(1, requests.count { it.url == "$eu/register" })
    }
}
