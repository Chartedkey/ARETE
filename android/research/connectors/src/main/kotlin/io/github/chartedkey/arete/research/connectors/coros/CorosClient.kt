package io.github.chartedkey.arete.research.connectors.coros

import io.github.chartedkey.arete.research.core.AccountRef
import io.github.chartedkey.arete.research.core.ConnectionId
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Implemented by the Android encrypted store. A grant and its Room connection change together. */
interface CorosStore {
    /** All clients sharing this grant must serialize refresh, confirmation and account changes. */
    val authorizationLock: Mutex
    suspend fun pending(): String?
    suspend fun savePending(encoded: String?)
    suspend fun active(): String?
    suspend fun owner(issuer: String, subject: String): AccountRef
    suspend fun bind(owner: AccountRef, grant: String): ConnectionId
    suspend fun verify(owner: AccountRef): ConnectionId
    suspend fun devices(connection: ConnectionId, models: List<String?>)
    suspend fun requireAuthorization()
    suspend fun disconnect()
}

/** Null means the device list could not be interpreted. Only an explicit empty list clears a snapshot. */
class CorosConnection(val id: ConnectionId, val issuer: String, val tools: Set<String>, val models: List<String?>?)

class CorosClient internal constructor(
    private val store: CorosStore, private val http: CorosTransport, private val now: () -> Long, document: String? = null,
) : CorosReader {
    constructor(store: CorosStore, document: String? = null) : this(store, CorosHttps, { Instant.now().epochSecond }, document)

    private val discovery = Discovery(http)
    private val oauth = OAuth(http, now, document)
    @Volatile var lastMcpFailure: CorosMcpFailure? = null
        private set
    val responseIssuerSupport: ResponseIssuerSupport? get() = discovery.responseIssuerSupport
    val identityStatus: CorosIdentityStatus? get() = oauth.identity

    // Keep parsing off the main thread. Parser errors can include server data or a
    // callback URI, so only expose our finite error categories to callers.
    private suspend fun <T> serialized(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        store.authorizationLock.withLock {
            lastMcpFailure = null
            try {
                block()
            } catch (_: org.json.JSONException) {
                throw CorosFailure(CorosProblem.PROTOCOL)
            } catch (_: java.net.URISyntaxException) {
                throw CorosFailure(CorosProblem.METADATA)
            } catch (_: IllegalArgumentException) {
                throw CorosFailure(CorosProblem.PROTOCOL)
            }
        }
    }

    private suspend fun Grant.owner() = store.owner(client.issuer, subject)
    private suspend fun stored() = store.active()?.let { Grant.read(json(it)) }

    suspend fun authorize(switchAccount: Boolean, browse: suspend (String) -> Unit): CorosConnection = serialized {
        try {
            val (pending, url) = begin(switchAccount)
            val callback = CorosLoopback(now).receive(pending) { browse(url) }
            complete(callback)
        } finally {
            withContext(NonCancellable) { store.savePending(null) }
        }
    }

    internal suspend fun start(switchAccount: Boolean): String = serialized { begin(switchAccount).second }

    private suspend fun begin(switchAccount: Boolean): Pair<Pending, String> {
        val current = stored()
        val expected = current?.takeUnless { switchAccount }
        val meta = discovery.discover(expected?.client?.issuer)
        val previous = current?.client?.takeIf { it.issuer == meta.issuer && it.resource == meta.resource }
        val (pending, url) = oauth.start(meta, previous)
        val row = pending.json().put("expected", expected?.owner()?.value)
        store.savePending(row.toString())
        return pending to url
    }

    internal suspend fun finish(callback: String): CorosConnection = serialized { complete(callback) }

    private suspend fun complete(callback: String): CorosConnection {
        val row = store.pending()?.let(::json) ?: throw CorosFailure(CorosProblem.CALLBACK)
        val pending = Pending.read(row)
        val code = try {
            pending.code(callback, now())
        } catch (failure: CorosFailure) {
            if (failure.problem == CorosProblem.CONSENT_DENIED) store.savePending(null)
            throw failure
        }
        val meta = discovery.discover(pending.client.issuer)
        store.savePending(null)
        val grant = oauth.exchange(meta, pending, code)
        val owner = grant.owner()
        if (row.has("expected")) {
            expect(owner.value == row.string("expected"), CorosProblem.ACCOUNT_MISMATCH)
            store.verify(owner)
        }
        val id = store.bind(owner, grant.json().toString())
        return inspect(id)
    }

    suspend fun restore(): CorosConnection? = serialized {
        val grant = stored() ?: return@serialized null
        inspect(store.verify(grant.owner()))
    }

    private suspend fun inspect(id: ConnectionId) = withAccess(id) { mcp, issuer, tools ->
        val devices = mcp.devices()
        if (devices.models != null) {
            store.devices(id, devices.models)
        } else {
            lastMcpFailure = mcp.failure(CorosProblem.PROTOCOL).copy(deviceFormat = devices.format)
        }
        CorosConnection(id, issuer, tools, devices.models)
    }

    override suspend fun read(connection: ConnectionId, tool: String, arguments: JSONObject): JSONObject = serialized {
        expect(tool in readable, CorosProblem.TOOL_UNAVAILABLE)
        withAccess(connection) { mcp, _, _ -> mcp.call(tool, arguments) }
    }

    private suspend fun rotate(grant: Grant): Grant {
        val meta = discovery.discover(grant.client.issuer)
        grant.client.check(meta)
        // Reserve the token durably before sending it. If the process dies after the
        // server rotates it, a restart must never replay the old refresh request.
        persist(grant, rotating = true)
        val renewed = try {
            oauth.refresh(meta, grant)
        } catch (failure: CorosFailure) {
            if ((failure.problem == CorosProblem.NETWORK && !failure.bodyStarted) ||
                failure.problem == CorosProblem.RATE_LIMIT) {
                persist(grant)
            } else {
                withContext(NonCancellable) { store.requireAuthorization() }
            }
            throw failure
        }
        persist(renewed)
        return if (renewed.needsConfirmation) persist(oauth.confirm(meta, renewed)) else renewed
    }

    private suspend fun persist(renewed: Grant, rotating: Boolean = false): Grant {
        withContext(NonCancellable) {
            val owner = renewed.owner()
            store.verify(owner)
            store.bind(owner, renewed.json().put("rotating", rotating).toString())
        }
        return renewed
    }

    private suspend fun <T> withAccess(id: ConnectionId, read: suspend (Mcp, String, Set<String>) -> T): T {
        var grant = stored() ?: throw CorosFailure(CorosProblem.AUTH_REQUIRED)
        expect(store.verify(grant.owner()) == id, CorosProblem.ACCOUNT_MISMATCH)
        var refreshed = false
        try {
            expect(!grant.rotationPending, CorosProblem.AUTH_REQUIRED)
            if (grant.needsConfirmation) {
                grant = persist(oauth.confirm(discovery.discover(grant.client.issuer), grant))
            }
            if (grant.expires <= now() + 60) {
                grant = rotate(grant)
                refreshed = true
            }
            while (true) {
                val mcp = Mcp(http, grant)
                try {
                    return read(mcp, grant.client.issuer, mcp.discover())
                } catch (failure: CorosFailure) {
                    if (failure.problem != CorosProblem.AUTH_REQUIRED || refreshed) {
                        lastMcpFailure = mcp.failure(failure.problem)
                        throw failure
                    }
                } catch (_: org.json.JSONException) {
                    lastMcpFailure = mcp.failure(CorosProblem.PROTOCOL)
                    throw CorosFailure(CorosProblem.PROTOCOL)
                } finally {
                    mcp.close()
                }
                grant = rotate(grant)
                refreshed = true
            }
        } catch (failure: CorosFailure) {
            if (failure.problem in setOf(CorosProblem.AUTH_REQUIRED, CorosProblem.ACCOUNT_MISMATCH,
                    CorosProblem.IDENTITY_UNCONFIRMED)) {
                store.requireAuthorization()
            }
            throw failure
        }
    }

    suspend fun disconnect() = serialized { store.disconnect() }
}
