package com.whiteboard2.server.oauth

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/** Sees the notes, problems and PDFs. */
const val SCOPE_READ = "wb:read"

/** Adds notebooks, notes, problems, marks and PDFs. The name is older than all but the last. */
const val SCOPE_WRITE = "wb:sources"

@Serializable
data class ProtectedResourceMetadata(
    val resource: String,
    @SerialName("authorization_servers")
    val authorizationServers: List<String>,
    @SerialName("scopes_supported")
    val scopesSupported: List<String> = listOf(SCOPE_READ, SCOPE_WRITE),
    @SerialName("bearer_methods_supported")
    val bearerMethodsSupported: List<String> = listOf("header"),
)

@Serializable
data class AuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint")
    val authorizationEndpoint: String,
    @SerialName("token_endpoint")
    val tokenEndpoint: String,
    @SerialName("registration_endpoint")
    val registrationEndpoint: String,
    @SerialName("response_types_supported")
    val responseTypesSupported: List<String> = listOf("code"),
    @SerialName("grant_types_supported")
    val grantTypesSupported: List<String> = listOf("authorization_code", "refresh_token"),
    @SerialName("code_challenge_methods_supported")
    val codeChallengeMethodsSupported: List<String> = listOf("S256"),
    @SerialName("token_endpoint_auth_methods_supported")
    val tokenEndpointAuthMethodsSupported: List<String> = listOf("none", "client_secret_post", "client_secret_basic"),
    @SerialName("scopes_supported")
    val scopesSupported: List<String> = listOf(SCOPE_READ, SCOPE_WRITE),
    @SerialName("client_id_metadata_document_supported")
    val clientIdMetadataDocumentSupported: Boolean = true,
)

@Serializable
data class ClientRegistrationRequest(
    @SerialName("client_name")
    val clientName: String = "MCP Client",
    @SerialName("redirect_uris")
    val redirectUris: List<String>,
    @SerialName("grant_types")
    val grantTypes: List<String> = listOf("authorization_code", "refresh_token"),
    @SerialName("response_types")
    val responseTypes: List<String> = listOf("code"),
    @SerialName("token_endpoint_auth_method")
    val tokenEndpointAuthMethod: String = "none",
)

@Serializable
data class ClientRegistrationResponse(
    @SerialName("client_id")
    val clientId: String,
    @SerialName("client_secret")
    val clientSecret: String? = null,
    @SerialName("client_name")
    val clientName: String,
    @SerialName("redirect_uris")
    val redirectUris: List<String>,
    @SerialName("grant_types")
    val grantTypes: List<String>,
    @SerialName("response_types")
    val responseTypes: List<String>,
    @SerialName("token_endpoint_auth_method")
    val tokenEndpointAuthMethod: String,
)

@Serializable
data class TokenResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("token_type")
    val tokenType: String = "Bearer",
    @SerialName("expires_in")
    val expiresIn: Long,
    @SerialName("refresh_token")
    val refreshToken: String,
    val scope: String,
)

@Serializable
data class OAuthErrorBody(
    val error: String,
    @SerialName("error_description")
    val errorDescription: String,
)

@Serializable
private data class AccessTokenClaims(
    val sub: String,
    val cid: String,
    val aud: String,
    val scp: String,
    val exp: Long,
    val jti: String,
    val tid: String = "",
    val vid: String = "",
)

@Serializable
private data class MediaTokenClaims(
    val path: String,
    val ct: String,
    val fn: String,
    val exp: Long,
)

data class McpPrincipal(
    val subject: String,
    val clientId: String,
    val scopes: Set<String>,
    val tenantId: String,
    val vaultId: String,
)

data class AuthorizedOwnerSession(
    val subject: String,
    val tenantId: String,
    val vaultId: String,
)

fun interface PrincipalVaultResolver {
    fun resolve(subject: String, clientId: String): Pair<String, String>
}

interface McpAuthenticator {
    suspend fun authenticateMcp(call: ApplicationCall): McpPrincipal?
    fun signMediaUrl(file: File, contentType: String, filename: String, ttlSeconds: Long = 600L): String
}

class OAuth2Server(
    dataDir: File,
    publicOrigin: String,
    private val adminPassword: String,
    private val mcpPat: String,
    hmacSecret: String,
    private val defaultTenantId: String = com.whiteboard2.server.sync.ServerConfig.DEFAULT_TENANT_ID,
    private val defaultVaultId: String = com.whiteboard2.server.sync.ServerConfig.DEFAULT_VAULT_ID,
    private val principalVaultResolver: PrincipalVaultResolver? = null,
    private val authorizeSessionAuthenticator: (suspend (ApplicationCall) -> AuthorizedOwnerSession?)? = null,
    private val authenticateMcpOverride: (suspend (ApplicationCall) -> McpPrincipal?)? = null,
    private val httpClient: HttpClient = HttpClient(CIO),
) : McpAuthenticator, AutoCloseable {
    val origin: String = publicOrigin.trimEnd('/')
    val mcpResourceUrl: String = "$origin/mcp"
    private val log = LoggerFactory.getLogger(OAuth2Server::class.java)
    private val allowedMediaRoot: File = dataDir.canonicalFile
    private val secretKeyBytes: ByteArray = hmacSecret.toByteArray(StandardCharsets.UTF_8)
    private val rng = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val urlB64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:${File(dataDir, "oauth.sqlite").absolutePath}").also { c ->
        c.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS oauth_clients (
                    client_id TEXT PRIMARY KEY,
                    client_name TEXT NOT NULL,
                    redirect_uris_json TEXT NOT NULL,
                    client_secret_hash TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            val clientCols = st.executeQuery("PRAGMA table_info(oauth_clients)").use { rs ->
                buildSet { while (rs.next()) add(rs.getString("name")) }
            }
            if ("client_secret_hash" !in clientCols) {
                st.execute("ALTER TABLE oauth_clients ADD COLUMN client_secret_hash TEXT NOT NULL DEFAULT ''")
            }
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS oauth_codes (
                    code TEXT PRIMARY KEY,
                    client_id TEXT NOT NULL,
                    redirect_uri TEXT NOT NULL,
                    code_challenge TEXT NOT NULL,
                    resource TEXT NOT NULL,
                    scope TEXT NOT NULL,
                    subject TEXT NOT NULL DEFAULT 'owner',
                    tenant_id TEXT NOT NULL DEFAULT '',
                    vault_id TEXT NOT NULL DEFAULT '',
                    expires_at INTEGER NOT NULL,
                    used INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            val codeCols = st.executeQuery("PRAGMA table_info(oauth_codes)").use { rs ->
                buildSet { while (rs.next()) add(rs.getString("name")) }
            }
            if ("subject" !in codeCols) st.execute("ALTER TABLE oauth_codes ADD COLUMN subject TEXT NOT NULL DEFAULT 'owner'")
            if ("tenant_id" !in codeCols) st.execute("ALTER TABLE oauth_codes ADD COLUMN tenant_id TEXT NOT NULL DEFAULT ''")
            if ("vault_id" !in codeCols) st.execute("ALTER TABLE oauth_codes ADD COLUMN vault_id TEXT NOT NULL DEFAULT ''")
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS oauth_refresh_tokens (
                    token_hash TEXT PRIMARY KEY,
                    client_id TEXT NOT NULL,
                    resource TEXT NOT NULL,
                    scope TEXT NOT NULL,
                    subject TEXT NOT NULL DEFAULT 'owner',
                    tenant_id TEXT NOT NULL DEFAULT '',
                    vault_id TEXT NOT NULL DEFAULT '',
                    expires_at INTEGER NOT NULL,
                    revoked_at INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            val refreshCols = st.executeQuery("PRAGMA table_info(oauth_refresh_tokens)").use { rs ->
                buildSet { while (rs.next()) add(rs.getString("name")) }
            }
            if ("subject" !in refreshCols) st.execute("ALTER TABLE oauth_refresh_tokens ADD COLUMN subject TEXT NOT NULL DEFAULT 'owner'")
            if ("tenant_id" !in refreshCols) st.execute("ALTER TABLE oauth_refresh_tokens ADD COLUMN tenant_id TEXT NOT NULL DEFAULT ''")
            if ("vault_id" !in refreshCols) st.execute("ALTER TABLE oauth_refresh_tokens ADD COLUMN vault_id TEXT NOT NULL DEFAULT ''")
        }
    }

    fun installRoutes(route: Route) {
        val prm = ProtectedResourceMetadata(
            resource = mcpResourceUrl,
            authorizationServers = listOf(origin),
        )
        val asMeta = AuthorizationServerMetadata(
            issuer = origin,
            authorizationEndpoint = "$origin/oauth/authorize",
            tokenEndpoint = "$origin/oauth/token",
            registrationEndpoint = "$origin/oauth/register",
        )

        route.get("/.well-known/oauth-protected-resource") {
            call.respond(prm)
        }
        route.get("/.well-known/oauth-protected-resource/mcp") {
            call.respond(prm)
        }
        route.get("/.well-known/oauth-authorization-server") {
            call.respond(asMeta)
        }

        route.post("/oauth/register") {
            val req = json.decodeFromString<ClientRegistrationRequest>(call.receiveText())
            if (req.redirectUris.isEmpty() || req.redirectUris.any { !isAllowedRedirectUri(it) }) {
                log.warn("Rejected /oauth/register client={} redirect_uris={}", req.clientName, req.redirectUris)
                call.respond(
                    HttpStatusCode.BadRequest,
                    OAuthErrorBody("invalid_redirect_uri", "All redirect_uris must be on the allowed list."),
                )
                return@post
            }
            val clientId = "wb2c_${randomToken(18)}"
            val clientSecret = if (req.tokenEndpointAuthMethod != "none") "wb2s_${randomToken(24)}" else null
            val secretHash = clientSecret?.let(::sha256Hex).orEmpty()
            insertClient(clientId, req.clientName, req.redirectUris, secretHash)
            log.info("Registered OAuth client {} ({}) auth={} redirect_uris={}", clientId, req.clientName, req.tokenEndpointAuthMethod, req.redirectUris)
            call.respond(
                HttpStatusCode.Created,
                ClientRegistrationResponse(
                    clientId = clientId,
                    clientSecret = clientSecret,
                    clientName = req.clientName,
                    redirectUris = req.redirectUris,
                    grantTypes = req.grantTypes,
                    responseTypes = req.responseTypes,
                    tokenEndpointAuthMethod = req.tokenEndpointAuthMethod,
                ),
            )
        }

        route.get("/oauth/authorize") {
            val q = call.request.queryParameters
            val responseType = q["response_type"].orEmpty()
            val clientId = q["client_id"].orEmpty()
            val redirectUri = q["redirect_uri"].orEmpty()
            val codeChallenge = q["code_challenge"].orEmpty()
            val codeChallengeMethod = q["code_challenge_method"].orEmpty()
            val state = q["state"].orEmpty()
            val scope = q["scope"].orEmpty().ifBlank { "$SCOPE_READ $SCOPE_WRITE" }
            val resource = q["resource"].orEmpty().ifBlank { mcpResourceUrl }

            val err = validateAuthorizeParams(responseType, clientId, redirectUri, codeChallenge, codeChallengeMethod, resource)
            if (err != null) {
                log.warn("GET /oauth/authorize rejected client={} err={} redirect={} resource={}", clientId, err, redirectUri, resource)
                call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_request", err))
                return@get
            }
            val clientName = resolveClientName(clientId, redirectUri)
            if (clientName == null) {
                log.warn("GET /oauth/authorize unknown client={} redirect={}", clientId, redirectUri)
                call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_client", "Unregistered client_id or mismatched redirect_uri"))
                return@get
            }

            call.respondText(
                renderConsentHtml(clientName, clientId, redirectUri, codeChallenge, state, scope, resource, error = null),
                ContentType.Text.Html,
            )
        }

        route.post("/oauth/authorize") {
            val form = call.receiveParameters()
            val clientId = form["client_id"].orEmpty()
            val redirectUri = form["redirect_uri"].orEmpty()
            val codeChallenge = form["code_challenge"].orEmpty()
            val state = form["state"].orEmpty()
            val scope = form["scope"].orEmpty().ifBlank { "$SCOPE_READ $SCOPE_WRITE" }
            val resource = form["resource"].orEmpty().ifBlank { mcpResourceUrl }
            val passphrase = form["passphrase"].orEmpty()
            val action = form["action"].orEmpty()

            val err = validateAuthorizeParams("code", clientId, redirectUri, codeChallenge, "S256", resource)
            if (err != null) {
                call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_request", err))
                return@post
            }
            val clientName = resolveClientName(clientId, redirectUri)
            if (clientName == null) {
                call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_client", "Unregistered client_id or mismatched redirect_uri"))
                return@post
            }
            if (action == "deny") {
                log.info("POST /oauth/authorize denied by user for client={}", clientId)
                call.respondRedirect(appendQuery(redirectUri, mapOf("error" to "access_denied", "state" to state)))
                return@post
            }
            val session = if (authorizeSessionAuthenticator != null) {
                authorizeSessionAuthenticator.invoke(call) ?: run {
                    call.respond(HttpStatusCode.Unauthorized, OAuthErrorBody("unauthorized", "Authenticated owner session required"))
                    return@post
                }
            } else {
                if (adminPassword.isBlank() || !constantTimeEquals(passphrase, adminPassword)) {
                    log.warn("POST /oauth/authorize invalid passphrase for client={}", clientId)
                    call.respondText(
                        renderConsentHtml(clientName, clientId, redirectUri, codeChallenge, state, scope, resource, error = "Invalid passphrase"),
                        ContentType.Text.Html,
                        HttpStatusCode.Unauthorized,
                    )
                    return@post
                }
                val (tid, vid) = resolveTenantAndVault("owner", clientId)
                AuthorizedOwnerSession(subject = "owner", tenantId = tid, vaultId = vid)
            }

            val code = randomToken(32)
            storeAuthCode(
                code = code,
                clientId = clientId,
                redirectUri = redirectUri,
                codeChallenge = codeChallenge,
                resource = resource,
                scope = scope,
                subject = session.subject,
                tenantId = session.tenantId,
                vaultId = session.vaultId,
                expiresAt = System.currentTimeMillis() + 300_000L,
            )
            log.info("POST /oauth/authorize approved for client={} redirect={}", clientId, redirectUri)
            val params = buildMap {
                put("code", code)
                if (state.isNotEmpty()) put("state", state)
            }
            call.respondRedirect(appendQuery(redirectUri, params))
        }

        route.post("/oauth/token") {
            val params = receiveTokenParams(call)
            when (params["grant_type"]) {
                "authorization_code" -> handleAuthCodeGrant(call, params)
                "refresh_token" -> handleRefreshGrant(call, params)
                else -> call.respond(
                    HttpStatusCode.BadRequest,
                    OAuthErrorBody("unsupported_grant_type", "Supported grant types: authorization_code, refresh_token"),
                )
            }
        }

        route.get("/media/{token}") {
            val token = call.parameters["token"].orEmpty()
            val claims = verifyMediaToken(token)
            if (claims == null) {
                call.respond(HttpStatusCode.Unauthorized, OAuthErrorBody("invalid_token", "Invalid or expired media token"))
                return@get
            }
            val target = File(claims.path).canonicalFile
            if (!target.path.startsWith(allowedMediaRoot.path + File.separator) || !target.isFile) {
                call.respond(HttpStatusCode.NotFound, OAuthErrorBody("not_found", "Media file not found"))
                return@get
            }
            call.response.header(HttpHeaders.CacheControl, "private, max-age=300")
            call.response.header(HttpHeaders.ContentDisposition, "inline; filename=\"${claims.fn.replace("\"", "")}\"")
            call.response.header(HttpHeaders.ContentType, claims.ct)
            call.respondFile(target)
        }
    }

    override suspend fun authenticateMcp(call: ApplicationCall): McpPrincipal? {
        if (authenticateMcpOverride != null) {
            val principal = authenticateMcpOverride.invoke(call)
            if (principal == null) respondUnauthorized(call)
            return principal
        }
        val header = call.request.headers[HttpHeaders.Authorization].orEmpty()
        if (!header.startsWith("Bearer ", ignoreCase = true)) {
            respondUnauthorized(call)
            return null
        }
        val token = header.substring(7).trim()
        if (token.isEmpty()) {
            respondUnauthorized(call)
            return null
        }
        if (mcpPat.isNotBlank() && constantTimeEquals(token, mcpPat)) {
            val (tid, vid) = resolveTenantAndVault("owner", "pat")
            return McpPrincipal(
                subject = "owner",
                clientId = "pat",
                scopes = setOf(SCOPE_READ, SCOPE_WRITE),
                tenantId = tid,
                vaultId = vid,
            )
        }
        val claims = verifyAccessToken(token)
        if (claims == null) {
            respondUnauthorized(call)
            return null
        }
        val (resolvedTid, resolvedVid) = if (claims.tid.isNotBlank() && claims.vid.isNotBlank()) {
            claims.tid to claims.vid
        } else {
            resolveTenantAndVault(claims.sub, claims.cid)
        }
        return McpPrincipal(
            subject = claims.sub,
            clientId = claims.cid,
            scopes = claims.scp.split(" ").filter { it.isNotBlank() }.toSet(),
            tenantId = resolvedTid,
            vaultId = resolvedVid,
        )
    }

    override fun signMediaUrl(file: File, contentType: String, filename: String, ttlSeconds: Long): String {
        val canonical = file.canonicalFile
        require(canonical.path.startsWith(allowedMediaRoot.path + File.separator)) {
            "Refusing to sign media outside dataDir: ${canonical.path}"
        }
        val claims = MediaTokenClaims(
            path = canonical.path,
            ct = contentType,
            fn = filename,
            exp = System.currentTimeMillis() + ttlSeconds * 1000L,
        )
        val payload = urlB64.encode(json.encodeToString(claims).toByteArray(StandardCharsets.UTF_8))
        val sig = signHmac(payload)
        return "$origin/media/$payload.$sig"
    }

    fun mintAccessTokenForTest(
        clientId: String = "test",
        scope: String = "$SCOPE_READ $SCOPE_WRITE",
        subject: String = "owner",
        tenantId: String = defaultTenantId,
        vaultId: String = defaultVaultId,
    ): String = mintAccessToken(clientId, mcpResourceUrl, scope, ttlSeconds = 3600L, subject = subject, tenantId = tenantId, vaultId = vaultId)

    private suspend fun respondUnauthorized(call: ApplicationCall) {
        call.response.header(
            HttpHeaders.WWWAuthenticate,
            "Bearer resource_metadata=\"$origin/.well-known/oauth-protected-resource\"",
        )
        call.respond(HttpStatusCode.Unauthorized, OAuthErrorBody("unauthorized", "Valid Bearer token required"))
    }

    private suspend fun handleAuthCodeGrant(call: ApplicationCall, params: Map<String, String>) {
        val code = params["code"].orEmpty()
        val redirectUri = params["redirect_uri"].orEmpty()
        val clientId = params["client_id"].orEmpty()
        val codeVerifier = params["code_verifier"].orEmpty()
        val resource = params["resource"].orEmpty().ifBlank { mcpResourceUrl }

        if (code.isEmpty() || codeVerifier.isEmpty() || clientId.isEmpty()) {
            log.warn("POST /oauth/token missing params client={} hasCode={} hasVerifier={}", clientId, code.isNotEmpty(), codeVerifier.isNotEmpty())
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_request", "code, client_id, and code_verifier are required"))
            return
        }
        if (!verifyClientSecretIfRequired(clientId, params["client_secret"].orEmpty())) {
            log.warn("POST /oauth/token invalid client_secret for client={}", clientId)
            call.respond(HttpStatusCode.Unauthorized, OAuthErrorBody("invalid_client", "Invalid client credentials"))
            return
        }
        val row = consumeAuthCode(code)
        if (row == null) {
            log.warn("POST /oauth/token invalid/expired code for client={}", clientId)
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_grant", "Invalid, expired, or already-used authorization code"))
            return
        }
        if (row.clientId != clientId || (redirectUri.isNotEmpty() && row.redirectUri != redirectUri)) {
            log.warn("POST /oauth/token mismatch client={} expectedClient={} redirect={}", clientId, row.clientId, redirectUri)
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_grant", "client_id or redirect_uri mismatch"))
            return
        }
        val computedChallenge = urlB64.encode(MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII)))
        if (!constantTimeEquals(computedChallenge, row.codeChallenge)) {
            log.warn("POST /oauth/token PKCE mismatch for client={}", clientId)
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_grant", "PKCE code_verifier mismatch"))
            return
        }
        if (normalizeResource(resource) != normalizeResource(mcpResourceUrl) && normalizeResource(resource) != normalizeResource(origin)) {
            log.warn("POST /oauth/token resource mismatch client={} resource={}", clientId, resource)
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_target", "Requested resource does not match $mcpResourceUrl"))
            return
        }

        val accessTtl = 3600L
        val accessToken = mintAccessToken(clientId, mcpResourceUrl, row.scope, accessTtl, row.subject, row.tenantId, row.vaultId)
        val refreshToken = "wb2r_${randomToken(32)}"
        storeRefreshToken(refreshToken, clientId, mcpResourceUrl, row.scope, row.subject, row.tenantId, row.vaultId, System.currentTimeMillis() + 30L * 86_400_000L)
        log.info("POST /oauth/token issued access+refresh token for client={}", clientId)
        call.respond(TokenResponse(accessToken = accessToken, expiresIn = accessTtl, refreshToken = refreshToken, scope = row.scope))
    }

    private suspend fun handleRefreshGrant(call: ApplicationCall, params: Map<String, String>) {
        val oldRefresh = params["refresh_token"].orEmpty()
        val clientId = params["client_id"].orEmpty()
        if (oldRefresh.isEmpty()) {
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_request", "refresh_token is required"))
            return
        }
        val peek = peekRefreshToken(oldRefresh, clientId)
        if (peek == null) {
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_grant", "Invalid or expired refresh_token"))
            return
        }
        if (!verifyClientSecretIfRequired(peek.clientId, params["client_secret"].orEmpty())) {
            log.warn("POST /oauth/token refresh invalid client_secret for client={}", peek.clientId)
            call.respond(HttpStatusCode.Unauthorized, OAuthErrorBody("invalid_client", "Invalid client credentials"))
            return
        }
        val row = rotateRefreshToken(oldRefresh, clientId)
        if (row == null) {
            call.respond(HttpStatusCode.BadRequest, OAuthErrorBody("invalid_grant", "Invalid or expired refresh_token"))
            return
        }
        val accessTtl = 3600L
        val accessToken = mintAccessToken(row.clientId, row.resource, row.scope, accessTtl, row.subject, row.tenantId, row.vaultId)
        val newRefresh = "wb2r_${randomToken(32)}"
        storeRefreshToken(newRefresh, row.clientId, row.resource, row.scope, row.subject, row.tenantId, row.vaultId, System.currentTimeMillis() + 30L * 86_400_000L)
        call.respond(TokenResponse(accessToken = accessToken, expiresIn = accessTtl, refreshToken = newRefresh, scope = row.scope))
    }

    private suspend fun receiveTokenParams(call: ApplicationCall): Map<String, String> {
        val contentType = call.request.headers[HttpHeaders.ContentType].orEmpty()
        val parsed = if (contentType.contains("application/json", ignoreCase = true)) {
            val obj = json.parseToJsonElement(call.receiveText()).jsonObject
            obj.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }.toMutableMap()
        } else {
            val form: Parameters = call.receiveParameters()
            form.names().associateWith { form[it].orEmpty() }.toMutableMap()
        }
        val authHeader = call.request.headers[HttpHeaders.Authorization].orEmpty()
        if (authHeader.startsWith("Basic ", ignoreCase = true)) {
            val decoded = runCatching {
                String(Base64.decode(authHeader.substring(6).trim()), StandardCharsets.UTF_8)
            }.getOrNull()
            if (decoded != null && ':' in decoded) {
                val basicId = decoded.substringBefore(':')
                val basicSecret = decoded.substringAfter(':')
                if (parsed["client_id"].isNullOrBlank()) parsed["client_id"] = basicId
                if (parsed["client_secret"].isNullOrBlank()) parsed["client_secret"] = basicSecret
            }
        }
        return parsed
    }

    private fun verifyClientSecretIfRequired(clientId: String, providedSecret: String): Boolean {
        val client = lookupClient(clientId) ?: return true
        if (client.clientSecretHash.isEmpty()) return true
        if (providedSecret.isEmpty()) return false
        return constantTimeEquals(sha256Hex(providedSecret), client.clientSecretHash)
    }

    private fun resolveTenantAndVault(subject: String, clientId: String): Pair<String, String> =
        principalVaultResolver?.resolve(subject, clientId) ?: (defaultTenantId to defaultVaultId)

    private fun validateAuthorizeParams(
        responseType: String,
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        codeChallengeMethod: String,
        resource: String,
    ): String? {
        if (responseType != "code") return "response_type must be 'code'"
        if (clientId.isBlank()) return "client_id is required"
        if (!isAllowedRedirectUri(redirectUri)) return "redirect_uri is not allowed"
        if (codeChallenge.length < 43) return "PKCE code_challenge is required"
        if (codeChallengeMethod != "S256") return "code_challenge_method must be 'S256'"
        if (normalizeResource(resource) != normalizeResource(mcpResourceUrl) && normalizeResource(resource) != normalizeResource(origin)) {
            return "resource must match $mcpResourceUrl"
        }
        return null
    }

    private suspend fun resolveClientName(clientId: String, redirectUri: String): String? {
        val registered = lookupClient(clientId)
        if (registered != null) {
            return if (redirectUri in registered.redirectUris) registered.clientName else null
        }
        if (clientId.startsWith("https://")) {
            return fetchAndValidateCimd(clientId, redirectUri)
        }
        return null
    }

    private suspend fun fetchAndValidateCimd(clientIdUrl: String, redirectUri: String): String? {
        val parsed = runCatching { URI(clientIdUrl) }.getOrNull() ?: return null
        if (parsed.scheme != "https" || parsed.host.isNullOrBlank()) return null
        val docText = runCatching { httpClient.get(clientIdUrl).bodyAsText() }.getOrNull() ?: return null
        val obj: JsonObject = runCatching { json.parseToJsonElement(docText).jsonObject }.getOrNull() ?: return null
        if (obj["client_id"]?.jsonPrimitive?.contentOrNull != clientIdUrl) return null
        val uris = obj["redirect_uris"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        if (redirectUri !in uris) return null
        return obj["client_name"]?.jsonPrimitive?.contentOrNull ?: parsed.host
    }

    private fun isAllowedRedirectUri(uriStr: String): Boolean {
        val uri = runCatching { URI(uriStr) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty()
        return when {
            scheme == "https" && (
                host == "google.com" ||
                    host.endsWith(".google.com") ||
                    host.endsWith(".googleusercontent.com") ||
                    host.endsWith(".googleapis.com")
                ) -> true
            scheme == "https" && host == "claude.ai" && path.startsWith("/api/mcp/") -> true
            scheme == "https" && host == "chatgpt.com" && path.startsWith("/connector") -> true
            (scheme == "http" || scheme == "https") && (host == "localhost" || host == "127.0.0.1") -> true
            else -> false
        }
    }

    fun mintAccessToken(
        clientId: String,
        resource: String = mcpResourceUrl,
        scope: String = "$SCOPE_READ $SCOPE_WRITE",
        ttlSeconds: Long = 3600L,
        subject: String = "owner",
        tenantId: String = defaultTenantId,
        vaultId: String = defaultVaultId,
    ): String {
        val claims = AccessTokenClaims(
            sub = subject,
            cid = clientId,
            aud = normalizeResource(resource),
            scp = scope,
            exp = System.currentTimeMillis() + ttlSeconds * 1000L,
            jti = randomToken(12),
            tid = tenantId,
            vid = vaultId,
        )
        val payload = urlB64.encode(json.encodeToString(claims).toByteArray(StandardCharsets.UTF_8))
        val sig = signHmac(payload)
        return "wb2a_$payload.$sig"
    }

    private fun verifyAccessToken(token: String): AccessTokenClaims? {
        if (!token.startsWith("wb2a_")) return null
        val raw = token.removePrefix("wb2a_")
        val dot = raw.indexOf('.')
        if (dot <= 0) return null
        val payload = raw.substring(0, dot)
        val sig = raw.substring(dot + 1)
        if (!constantTimeEquals(sig, signHmac(payload))) return null
        val claims = runCatching {
            json.decodeFromString<AccessTokenClaims>(String(urlB64.decode(payload), StandardCharsets.UTF_8))
        }.getOrNull() ?: return null
        if (claims.exp <= System.currentTimeMillis()) return null
        if (normalizeResource(claims.aud) != normalizeResource(mcpResourceUrl)) return null
        return claims
    }

    private fun verifyMediaToken(token: String): MediaTokenClaims? {
        val dot = token.indexOf('.')
        if (dot <= 0) return null
        val payload = token.substring(0, dot)
        val sig = token.substring(dot + 1)
        if (!constantTimeEquals(sig, signHmac(payload))) return null
        val claims = runCatching {
            json.decodeFromString<MediaTokenClaims>(String(urlB64.decode(payload), StandardCharsets.UTF_8))
        }.getOrNull() ?: return null
        if (claims.exp <= System.currentTimeMillis()) return null
        return claims
    }

    private fun signHmac(data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretKeyBytes, "HmacSHA256"))
        return urlB64.encode(mac.doFinal(data.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun randomToken(numBytes: Int): String {
        val buf = ByteArray(numBytes)
        rng.nextBytes(buf)
        return urlB64.encode(buf)
    }

    private fun normalizeResource(url: String): String = url.trimEnd('/')

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private data class ClientRecord(
        val clientName: String,
        val redirectUris: List<String>,
        val clientSecretHash: String,
    )

    @Synchronized
    private fun insertClient(clientId: String, name: String, redirectUris: List<String>, clientSecretHash: String) {
        conn.prepareStatement(
            "INSERT INTO oauth_clients(client_id, client_name, redirect_uris_json, client_secret_hash, created_at) VALUES (?, ?, ?, ?, ?)",
        ).use { ps ->
            ps.setString(1, clientId)
            ps.setString(2, name)
            ps.setString(3, json.encodeToString(redirectUris))
            ps.setString(4, clientSecretHash)
            ps.setLong(5, System.currentTimeMillis())
            ps.executeUpdate()
        }
    }

    @Synchronized
    private fun lookupClient(clientId: String): ClientRecord? =
        conn.prepareStatement("SELECT client_name, redirect_uris_json, client_secret_hash FROM oauth_clients WHERE client_id = ?").use { ps ->
            ps.setString(1, clientId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                ClientRecord(
                    clientName = rs.getString(1),
                    redirectUris = json.decodeFromString<List<String>>(rs.getString(2)),
                    clientSecretHash = rs.getString(3),
                )
            }
        }

    private data class AuthCodeRow(
        val clientId: String,
        val redirectUri: String,
        val codeChallenge: String,
        val resource: String,
        val scope: String,
        val subject: String,
        val tenantId: String,
        val vaultId: String,
    )

    @Synchronized
    private fun storeAuthCode(
        code: String,
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        resource: String,
        scope: String,
        subject: String,
        tenantId: String,
        vaultId: String,
        expiresAt: Long,
    ) {
        conn.prepareStatement(
            """
            INSERT INTO oauth_codes(code, client_id, redirect_uri, code_challenge, resource, scope, subject, tenant_id, vault_id, expires_at, used)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, code)
            ps.setString(2, clientId)
            ps.setString(3, redirectUri)
            ps.setString(4, codeChallenge)
            ps.setString(5, resource)
            ps.setString(6, scope)
            ps.setString(7, subject)
            ps.setString(8, tenantId)
            ps.setString(9, vaultId)
            ps.setLong(10, expiresAt)
            ps.executeUpdate()
        }
    }

    @Synchronized
    private fun consumeAuthCode(code: String): AuthCodeRow? {
        val now = System.currentTimeMillis()
        val row = conn.prepareStatement(
            "SELECT client_id, redirect_uri, code_challenge, resource, scope, subject, tenant_id, vault_id, expires_at, used FROM oauth_codes WHERE code = ?",
        ).use { ps ->
            ps.setString(1, code)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                if (rs.getInt(10) != 0 || rs.getLong(9) <= now) return null
                AuthCodeRow(
                    clientId = rs.getString(1),
                    redirectUri = rs.getString(2),
                    codeChallenge = rs.getString(3),
                    resource = rs.getString(4),
                    scope = rs.getString(5),
                    subject = rs.getString(6),
                    tenantId = rs.getString(7).ifBlank { defaultTenantId },
                    vaultId = rs.getString(8).ifBlank { defaultVaultId },
                )
            }
        }
        conn.prepareStatement("UPDATE oauth_codes SET used = 1 WHERE code = ?").use { ps ->
            ps.setString(1, code)
            ps.executeUpdate()
        }
        return row
    }

    private data class RefreshRow(
        val clientId: String,
        val resource: String,
        val scope: String,
        val subject: String,
        val tenantId: String,
        val vaultId: String,
    )

    @Synchronized
    private fun storeRefreshToken(
        token: String,
        clientId: String,
        resource: String,
        scope: String,
        subject: String,
        tenantId: String,
        vaultId: String,
        expiresAt: Long,
    ) {
        conn.prepareStatement(
            """
            INSERT INTO oauth_refresh_tokens(token_hash, client_id, resource, scope, subject, tenant_id, vault_id, expires_at, revoked_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, sha256Hex(token))
            ps.setString(2, clientId)
            ps.setString(3, resource)
            ps.setString(4, scope)
            ps.setString(5, subject)
            ps.setString(6, tenantId)
            ps.setString(7, vaultId)
            ps.setLong(8, expiresAt)
            ps.executeUpdate()
        }
    }

    @Synchronized
    private fun peekRefreshToken(token: String, clientId: String): RefreshRow? {
        val hash = sha256Hex(token)
        val now = System.currentTimeMillis()
        return conn.prepareStatement(
            "SELECT client_id, resource, scope, subject, tenant_id, vault_id, expires_at, revoked_at FROM oauth_refresh_tokens WHERE token_hash = ?",
        ).use { ps ->
            ps.setString(1, hash)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                if (rs.getLong(8) != 0L || rs.getLong(7) <= now) return null
                val storedClient = rs.getString(1)
                if (clientId.isNotEmpty() && storedClient != clientId) return null
                RefreshRow(
                    clientId = storedClient,
                    resource = rs.getString(2),
                    scope = rs.getString(3),
                    subject = rs.getString(4),
                    tenantId = rs.getString(5).ifBlank { defaultTenantId },
                    vaultId = rs.getString(6).ifBlank { defaultVaultId },
                )
            }
        }
    }

    @Synchronized
    private fun rotateRefreshToken(token: String, clientId: String): RefreshRow? {
        val row = peekRefreshToken(token, clientId) ?: return null
        val hash = sha256Hex(token)
        conn.prepareStatement("UPDATE oauth_refresh_tokens SET revoked_at = ? WHERE token_hash = ?").use { ps ->
            ps.setLong(1, System.currentTimeMillis())
            ps.setString(2, hash)
            ps.executeUpdate()
        }
        return row
    }

    private fun appendQuery(base: String, params: Map<String, String>): String {
        val sep = if ('?' in base) '&' else '?'
        val encoded = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, StandardCharsets.UTF_8)}=${URLEncoder.encode(v, StandardCharsets.UTF_8)}"
        }
        return "$base$sep$encoded"
    }

    private fun htmlEsc(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun renderConsentHtml(
        clientName: String,
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
        scope: String,
        resource: String,
        error: String?,
    ): String = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width, initial-scale=1" />
          <title>Connect to 2Sigma</title>
          <style>
            body { font-family: system-ui, sans-serif; background: #111214; color: #eceef2; display: flex; justify-content: center; padding: 48px 16px; }
            .card { background: #1b1d22; border: 1px solid #2e333d; border-radius: 12px; max-width: 420px; width: 100%; padding: 24px; }
            h1 { font-size: 1.25rem; margin: 0 0 8px; }
            p { color: #9da4b0; font-size: 0.9rem; line-height: 1.5; }
            .err { color: #f87171; font-size: 0.9rem; margin-bottom: 12px; }
            input[type=password] { width: 100%; box-sizing: border-box; padding: 10px; border-radius: 8px; border: 1px solid #3a404c; background: #111214; color: #eceef2; margin: 8px 0 16px; }
            .row { display: flex; gap: 10px; }
            button { flex: 1; padding: 10px 14px; border-radius: 8px; border: none; font-weight: 600; cursor: pointer; }
            .allow { background: #e85d75; color: #fff; }
            .deny { background: #282c34; color: #eceef2; }
          </style>
        </head>
        <body>
          <div class="card">
            <h1>Connect to 2Sigma</h1>
            <p><strong>${htmlEsc(clientName)}</strong> wants to use your 2Sigma notebooks. It will be able to ${if (SCOPE_WRITE in scope.split(" ")) "read them, and add notebooks, PDFs, notes, problems and marks" else "read them"}. It can't change your handwriting.</p>
            ${if (error != null) "<div class=\"err\">${htmlEsc(error)}</div>" else ""}
            <form method="post" action="/oauth/authorize">
              <input type="hidden" name="client_id" value="${htmlEsc(clientId)}" />
              <input type="hidden" name="redirect_uri" value="${htmlEsc(redirectUri)}" />
              <input type="hidden" name="code_challenge" value="${htmlEsc(codeChallenge)}" />
              <input type="hidden" name="state" value="${htmlEsc(state)}" />
              <input type="hidden" name="scope" value="${htmlEsc(scope)}" />
              <input type="hidden" name="resource" value="${htmlEsc(resource)}" />
              <label for="passphrase">Owner Passphrase</label>
              <input id="passphrase" name="passphrase" type="password" required autofocus />
              <div class="row">
                <button class="allow" type="submit" name="action" value="allow">Approve</button>
                <button class="deny" type="submit" name="action" value="deny" formnovalidate>Deny</button>
              </div>
            </form>
          </div>
        </body>
        </html>
    """.trimIndent()

    @Synchronized
    override fun close() {
        conn.close()
        httpClient.close()
    }
}
