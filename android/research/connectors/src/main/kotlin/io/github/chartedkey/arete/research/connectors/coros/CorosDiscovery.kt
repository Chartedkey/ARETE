package io.github.chartedkey.arete.research.connectors.coros

import java.net.URI
import org.json.JSONObject

private fun metadata(valid: Boolean) = expect(valid, CorosProblem.METADATA)
private fun invalid(): Nothing = throw CorosFailure(CorosProblem.METADATA)

private fun uri(value: String): URI = try {
    URI(value)
} catch (_: java.net.URISyntaxException) {
    invalid()
}

private fun origin(url: URI) = trustedIssuer("https://${url.host}")

internal fun endpoint(issuer: String, url: String): String {
    val parsed = uri(url)
    metadata(url.startsWith("$issuer/") && parsed.rawFragment == null && parsed.rawQuery == null &&
        parsed.rawPath.matches(Regex("/[a-zA-Z0-9_./-]+")) && parsed.normalize() == parsed)
    return url
}

// Split authentication parameters only at unquoted commas. Ignore other auth schemes.
private fun resourceMetadata(challenges: List<String>): String? {
    var result: String? = null
    for (header in challenges) {
        var bearer = false
        var quoted = false
        var escaped = false
        var start = 0
        for (index in 0..header.length) {
            val char = header.getOrNull(index) ?: ','
            when {
                escaped -> escaped = false
                quoted && char == '\\' -> escaped = true
                char == '"' -> quoted = !quoted
                !quoted && char == ',' -> {
                    var part = header.substring(start, index).trim()
                    start = index + 1
                    val token = part.takeWhile { !it.isWhitespace() && it != '=' }
                    val rest = part.drop(token.length).trimStart()
                    if (!rest.startsWith('=')) {
                        bearer = token.equals("Bearer", true)
                        part = rest
                    }
                    if (!bearer || !part.substringBefore('=').trim().equals("resource_metadata", true)) continue
                    val value = part.substringAfter('=', "").trim()
                    metadata(result == null && value.isNotEmpty())
                    result = value.removeSurrounding("\"")
                }
            }
        }
        metadata(!quoted && !escaped)
    }
    return result
}

enum class ResponseIssuerSupport { SUPPORTED, ABSENT, DISABLED }

internal class Discovery(private val http: CorosTransport) {
    @Volatile var responseIssuerSupport: ResponseIssuerSupport? = null
        private set

    // Only the global gateway can select a region. Never forward a credential on a redirect.
    private fun checkedUrl(source: String, value: String): String {
        val target = origin(uri(value))
        metadata(source == GATEWAY || source == target)
        return endpoint(target, value)
    }

    private suspend fun fetch(url: String, probe: Boolean = false): Pair<String, Reply> {
        var next = url
        repeat(4) {
            val reply = http.send(Request(next, probe = probe))
            if (reply.status !in setOf(301, 302, 303, 307, 308)) return origin(uri(next)) to reply
            val location = uri(next).resolve(uri(reply.location ?: invalid()))
            next = checkedUrl(origin(uri(next)), location.toString())
            if (probe) metadata(location.rawPath == "/mcp")
        }
        invalid()
    }

    private suspend fun get(url: String, field: String): JSONObject? {
        val (source, reply) = fetch(url)
        if (reply.status == 404 || reply.status == 405) return null
        val row = json(reply.checked().body)
        val declared = row.opt(field) as? String ?: invalid()
        metadata(source == GATEWAY || source == origin(uri(declared)))
        return row
    }

    suspend fun discover(pinned: String? = null): Metadata {
        responseIssuerSupport = null
        val start = trustedIssuer(pinned ?: GATEWAY)
        val (route, probe) = fetch("$start/mcp", probe = true)
        val document = when (probe.status) {
            401 -> resourceMetadata(probe.challenges)
            in 200..299, 404, 405 -> null
            else -> {
                probe.checked()
                invalid()
            }
        }
        val protected = if (document != null) {
            get(checkedUrl(route, document), "resource")
        } else {
            get("$route/.well-known/oauth-protected-resource/mcp", "resource")
                ?: get("$route/.well-known/oauth-protected-resource", "resource")
        } ?: invalid()
        val resource = protected.opt("resource") as? String ?: invalid()
        val region = origin(uri(resource))
        metadata(resource == "$region/mcp" && (route == GATEWAY || route == region))
        val servers = protected.optJSONArray("authorization_servers")?.strings() ?: invalid()
        metadata(servers.isNotEmpty())
        servers.forEach(::trustedIssuer)
        val authority = when {
            region in servers -> region
            region == GATEWAY -> servers.first()
            else -> invalid()
        }
        val server = get("$authority/.well-known/oauth-authorization-server", "issuer")
            ?: get("$authority/.well-known/openid-configuration", "issuer") ?: invalid()
        val issuer = trustedIssuer(server.string("issuer"))
        metadata((pinned == null || issuer == pinned) && (authority == GATEWAY || issuer == authority) &&
            (region == GATEWAY || issuer == region))
        // Confirm resource + issuer at the selected regional endpoint, without further routing.
        if (issuer != start) return discover(issuer)
        metadata(resource == "$issuer/mcp" && issuer in servers)

        // RFC 9207 §3. Pin the advertised requirement for this authorization.
        val support = when (server.opt("authorization_response_iss_parameter_supported")) {
            true -> ResponseIssuerSupport.SUPPORTED
            false -> ResponseIssuerSupport.DISABLED
            null -> ResponseIssuerSupport.ABSENT
            else -> invalid()
        }
        responseIssuerSupport = support
        fun supports(field: String, value: String) {
            val values = server.optJSONArray(field) ?: invalid()
            metadata(value in values.strings())
        }
        supports("response_types_supported", "code")
        supports("code_challenge_methods_supported", "S256")
        supports("token_endpoint_auth_methods_supported", "none")
        if (server.has("grant_types_supported")) {
            supports("grant_types_supported", "authorization_code")
            supports("grant_types_supported", "refresh_token")
        }
        if (server.has("scopes_supported")) SCOPES.split(' ').forEach { supports("scopes_supported", it) }
        fun optional(field: String) = if (server.has(field)) endpoint(issuer, server.string(field)) else null
        return Metadata(issuer, endpoint(issuer, server.string("authorization_endpoint")),
            endpoint(issuer, server.string("token_endpoint")), optional("registration_endpoint"),
            optional("userinfo_endpoint"), server.optBoolean("client_id_metadata_document_supported"), resource, support)
    }
}
