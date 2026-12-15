package io.github.chartedkey.arete.research.connectors.coros

import io.github.chartedkey.arete.research.core.ProviderId
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

val COROS = ProviderId("coros")
internal const val GATEWAY = "https://mcp.coros.com"
private val issuers = setOf(GATEWAY, "https://mcpeu.coros.com", "https://mcpus.coros.com", "https://mcpcn.coros.com")
private const val SCOPES = "openid offline_access mcp.tools"
private const val CALLBACK = "io.github.chartedkey.arete.research:/coros/"
private const val FORM = "application/x-www-form-urlencoded"

internal fun trustedIssuer(value: String): String {
    expect(value in issuers, CorosProblem.METADATA)
    return value
}

private fun endpoint(issuer: String, url: String): String {
    val uri = URI(url)
    expect(url.startsWith("$issuer/") && uri.rawFragment == null && uri.rawQuery == null &&
        uri.rawPath.matches(Regex("/[a-zA-Z0-9_./-]+")) && uri.normalize() == uri, CorosProblem.METADATA)
    return url
}

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
private fun form(fields: Map<String, String>) = fields.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun randomValue() = base64(ByteArray(32).also { SecureRandom().nextBytes(it) })
internal fun challenge(verifier: String) = base64(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))

internal fun JSONArray.strings() = (0 until length()).map { getString(it) }

internal class Metadata(val issuer: String, val authorize: String, val token: String, val register: String?,
                        val userInfo: String?, val cimd: Boolean, val resource: String) {
    val redirect = CALLBACK + URI(issuer).host
}

internal class Discovery(private val http: CorosTransport) {
    // Redirects are allowed only for unauthenticated metadata, on the documented COROS hosts.
    private suspend fun get(url: String): JSONObject? {
        var next = url
        repeat(4) {
            val reply = http.send(Request(next))
            when (reply.status) {
                404, 405 -> return null
                301, 302, 303, 307, 308 -> {
                    val location = URI(next).resolve(reply.location ?: throw CorosFailure(CorosProblem.METADATA))
                    val origin = trustedIssuer("https://${location.host}")
                    next = endpoint(origin, location.toString())
                    expect(location.path.startsWith("/.well-known/"), CorosProblem.METADATA)
                }
                else -> return json(reply.checked().body)
            }
        }
        throw CorosFailure(CorosProblem.METADATA)
    }

    suspend fun discover(pinned: String? = null): Metadata {
        val start = trustedIssuer(pinned ?: GATEWAY)
        val protected = get("$start/.well-known/oauth-protected-resource/mcp")
            ?: get("$start/.well-known/oauth-protected-resource")
        val resource = protected?.string("resource")
        if (resource != null) expect(resource in issuers.map { "$it/mcp" }, CorosProblem.METADATA)
        val servers = protected?.optJSONArray("authorization_servers")?.strings().orEmpty()
        servers.forEach(::trustedIssuer)
        val origin = pinned ?: servers.firstOrNull() ?: start
        val server = get("$origin/.well-known/oauth-authorization-server")
            ?: get("$origin/.well-known/openid-configuration") ?: throw CorosFailure(CorosProblem.METADATA)
        val issuer = trustedIssuer(server.string("issuer"))
        expect((pinned == null || pinned == issuer) && (origin == GATEWAY || issuer == origin) &&
            (servers.isEmpty() || issuer in servers || GATEWAY in servers) &&
            (resource == null || resource == "$issuer/mcp" || resource == "$GATEWAY/mcp"), CorosProblem.METADATA)
        // Gateway discovery selects a region. Confirm its own resource before issuing credentials.
        if (issuer != start) return discover(issuer)
        expect(resource == null || resource == "$issuer/mcp", CorosProblem.METADATA)
        fun supports(field: String, value: String) {
            server.optJSONArray(field)?.let { expect(value in it.strings(), CorosProblem.METADATA) }
        }
        supports("response_types_supported", "code")
        supports("grant_types_supported", "authorization_code")
        supports("grant_types_supported", "refresh_token")
        supports("code_challenge_methods_supported", "S256")
        supports("token_endpoint_auth_methods_supported", "none")
        SCOPES.split(' ').forEach { supports("scopes_supported", it) }
        fun optional(field: String) = if (server.has(field)) endpoint(issuer, server.string(field)) else null
        return Metadata(issuer, endpoint(issuer, server.string("authorization_endpoint")),
            endpoint(issuer, server.string("token_endpoint")), optional("registration_endpoint"),
            optional("userinfo_endpoint"), server.optBoolean("client_id_metadata_document_supported"),
            resource ?: "$issuer/mcp")
    }
}

internal class Client(val issuer: String, val id: String, val resource: String) {
    init { expect(resource == "${trustedIssuer(issuer)}/mcp", CorosProblem.METADATA) }
    fun check(meta: Metadata) = expect(meta.issuer == issuer && meta.resource == resource, CorosProblem.METADATA)
    fun json() = JSONObject().put("issuer", issuer).put("id", id).put("resource", resource)
    companion object {
        fun read(row: JSONObject) = Client(trustedIssuer(row.string("issuer")), row.string("id"), row.string("resource"))
    }
}

internal class Pending(val client: Client, val state: String, val verifier: String, val nonce: String, val expires: Long) {
    val redirect = CALLBACK + URI(client.issuer).host
    fun json() = JSONObject().put("client", client.json()).put("state", state).put("verifier", verifier)
        .put("nonce", nonce).put("expires", expires)

    fun code(callback: String, now: Long): String {
        val uri = try { URI(callback) } catch (_: java.net.URISyntaxException) {
            throw CorosFailure(CorosProblem.CALLBACK)
        }
        expect(now < expires && uri.rawFragment == null && callback.substringBefore('?') == redirect, CorosProblem.CALLBACK)
        val fields = mutableMapOf<String, String>()
        for (item in uri.rawQuery.orEmpty().split('&')) {
            val key = URLDecoder.decode(item.substringBefore('='), "UTF-8")
            expect('=' in item && key !in fields, CorosProblem.CALLBACK)
            fields[key] = URLDecoder.decode(item.substringAfter('='), "UTF-8")
        }
        expect(fields["state"] == state && (fields["iss"] ?: client.issuer) == client.issuer, CorosProblem.CALLBACK)
        if ("error" in fields) throw CorosFailure(CorosProblem.CONSENT_DENIED)
        return fields["code"]?.takeIf { it.isNotBlank() } ?: throw CorosFailure(CorosProblem.CALLBACK)
    }

    companion object {
        fun read(row: JSONObject) = Pending(Client.read(row.getJSONObject("client")), row.string("state"),
            row.string("verifier"), row.string("nonce"), row.getLong("expires"))
    }
}

internal class Grant(val client: Client, val access: String, val refresh: String, val expires: Long,
                     val subject: String, val needsConfirmation: Boolean = false) {
    fun json() = JSONObject().put("client", client.json()).put("access", access).put("refresh", refresh)
        .put("expires", expires).put("subject", subject).put("confirm", needsConfirmation)
    companion object {
        fun read(row: JSONObject) = Grant(Client.read(row.getJSONObject("client")), row.string("access"),
            row.string("refresh"), row.getLong("expires"), row.string("subject"), row.optBoolean("confirm"))
    }
}

internal class OAuth(private val http: CorosTransport, private val now: () -> Long, private val document: String? = null) {
    suspend fun start(meta: Metadata, existing: Client?): Pair<Pending, String> {
        val client = existing ?: register(meta)
        client.check(meta)
        val pending = Pending(client, randomValue(), randomValue(), randomValue(), now() + 600)
        val query = form(mapOf("response_type" to "code", "client_id" to client.id, "redirect_uri" to meta.redirect,
            "scope" to SCOPES, "resource" to meta.resource, "code_challenge" to challenge(pending.verifier),
            "code_challenge_method" to "S256", "state" to pending.state, "nonce" to pending.nonce))
        return pending to "${meta.authorize}?$query"
    }

    private suspend fun register(meta: Metadata): Client {
        // A CIMD URL requires a published client document. Never send a placeholder client ID.
        if (meta.cimd && document != null) {
            val uri = URI(document)
            expect(uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
                uri.path.length > 1 && uri.rawFragment == null && uri.rawQuery == null, CorosProblem.REGISTRATION)
            return Client(meta.issuer, document, meta.resource)
        }
        val register = meta.register ?: throw CorosFailure(CorosProblem.REGISTRATION)
        val body = JSONObject().put("client_name", "ARETE Research")
            .put("redirect_uris", JSONArray(listOf(meta.redirect)))
            .put("grant_types", JSONArray(listOf("authorization_code", "refresh_token")))
            .put("response_types", JSONArray(listOf("code"))).put("scope", SCOPES)
            .put("token_endpoint_auth_method", "none")
        val reply = http.send(Request(register, body.toString()))
        if (reply.status == 400) throw CorosFailure(CorosProblem.REGISTRATION)
        val result = json(reply.checked().body)
        expect(!result.has("client_secret") && result.optString("token_endpoint_auth_method", "none") == "none" &&
            result.optJSONArray("redirect_uris")?.strings()?.let { it == listOf(meta.redirect) } != false, CorosProblem.REGISTRATION)
        return Client(meta.issuer, result.string("client_id"), meta.resource)
    }

    suspend fun exchange(meta: Metadata, pending: Pending, code: String): Grant {
        pending.client.check(meta)
        val fields = mapOf("grant_type" to "authorization_code", "redirect_uri" to pending.redirect,
            "code" to code, "code_verifier" to pending.verifier)
        return tokens(meta, pending.client, fields, pending.nonce, null)
    }

    suspend fun refresh(meta: Metadata, grant: Grant): Grant {
        grant.client.check(meta)
        return tokens(meta, grant.client, mapOf("grant_type" to "refresh_token", "refresh_token" to grant.refresh), null, grant)
    }

    suspend fun confirm(meta: Metadata, grant: Grant): Grant {
        grant.client.check(meta)
        val url = meta.userInfo ?: throw CorosFailure(CorosProblem.ACCOUNT_MISMATCH)
        val subject = json(http.send(Request(url, bearer = grant.access)).checked().body).string("sub")
        expect(subject == grant.subject, CorosProblem.ACCOUNT_MISMATCH)
        return Grant(grant.client, grant.access, grant.refresh, grant.expires, subject)
    }

    private suspend fun tokens(meta: Metadata, client: Client, fields: Map<String, String>, nonce: String?, old: Grant?): Grant {
        val response = http.send(Request(meta.token, form(fields + ("client_id" to client.id)), FORM))
        if (response.status == 400) throw CorosFailure(CorosProblem.AUTH_REQUIRED)
        val result = json(response.checked().body)
        expect(result.optString("token_type", "Bearer").equals("Bearer", true))
        if (result.has("scope")) {
            expect("mcp.tools" in result.string("scope").split(' '), CorosProblem.PERMISSION)
        }
        val access = result.string("access_token")
        val refresh = if (result.has("refresh_token")) result.string("refresh_token")
            else old?.refresh ?: throw CorosFailure(CorosProblem.AUTH_REQUIRED)
        val ttl = result.getLong("expires_in")
        expect(ttl in 1..31536000 && access.all { it.code in 33..126 })
        // A rotating refresh token can already be spent. Commit the new pair before a
        // separate UserInfo request, but keep it unusable by MCP until confirmed.
        if (old != null && !result.has("id_token") && meta.userInfo != null) {
            return Grant(client, access, refresh, now() + ttl, old.subject, needsConfirmation = true)
        }
        // Only ID tokens received directly from this issuer's TLS token endpoint (OIDC Code Flow §3.1.3.7).
        val subject = when {
            result.has("id_token") -> {
                val parts = result.string("id_token").split('.')
                expect(parts.size == 3 && parts.last().isNotBlank())
                val header = json(Base64.getUrlDecoder().decode(parts[0]).decodeToString())
                expect(header.string("alg") in setOf("RS256", "ES256", "PS256"))
                val claims = json(Base64.getUrlDecoder().decode(parts[1]).decodeToString())
                val audience = claims.optJSONArray("aud")?.strings() ?: listOf(claims.string("aud"))
                expect(claims.string("iss") == meta.issuer && audience == listOf(client.id) &&
                    (!claims.has("azp") || claims.string("azp") == client.id) && claims.getLong("exp") > now() &&
                    (nonce == null || claims.optString("nonce") == nonce), CorosProblem.ACCOUNT_MISMATCH)
                claims.string("sub")
            }
            meta.userInfo != null -> json(http.send(Request(meta.userInfo, bearer = access)).checked().body).string("sub")
            old != null -> old.subject // Refresh is bound to the previously verified OIDC grant.
            else -> throw CorosFailure(CorosProblem.ACCOUNT_MISMATCH)
        }
        expect(old == null || subject == old.subject, CorosProblem.ACCOUNT_MISMATCH)
        return Grant(client, access, refresh, now() + ttl, subject)
    }
}
