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
internal const val LOOPBACK = "http://127.0.0.1:43123"
// RFC 9700 §4.5.2.2: bind the response to the issuer chosen before browser launch.
private val redirects = mapOf(
    GATEWAY to "$LOOPBACK/callback/global",
    "https://mcpeu.coros.com" to "$LOOPBACK/callback/eu",
    "https://mcpus.coros.com" to "$LOOPBACK/callback/us",
    "https://mcpcn.coros.com" to "$LOOPBACK/callback/cn",
)
private fun redirectFor(issuer: String) = redirects[issuer] ?: throw CorosFailure(CorosProblem.METADATA)
internal const val SCOPES = "openid offline_access mcp.tools"
private const val CLOCK_SKEW_SECONDS = 60L
private const val FORM = "application/x-www-form-urlencoded"

internal fun trustedIssuer(value: String): String {
    expect(value in redirects, CorosProblem.METADATA)
    return value
}

private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
private fun form(fields: Map<String, String>) = fields.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun randomValue() = base64(ByteArray(32).also { SecureRandom().nextBytes(it) })
internal fun challenge(verifier: String) = base64(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))

internal fun JSONArray.strings() = (0 until length()).map { getString(it) }

internal class Metadata(val issuer: String, val authorize: String, val token: String, val register: String?,
                        val userInfo: String?, val cimd: Boolean, val resource: String,
                        val issuerSupport: ResponseIssuerSupport) {
    val redirect get() = redirectFor(issuer)
}

internal class Client(val issuer: String, val id: String, val resource: String, val redirect: String? = redirectFor(issuer),
                      val regionalDcr: Boolean = false) {
    init { expect(resource == "${trustedIssuer(issuer)}/mcp", CorosProblem.METADATA) }
    fun check(meta: Metadata) = expect(meta.issuer == issuer && meta.resource == resource, CorosProblem.METADATA)
    fun json() = JSONObject().put("issuer", issuer).put("id", id).put("resource", resource).put("redirect", redirect)
        .put("regionalDcr", regionalDcr)
    companion object {
        fun read(row: JSONObject) = Client(trustedIssuer(row.string("issuer")), row.string("id"), row.string("resource"), row.opt("redirect") as? String,
            row.opt("regionalDcr") == true)
    }
}

internal class Pending(val client: Client, val state: String, val verifier: String, val nonce: String, val expires: Long,
                       private val allowMissingIss: Boolean = false) {
    val redirect = redirectFor(client.issuer)
    init { expect(client.redirect == redirect, CorosProblem.CALLBACK) }
    fun json() = JSONObject().put("client", client.json()).put("state", state).put("verifier", verifier)
        .put("nonce", nonce).put("expires", expires).put("allowMissingIss", allowMissingIss)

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
        expect(fields["state"] == state, CorosProblem.CALLBACK)
        val issuer = fields["iss"]
        expect(if (issuer == null) client.regionalDcr && allowMissingIss else issuer == client.issuer,
            CorosProblem.CALLBACK)
        if ("error" in fields) {
            expect(fields["error"] == "access_denied" && "code" !in fields, CorosProblem.CALLBACK)
            throw CorosFailure(CorosProblem.CONSENT_DENIED)
        }
        return fields["code"]?.takeIf { it.isNotBlank() } ?: throw CorosFailure(CorosProblem.CALLBACK)
    }

    companion object {
        fun read(row: JSONObject) = Pending(Client.read(row.getJSONObject("client")), row.string("state"),
            row.string("verifier"), row.string("nonce"), row.getLong("expires"), row.opt("allowMissingIss") == true)
    }
}

internal class Grant(val client: Client, val access: String, val refresh: String, val expires: Long,
                     val subject: String, val needsConfirmation: Boolean = false,
                     val nonce: String? = null, val rotationPending: Boolean = false) {
    fun json() = JSONObject().put("client", client.json()).put("access", access).put("refresh", refresh)
        .put("expires", expires).put("subject", subject).put("confirm", needsConfirmation)
        .put("nonce", nonce).put("rotating", rotationPending)
    companion object {
        fun read(row: JSONObject) = Grant(Client.read(row.getJSONObject("client")), row.string("access"),
            row.string("refresh"), row.getLong("expires"), row.string("subject"), row.optBoolean("confirm"),
            row.opt("nonce") as? String, row.optBoolean("rotating"))
    }
}

enum class CorosSubjectSource { UNCONFIRMED, ID_TOKEN, USER_INFO, EXISTING_GRANT }

data class CorosIdentityStatus(val idTokenReceived: Boolean, val userInfoAdvertised: Boolean,
                               val confirmedBy: CorosSubjectSource = CorosSubjectSource.UNCONFIRMED)

internal class OAuth(private val http: CorosTransport, private val now: () -> Long, private val document: String? = null) {
    @Volatile var identity: CorosIdentityStatus? = null
        private set

    private fun subject(value: Any?): String =
        (value as? String)?.takeIf { it.isNotBlank() && it.length <= 255 && it.all { char -> char.code in 32..126 } }
            ?: throw CorosFailure(CorosProblem.IDENTITY_UNCONFIRMED)

    suspend fun start(meta: Metadata, existing: Client?): Pair<Pending, String> {
        val client = when {
            meta.cimd && document != null -> register(meta)
            existing?.redirect == meta.redirect && existing.regionalDcr -> existing
            else -> register(meta)
        }
        client.check(meta)
        val pending = Pending(client, randomValue(), randomValue(), randomValue(), now() + 600,
            allowMissingIss = client.regionalDcr && meta.issuerSupport != ResponseIssuerSupport.SUPPORTED)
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
        // COROS login helper 32054cc1, register_client(). Never infer a route for another issuer.
        val issuer = trustedIssuer(meta.issuer)
        val register = endpoint(issuer, meta.register ?: "$issuer/connect/register")
        val body = JSONObject().put("client_name", "ARETE Research")
            .put("redirect_uris", JSONArray(listOf(meta.redirect)))
            .put("grant_types", JSONArray(listOf("authorization_code", "refresh_token")))
            .put("response_types", JSONArray(listOf("code"))).put("scope", SCOPES)
            .put("token_endpoint_auth_method", "none")
        val reply = http.send(Request(register, body.toString()))
        if (reply.status == 400) throw CorosFailure(CorosProblem.REGISTRATION)
        val result = json(reply.checked().body)
        expect(!result.has("client_secret") && result.optString("token_endpoint_auth_method", "none") == "none" &&
            (!result.has("redirect_uris") || result.optJSONArray("redirect_uris")?.strings() == listOf(meta.redirect)), CorosProblem.REGISTRATION)
        return Client(meta.issuer, result.string("client_id"), meta.resource, regionalDcr = true)
    }

    suspend fun exchange(meta: Metadata, pending: Pending, code: String): Grant {
        pending.client.check(meta)
        val fields = mapOf("grant_type" to "authorization_code", "redirect_uri" to pending.redirect,
            "code" to code, "code_verifier" to pending.verifier)
        return tokens(meta, pending.client, fields, pending.nonce, null)
    }

    suspend fun refresh(meta: Metadata, grant: Grant): Grant {
        grant.client.check(meta)
        expect(!grant.needsConfirmation && !grant.rotationPending, CorosProblem.AUTH_REQUIRED)
        return tokens(meta, grant.client, mapOf("grant_type" to "refresh_token", "refresh_token" to grant.refresh),
            grant.nonce, grant)
    }

    suspend fun confirm(meta: Metadata, grant: Grant): Grant {
        grant.client.check(meta)
        val url = meta.userInfo ?: throw CorosFailure(CorosProblem.IDENTITY_UNCONFIRMED)
        val subject = subject(json(http.send(Request(url, bearer = grant.access)).checked().body).opt("sub"))
        expect(subject == grant.subject, CorosProblem.ACCOUNT_MISMATCH)
        identity = CorosIdentityStatus(false, true, CorosSubjectSource.USER_INFO)
        return Grant(grant.client, grant.access, grant.refresh, grant.expires, subject, nonce = grant.nonce)
    }

    private suspend fun tokens(meta: Metadata, client: Client, fields: Map<String, String>, nonce: String?, old: Grant?): Grant {
        val response = http.send(Request(meta.token, form(fields + mapOf("client_id" to client.id, "resource" to meta.resource)), FORM))
        if (response.status == 400) throw CorosFailure(CorosProblem.AUTH_REQUIRED)
        val result = json(response.checked().body)
        val status = CorosIdentityStatus(result.has("id_token"), meta.userInfo != null)
        identity = status
        expect(result.optString("token_type", "Bearer").equals("Bearer", true))
        if (result.has("scope")) {
            expect("mcp.tools" in result.string("scope").split(' '), CorosProblem.PERMISSION)
        }
        val access = result.string("access_token")
        val refresh = result.string("refresh_token")
        expect(refresh != old?.refresh && refresh.all { it.code in 33..126 })
        val ttl = result.getLong("expires_in")
        expect(ttl in 1..31536000 && access.all { it.code in 33..126 })
        // A rotating refresh token can already be spent. Commit the new pair before a
        // separate UserInfo request, but keep it unusable by MCP until confirmed.
        if (old != null && !result.has("id_token") && meta.userInfo != null) {
            return Grant(client, access, refresh, now() + ttl, old.subject, needsConfirmation = true, nonce = nonce)
        }
        val (owner, source) = when {
            result.has("id_token") -> idTokenSubject(result.string("id_token"), client, nonce, old != null) to
                CorosSubjectSource.ID_TOKEN
            meta.userInfo != null -> {
                val user = json(http.send(Request(meta.userInfo, bearer = access)).checked().body)
                subject(user.opt("sub")) to CorosSubjectSource.USER_INFO
            }
            // Only a previously verified grant can carry identity across a refresh.
            old != null -> subject(old.subject) to CorosSubjectSource.EXISTING_GRANT
            else -> throw CorosFailure(CorosProblem.IDENTITY_UNCONFIRMED)
        }
        expect(old == null || owner == old.subject, CorosProblem.ACCOUNT_MISMATCH)
        identity = status.copy(confirmedBy = source)
        return Grant(client, access, refresh, now() + ttl, owner, nonce = nonce)
    }

    // Only tokens received directly from the pinned TLS token endpoint (OIDC Core §3.1.3.7 and §12.2).
    private fun idTokenSubject(token: String, client: Client, nonce: String?, refresh: Boolean): String {
        val parts = token.split('.')
        expect(parts.size == 3 && parts.all { it.isNotBlank() })
        fun decode(part: String): JSONObject = try {
            json(Base64.getUrlDecoder().decode(part).decodeToString(throwOnInvalidSequence = true))
        } catch (_: IllegalArgumentException) {
            throw CorosFailure(CorosProblem.PROTOCOL)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw CorosFailure(CorosProblem.PROTOCOL)
        }
        expect(decode(parts[0]).string("alg") in setOf("RS256", "ES256", "PS256"))
        val claims = decode(parts[1])
        val audience = claims.opt("aud")
        val soleAudience = if (audience is JSONArray && audience.length() == 1) audience.opt(0) else audience
        expect(claims.opt("iss") == client.issuer && soleAudience == client.id &&
            (!claims.has("azp") || claims.opt("azp") == client.id), CorosProblem.ACCOUNT_MISMATCH)
        if (!refresh || claims.has("nonce")) {
            expect(nonce != null && claims.opt("nonce") == nonce, CorosProblem.ACCOUNT_MISMATCH)
        }
        fun numericDate(name: String): Double = (claims.opt(name) as? Number)?.toDouble()?.takeIf { it.isFinite() }
            ?: throw CorosFailure(CorosProblem.PROTOCOL)
        val time = now()
        val expires = numericDate("exp")
        val issued = numericDate("iat")
        expect(expires > time && issued >= 0 && issued <= time + CLOCK_SKEW_SECONDS && issued < expires,
            CorosProblem.ACCOUNT_MISMATCH)
        return subject(claims.opt("sub"))
    }
}
