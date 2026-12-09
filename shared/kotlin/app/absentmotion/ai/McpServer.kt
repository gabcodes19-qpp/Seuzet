package app.absentmotion.ai

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.Expressions
import app.absentmotion.editor.MultiSelect
import app.absentmotion.editor.PreviewCache
import app.absentmotion.editor.addAudio
import app.absentmotion.editor.addCamera
import app.absentmotion.editor.addEffectToChosen
import app.absentmotion.editor.addEmptyGroup
import app.absentmotion.editor.addImage
import app.absentmotion.editor.addLight
import app.absentmotion.editor.addNull
import app.absentmotion.editor.addText
import app.absentmotion.editor.addVideo
import app.absentmotion.editor.bakeExpression
import app.absentmotion.editor.canPaste
import app.absentmotion.editor.changeSettings
import app.absentmotion.editor.copySelected
import app.absentmotion.editor.deleteSelected
import app.absentmotion.editor.duplicateSelected
import app.absentmotion.editor.groupLayers
import app.absentmotion.editor.isPlainGroup
import app.absentmotion.editor.pasteLayer
import app.absentmotion.editor.renameLayer
import app.absentmotion.editor.setLock
import app.absentmotion.editor.setParent
import app.absentmotion.editor.split
import app.absentmotion.editor.toggleHidden
import app.absentmotion.editor.trimEnd
import app.absentmotion.editor.trimStart
import app.absentmotion.editor.ungroupSelected
import app.absentmotion.editor.expressionText
import app.absentmotion.editor.keepCopy
import app.absentmotion.library.AppSettings
import app.absentmotion.library.PresetStore
import app.absentmotion.library.PreviewQuality
import app.absentmotion.editor.chosenLayers
import app.absentmotion.effects.EffectCatalog
import app.absentmotion.effects.EffectDefinition
import app.absentmotion.audio.audioDeclaration
import app.absentmotion.media.imageDeclaration
import app.absentmotion.media.mediaDeclaration
import app.absentmotion.media.videoDeclaration
import app.absentmotion.model.Keyframe
import app.absentmotion.model.MediaDeclaration
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.duplicateEffect
import app.absentmotion.model.effects
import app.absentmotion.model.effectProperty
import app.absentmotion.model.fontNames
import app.absentmotion.model.moveEffect
import app.absentmotion.model.removeEffect
import app.absentmotion.model.formatFloats
import app.absentmotion.model.keyframes
import app.absentmotion.model.mediaUris
import app.absentmotion.model.parseColor
import app.absentmotion.model.replaceMedia
import app.absentmotion.model.withBlend
import app.absentmotion.model.withContent
import app.absentmotion.model.withEffect
import app.absentmotion.model.withFont
import app.absentmotion.model.withKeyframes
import app.absentmotion.model.withTextAlign
import app.absentmotion.model.withTextSize
import app.absentmotion.model.withWrapWidth
import androidx.compose.runtime.mutableStateListOf
import app.absentmotion.editor.McpAsk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLSocket
import java.net.URL
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A small, local MCP server exposed by the editor. It speaks JSON-RPC 2.0 over
 * streamable HTTP so an external AI agent can inspect and drive a project while
 * the editor is open. It is off by default, binds to the LAN only when enabled,
 * and always requires the generated bearer token.
 *
 * The same tool catalogue powers the in-app Gemini agent. That agent never
 * needs the MCP socket or the bearer token; it calls [McpTools] directly.
 */
object McpServer {
    private const val MAX_BODY = 8 * 1024 * 1024
    @Volatile private var server: ServerSocket? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var token: String = ""
    @Volatile private var port: Int = 8765
    @Volatile private var appContext: Context? = null
    @Volatile private var secure = true
    private val epoch = AtomicLong()

    /** Recent agent activity (last 200 calls), shown in the MCP panel. */
    data class McpActivity(val at: Long, val agent: String, val tool: String, val ok: Boolean, val ms: Long, val event: String)

    val activity = mutableStateListOf<McpActivity>()

    @Volatile
    private var lastAgent: String = "agent"

    private fun logActivity(tool: String, okCall: Boolean, ms: Long, event: String) {
        synchronized(activity) {
            activity.add(0, McpActivity(System.currentTimeMillis(), lastAgent, tool, okCall, ms, event))
            while (activity.size > 200) activity.removeAt(activity.lastIndex)
        }
        AgentActivity.finishedMcp(tool, okCall, ms)
    }

    val running: Boolean get() = server?.isClosed == false
    val currentPort: Int get() = port
    val currentToken: String get() = token

    fun sync(context: Context, settings: AppSettings) {
        appContext = context.applicationContext
        val wantSecure = !settings.mcpSimple
        if (settings.mcpEnabled && settings.mcpToken.isBlank()) settings.mcpToken = newToken()
        if (!settings.mcpEnabled) { stop(); return }
        if (running && port == settings.mcpPort && token == settings.mcpToken && secure == wantSecure) return
        stop()
        secure = wantSecure
        port = settings.mcpPort.coerceIn(1024, 65535)
        token = settings.mcpToken
        start(port, token)
    }

    fun address(): String {
        val ip = lanAddress() ?: "127.0.0.1"
        // Simple mode: one copy-paste URL with the token already in it — no
        // certificate trust step and no bearer-header configuration needed.
        return if (secure) "https://$ip:$port/mcp" else "http://$ip:$port/mcp?token=$token"
    }

    fun certificate(): String? = appContext?.let { LocalTls.certificatePem(it) }?.takeIf { secure }

    private fun lanAddress(): String? = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .firstOrNull { it is InetAddress && !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun newToken(): String {
        val bytes = ByteArray(18)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    internal fun startLocal(port: Int, token: String) {
        this.port = port
        this.token = token
        secure = false
        runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress("127.0.0.1", port)) } }
            .getOrNull()?.let { socket ->
                server = socket
                thread(isDaemon = true, name = "Seuzet MCP test") { acceptLoop(socket) }
            }
    }

    private fun start(port: Int, token: String) {
        val context = appContext
        val generation = epoch.incrementAndGet()
        worker = thread(isDaemon = true, name = "Seuzet MCP") {
            val socket = if (secure && context != null) LocalTls.serverSocket(context, port)
            else runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) } }.getOrNull()
            if (socket == null) return@thread
            if (generation != epoch.get()) { runCatching { socket.close() }; return@thread }
            server = socket
            acceptLoop(socket)
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            thread(isDaemon = true, name = "Seuzet MCP client") { serve(client) }
        }
    }

    fun stop() {
        epoch.incrementAndGet()
        runCatching { server?.close() }
        server = null
        worker = null
    }

    private data class OAuthClient(val id: String, val secret: String, val redirects: Set<String>)
    private data class OAuthCode(val clientId: String, val redirect: String, val challenge: String, val expires: Long)
    private val oauthClients = java.util.concurrent.ConcurrentHashMap<String, OAuthClient>()
    private val oauthCodes = java.util.concurrent.ConcurrentHashMap<String, OAuthCode>()

    private fun serve(client: Socket) {
        // A client that connects and stalls must never take the editor down.
        runCatching { serveRequest(client) }.onFailure { runCatching { client.close() } }
    }

    private fun serveRequest(client: Socket) {
        client.use { socket ->
            if (socket is SSLSocket) {
                socket.soTimeout = 15_000
                runCatching { socket.startHandshake() }.getOrElse { return }
            }
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val request = lines.firstOrNull()?.split(' ') ?: return
            val method = request.getOrNull(0) ?: return
            val target = request.getOrNull(1) ?: return
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
            val base = baseUrl(lines)
            if (method == "OPTIONS") return reply(socket, 204, null)
            if (method == "GET" && path == "/health") return reply(socket, 200, JSONObject().put("ok", true).put("name", "schnitt-mcp"))
            if (method == "GET" && path == "/certificate") {
                val pem = certificate() ?: return reply(socket, 404, JSONObject().put("error", "no certificate"))
                return replyText(socket, 200, "application/x-pem-file", pem)
            }
            if (method == "GET" && path.startsWith("/.well-known/oauth-protected-resource")) {
                return reply(socket, 200, JSONObject()
                    .put("resource", "$base/mcp")
                    .put("authorization_servers", JSONArray().put(base))
                    .put("bearer_methods_supported", JSONArray().put("header").put("query")))
            }
            if (method == "GET" && (path == "/.well-known/oauth-authorization-server" || path == "/.well-known/openid-configuration")) {
                return reply(socket, 200, JSONObject()
                    .put("issuer", base)
                    .put("authorization_endpoint", "$base/authorize")
                    .put("token_endpoint", "$base/token")
                    .put("registration_endpoint", "$base/register")
                    .put("response_types_supported", JSONArray().put("code"))
                    .put("grant_types_supported", JSONArray().put("authorization_code").put("refresh_token"))
                    .put("code_challenge_methods_supported", JSONArray().put("S256"))
                    .put("token_endpoint_auth_methods_supported", JSONArray().put("none").put("client_secret_post")))
            }
            if (method == "POST" && path == "/register") {
                val body = readBody(input, lines) ?: return reply(socket, 411, JSONObject().put("error", "content length required"))
                val json = runCatching { JSONObject(body) }.getOrElse { return reply(socket, 400, JSONObject().put("error", "invalid client metadata")) }
                val redirects = LinkedHashSet<String>()
                json.optJSONArray("redirect_uris")?.let { array ->
                    for (i in 0 until array.length()) array.optString(i).takeIf { it.startsWith("https://") || it.startsWith("http://127.0.0.1") || it.startsWith("http://localhost") }?.let(redirects::add)
                }
                if (redirects.isEmpty()) return reply(socket, 400, JSONObject().put("error", "redirect_uri required"))
                val client = OAuthClient(newToken().take(24), newToken(), redirects)
                oauthClients[client.id] = client
                return reply(socket, 201, JSONObject()
                    .put("client_id", client.id).put("client_secret", client.secret)
                    .put("client_id_issued_at", System.currentTimeMillis() / 1000)
                    .put("redirect_uris", JSONArray(client.redirects.toList()))
                    .put("token_endpoint_auth_method", "client_secret_post")
                    .put("grant_types", JSONArray().put("authorization_code").put("refresh_token"))
                    .put("response_types", JSONArray().put("code")))
            }
            if (method == "GET" && path == "/authorize") return authorizePage(socket, query, null, base)
            if (method == "POST" && path == "/authorize") {
                val body = readBody(input, lines) ?: return reply(socket, 411, JSONObject().put("error", "content length required"))
                val values = form(body)
                val client = oauthClients[values["client_id"]]
                val redirectTo = values["redirect_uri"].orEmpty()
                if (client == null || redirectTo !in client.redirects) return replyText(socket, 400, "text/plain; charset=utf-8", "Unknown client or redirect URI.")
                if (values["access_token"] != token) return authorizePage(socket, encodeForm(values), "That token does not match this editor.", base)
                val code = newToken()
                oauthCodes[code] = OAuthCode(client.id, redirectTo, values["code_challenge"].orEmpty(), System.currentTimeMillis() + 300_000)
                val sep = if ('?' in redirectTo) '&' else '?'
                val state = values["state"].orEmpty().let { if (it.isBlank()) "" else "&state=" + java.net.URLEncoder.encode(it, "UTF-8") }
                return redirect(socket, "$redirectTo${sep}code=$code$state")
            }
            if (method == "POST" && path == "/token") {
                val body = readBody(input, lines) ?: return reply(socket, 411, JSONObject().put("error", "content length required"))
                val values = form(body)
                if (values["grant_type"] == "refresh_token") return tokenReply(socket)
                val code = values["code"].orEmpty()
                val saved = oauthCodes.remove(code) ?: return reply(socket, 400, JSONObject().put("error", "invalid_grant"))
                if (saved.expires < System.currentTimeMillis()) return reply(socket, 400, JSONObject().put("error", "invalid_grant"))
                val client = oauthClients[values["client_id"]] ?: return reply(socket, 400, JSONObject().put("error", "invalid_client"))
                if (saved.clientId != client.id) return reply(socket, 400, JSONObject().put("error", "invalid_client"))
                if (saved.challenge.isNotBlank() && challenge(values["code_verifier"].orEmpty()) != saved.challenge) {
                    return reply(socket, 400, JSONObject().put("error", "invalid_grant").put("error_description", "PKCE verification failed"))
                }
                return tokenReply(socket)
            }
            if (method != "POST" || (path != "/mcp" && path != "/")) return reply(socket, 404, JSONObject().put("error", "not found"))
            val auth = lines.firstOrNull { it.startsWith("Authorization:", true) }?.substringAfter(':')?.trim()
            val queryToken = form(query)["token"] ?: form(query)["access_token"]
            // Constant-time token compares: a LAN prober gets no timing oracle.
            fun tokenMatches(candidate: String?): Boolean = candidate != null && token.isNotBlank() &&
                java.security.MessageDigest.isEqual(candidate.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
            val headerMatches = auth?.removePrefix("Bearer ")?.let(::tokenMatches) ?: false
            if (token.isNotBlank() && !headerMatches && !tokenMatches(queryToken)) {
                return reply(socket, 401, JSONObject().put("error", "unauthorized"),
                    "WWW-Authenticate: Bearer resource_metadata=\"$base/.well-known/oauth-protected-resource\"\r\n")
            }
            val text = readBody(input, lines) ?: return reply(socket, 411, JSONObject().put("error", "content length required"))
            val response = runCatching { handle(text) }.getOrElse { error ->
                JSONObject().put("jsonrpc", "2.0").put("id", JSONObject.NULL).put("error", JSONObject().put("code", -32603).put("message", error.message ?: "internal error"))
            }
            if (response == null) reply(socket, 202, null) else reply(socket, 200, response)
        }
    }

    private fun baseUrl(lines: List<String>): String {
        fun header(name: String) = lines.firstOrNull { it.startsWith("$name:", true) }?.substringAfter(':')?.trim()?.ifBlank { null }
        val host = header("Host") ?: "127.0.0.1:$port"
        val proto = header("X-Forwarded-Proto") ?: header("X-Forwarded-Scheme") ?: if (secure) "https" else "http"
        return "$proto://$host"
    }

    private fun readBody(input: InputStream, lines: List<String>): String? {
        val length = lines.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: return null
        if (length < 0 || length > MAX_BODY) return ""
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) break
            read += n
        }
        return String(body, 0, read, Charsets.UTF_8)
    }

    private fun form(body: String): Map<String, String> = body.split('&').mapNotNull { part ->
        if (part.isBlank()) null else {
            val key = java.net.URLDecoder.decode(part.substringBefore('='), "UTF-8")
            val value = java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
            key to value
        }
    }.toMap()

    private fun encodeForm(values: Map<String, String>): String = values.entries.joinToString("&") { (k, v) ->
        java.net.URLEncoder.encode(k, "UTF-8") + "=" + java.net.URLEncoder.encode(v, "UTF-8")
    }

    private fun challenge(verifier: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(digest, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
    }

    private fun tokenReply(socket: Socket) = reply(socket, 200, JSONObject()
        .put("access_token", token).put("token_type", "Bearer").put("expires_in", 31_536_000)
        .put("refresh_token", token).put("scope", "mcp"))

    private fun authorizePage(socket: Socket, query: String, error: String?, base: String) {
        val values = form(query)
        val client = oauthClients[values["client_id"]]
        val redirectTo = values["redirect_uri"].orEmpty()
        if (client == null || redirectTo !in client.redirects) return replyText(socket, 400, "text/plain; charset=utf-8", "Unknown OAuth client. Add the connector again.")
        fun hidden(field: String) = "<input type=\"hidden\" name=\"$field\" value=\"" + values[field].orEmpty().replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;") + "\">"
        val message = if (error != null) "<div class=\"err\">" + error.replace("<", "&lt;") + "</div>" else ""
        val html = "<!doctype html><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Connect Seuzet</title>" +
            "<style>body{background:#101418;color:#e8eef5;font:16px system-ui;margin:0;padding:28px}main{max-width:420px;margin:auto}h1{font-size:22px}label{display:block;margin:18px 0 6px;color:#9fb0c2}input[type=password]{width:100%;box-sizing:border-box;background:#1b2229;border:1px solid #33414e;color:#fff;border-radius:10px;padding:12px;font:15px monospace}button{margin-top:18px;width:100%;background:#5fe3a1;color:#08120c;border:0;border-radius:10px;padding:13px;font-weight:700}small{color:#9fb0c2;line-height:1.45;display:block;margin-top:14px}.err{color:#ff9c9c;margin-top:12px}</style>" +
            "<main><h1>Connect Seuzet to Claude</h1>" +
            "<small>Paste the bearer token shown in Seuzet's server panel. Claude will only be able to read and edit the project while this editor is open.</small>" +
            message +
            "<form method=\"post\" action=\"/authorize\">" +
            hidden("client_id") + hidden("redirect_uri") + hidden("state") + hidden("code_challenge") + hidden("code_challenge_method") + hidden("response_type") +
            "<label for=\"t\">Bearer token</label>" +
            "<input id=\"t\" type=\"password\" name=\"access_token\" autocomplete=\"off\" required autofocus>" +
            "<button type=\"submit\">Connect</button></form></main>"
        replyText(socket, 200, "text/html; charset=utf-8", html)
    }

    private fun redirect(socket: Socket, location: String) {
        val head = "HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        BufferedOutputStream(socket.getOutputStream()).use { it.write(head.toByteArray(Charsets.US_ASCII)); it.flush() }
    }

    private fun readHead(input: InputStream): String? {
        val out = StringBuilder()
        while (out.length < 64 * 1024) {
            val c = input.read()
            if (c < 0) return null
            out.append(c.toChar())
            if (out.endsWith("\r\n\r\n")) return out.toString()
        }
        return null
    }

    private fun replyText(socket: Socket, code: Int, type: String, body: String, extra: String = "") {
        val status = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 411 -> "Length Required"; 413 -> "Payload Too Large"; else -> "Response" }
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $code $status\r\n")
            append("Content-Type: $type\r\n")
            append(extra)
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Strict-Transport-Security: max-age=86400\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        BufferedOutputStream(socket.getOutputStream()).use { out -> out.write(head); out.write(bytes); out.flush() }
    }

    private fun reply(socket: Socket, code: Int, body: JSONObject?, extra: String = "") {
        val bytes = body?.toString()?.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $code ").append(when (code) { 200 -> "OK"; 201 -> "Created"; 202 -> "Accepted"; 204 -> "No Content"; 302 -> "Found"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 411 -> "Length Required"; 413 -> "Payload Too Large"; else -> "OK" }).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append(extra)
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: authorization, content-type, mcp-session-id\r\n")
            append("Access-Control-Allow-Methods: POST, GET, OPTIONS\r\n")
            append("Connection: close\r\n")
            if (bytes != null) append("Content-Length: ").append(bytes.size).append("\r\n")
            else append("Content-Length: 0\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        BufferedOutputStream(socket.getOutputStream()).use { out ->
            out.write(head)
            if (bytes != null) out.write(bytes)
            out.flush()
        }
    }

    internal fun handle(text: String): JSONObject? {
        val request = JSONObject(text)
        val id = request.opt("id") ?: return null // notification
        val method = request.optString("method")
        val params = request.optJSONObject("params") ?: JSONObject()
        fun ok(result: Any) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
        fun fail(code: Int, message: String) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", code).put("message", message))
        return try {
            when (method) {
                "initialize" -> {
                    params.optJSONObject("clientInfo")?.optString("name")?.takeIf { it.isNotBlank() }?.let { lastAgent = it.take(80) }
                    ok(JSONObject()
                        .put("protocolVersion", "2025-06-18")
                        .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                        .put("serverInfo", JSONObject().put("name", "schnitt-editor").put("version", "1.0.0")))
                }
                "ping" -> ok(JSONObject())
                "tools/list" -> ok(JSONObject().put("tools", toolDefinitions()))
                "tools/call" -> {
                    val name = params.optString("name")
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    AgentActivity.startedMcp(name, lastAgent)
                    val started = System.nanoTime()
                    fun elapsed() = (System.nanoTime() - started) / 1_000_000
                    fun errorText(text: String) = ok(
                        JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text))).put("isError", true)
                    )
                    val group = McpToolGroups.groupOf(name, args)
                    val settings = McpBridge.stateOrNull()?.settings
                    when {
                        settings != null && !settings.mcpGroupAllowed(group) -> {
                            logActivity(name, false, elapsed(), "blocked: $group tools are off")
                            errorText("The person turned off \"$group\" tools in Seuzet MCP settings.")
                        }
                        settings != null && (group == "delete" || (settings.mcpAskEveryEdit && group != "read")) &&
                            !McpBridge.askUser(lastAgent, name, McpToolGroups.detailOf(name, args)) -> {
                            logActivity(name, false, elapsed(), "denied by person")
                            errorText("The person denied \"$name\" in Seuzet.")
                        }
                        name == "preview.render" -> {
                            val rendered = McpBridge.renderPreview(args)
                            if (rendered == null) {
                                logActivity(name, false, elapsed(), "render failed")
                                errorText("Could not render the frame. Open a project first.")
                            } else {
                                val (bytes, info) = rendered
                                logActivity(name, true, elapsed(), info)
                                ok(
                                    JSONObject().put(
                                        "content",
                                        JSONArray()
                                            .put(JSONObject().put("type", "image").put("mimeType", "image/png").put("data", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)))
                                            .put(JSONObject().put("type", "text").put("text", info)),
                                    ).put("isError", false)
                                )
                            }
                        }
                        else -> try {
                            val result = McpTools.call(name, args, appContext)
                            logActivity(name, true, elapsed(), "")
                            ok(JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", result))).put("isError", false))
                        } catch (t: Throwable) {
                            logActivity(name, false, elapsed(), t.javaClass.simpleName)
                            throw t
                        }
                    }
                }
                else -> fail(-32601, "unknown method $method")
            }
        } catch (t: Throwable) {
            fail(-32603, t.message ?: t.javaClass.simpleName)
        }
    }

    internal fun toolDefinitions(): JSONArray = JSONArray().apply {
        put(tool("scene.info", "Current project size, frame rate, duration, title, selection, layer and media counts. Call this first.", "{}"))
        put(tool("scene.xml", "The complete project XML. Read this before broad edits or when replicating a reference. Large projects may be shortened; use layer/property tools for details.", "{}"))
        put(tool("scene.apply_xml", "Replace the whole project with XML produced by scene.xml. Undoable. The XML must be a complete <scene> document.", """{"xml":{"type":"string"}}""", listOf("xml")))
        put(tool("scene.change", "Change canvas width, height, frame rate or project title. Omitted fields stay unchanged.", """{"width":{"type":"integer"},"height":{"type":"integer"},"fps":{"type":"integer"},"title":{"type":"string"}}"""))
        put(tool("layer.list", "Every layer id, label, kind, time range, parent, visibility and effect count.", "{}"))
        put(tool("layer.select", "Select a layer by id.", """{"id":{"type":"integer"}}""", listOf("id")))
        put(tool("layer.add", "Add a layer. Kind is null, camera, light, text, image, video or audio. For text pass text; for media pass uri (content://, file:// or https://).", """{"kind":{"type":"string"},"text":{"type":"string"},"uri":{"type":"string"},"label":{"type":"string"},"atMs":{"type":"number"},"durationSec":{"type":"number"}}""", listOf("kind")))
        put(tool("layer.delete", "Delete the selected layer.", "{}"))
        put(tool("layer.set", "Set a property or attribute. Properties: location, scale, rotation, opacity, tilt, size, or any element property. Attributes: label, startTime, endTime, parent, hidden, clippingMask, fillType, mediaFillMode, font, align, wrapWidth. Special: content sets text body. Values are comma-separated floats unless the attribute is text.", """{"id":{"type":"integer"},"property":{"type":"string"},"value":{"type":"string"}}""", listOf("id", "property", "value")))
        put(tool("layer.attrs", "Read all attributes of a layer.", """{"id":{"type":"integer"}}""", listOf("id")))
        put(tool("layer.reorder", "Move a layer to a new stacking index. 0 is the bottom layer.", """{"id":{"type":"integer"},"index":{"type":"integer"}}""", listOf("id", "index")))
        put(tool("keyframe.add", "Add a keyframe in milliseconds. Omit value to reuse the current property value. Easing is linear, ease, ease-in, ease-out or a cubic name.", """{"id":{"type":"integer"},"property":{"type":"string"},"timeMs":{"type":"number"},"value":{"type":"string"},"easing":{"type":"string"}}""", listOf("id", "property", "timeMs")))
        put(tool("property.list", "List a layer's transform and property values, keyframes and expressions.", """{"id":{"type":"integer"}}""", listOf("id")))
        put(tool("keyframe.list", "List all keyframes for one property.", """{"id":{"type":"integer"},"property":{"type":"string"}}""", listOf("id", "property")))
        put(tool("keyframe.remove", "Remove the keyframe nearest a time in milliseconds.", """{"id":{"type":"integer"},"property":{"type":"string"},"timeMs":{"type":"number"}}""", listOf("id", "property", "timeMs")))
        put(tool("expression.get", "Read the stored expression text for a property.", """{"id":{"type":"integer"},"property":{"type":"string"}}""", listOf("id", "property")))
        put(tool("expression.set", "Bake an expression into keyframes using the expression editor language.", """{"id":{"type":"integer"},"property":{"type":"string"},"expression":{"type":"string"}}""", listOf("id", "property", "expression")))
        put(tool("expression.eval", "Evaluate an expression at a time without editing.", """{"id":{"type":"integer"},"expression":{"type":"string"},"timeMs":{"type":"number"}}""", listOf("id", "expression")))
        put(tool("media.list", "List every media item declared by the project, including unused imports, with type, size, duration and usage count.", "{}"))
        put(tool("media.add", "Import and place an image, video or audio layer. Accepts an existing project URI, a content:// picker URI, a file:// URI or a direct https:// media URL that returns the file itself, not a sharing or HTML page. Media is copied into the project when copy is true. atMs places it at that project time; durationSec sets the layer length. kind may be auto, image, video or audio; use kind=audio to import only the audio track of a video.", """{"uri":{"type":"string"},"kind":{"type":"string"},"atMs":{"type":"number"},"durationSec":{"type":"number"},"label":{"type":"string"},"copy":{"type":"boolean"}}""", listOf("uri")))
        put(tool("media.replace", "Replace every use of one project media URI with another imported image, video or audio file, keeping layers and keyframes intact.", """{"old":{"type":"string"},"uri":{"type":"string"},"kind":{"type":"string"},"copy":{"type":"boolean"}}""", listOf("old", "uri")))
        put(tool("effect.list", "Search the effect catalogue. Returns editable parameter ids, types, defaults and ranges, plus preset names. Use effect.add to apply one.", """{"query":{"type":"string"},"category":{"type":"string"},"limit":{"type":"integer"}}"""))
        put(tool("effect.add", "Add an effect to the selected layer(s) or the given layerIds. Resolve the effect by id, key or name. properties may be a flat object of parameter values; use effect.set for animated values.", """{"effectId":{"type":"string"},"layerIds":{"type":"array","items":{"type":"integer"}},"preset":{"type":"string"},"properties":{"type":"object"}}""", listOf("effectId")))
        put(tool("effect.list_on_layer", "List the effects on a layer, their indexes and current parameter values.", """{"id":{"type":"integer"}}""", listOf("id")))
        put(tool("effect.set", "Set an effect parameter on a layer. Use t 0..1 for an effect keyframe or timeMs for project time. Omit keyframes to change the static value.", """{"id":{"type":"integer"},"index":{"type":"integer"},"name":{"type":"string"},"value":{"type":"string"},"timeMs":{"type":"number"}}""", listOf("id", "index", "name", "value")))
        put(tool("effect.remove", "Remove an effect from a layer by index.", """{"id":{"type":"integer"},"index":{"type":"integer"}}""", listOf("id", "index")))
        put(tool("time.set", "Move the playhead to a time in milliseconds.", """{"timeMs":{"type":"number"},"playing":{"type":"boolean"}}""", listOf("timeMs")))
        put(tool("preview.render", "Render the frame at timeMs (defaults: playhead) as a PNG image, largest side maxSide (default 960).", """{"timeMs":{"type":"number"},"maxSide":{"type":"integer"}}"""))
        put(tool("edit.undo", "Undo the last edit.", "{}"))
        put(tool("edit.redo", "Redo the last undone edit.", "{}"))
        put(tool("layer.duplicate", "Duplicate a layer (defaults to the selection) and select the copy.", """{"id":{"type":"integer"}}"""))
        put(tool("layer.split", "Split a layer at the playhead or at timeMs into two editable layers.", """{"id":{"type":"integer"},"timeMs":{"type":"number"}}"""))
        put(tool("layer.trim", "Trim a layer's start or end to the playhead or timeMs. edge is start or end.", """{"id":{"type":"integer"},"timeMs":{"type":"number"},"edge":{"type":"string"}}"""))
        put(tool("keyframe.clear", "Remove every keyframe from one property while keeping its current value.", """{"id":{"type":"integer"},"property":{"type":"string"}}""", listOf("id", "property")))
        put(tool("export.open", "Open the export sheet for the current project at the playhead to render video, image, audio, GIF, sequence or XML.", "{}"))
        put(tool("app.info", "App name, version, package id, MCP endpoint, permission groups and tool count. Works without an open project.", "{}"))
        put(tool("group.create", "Group layers into a new group. Pass ids, or omit them to use the multi-selection. Set empty true for an empty group. blend may be a blend mode for masking.", """{"ids":{"type":"array","items":{"type":"integer"}},"empty":{"type":"boolean"},"blend":{"type":"string"},"label":{"type":"string"}}"""))
        put(tool("group.enter", "Enter a group to edit its contents. All layer tools then address layers inside the group.", """{"id":{"type":"integer"}}""", listOf("id")))
        put(tool("group.exit", "Leave the current group. Set all true to return to the project root.", """{"all":{"type":"boolean"}}"""))
        put(tool("group.ungroup", "Ungroup a layer (defaults to the selection), keeping its children in the project.", """{"id":{"type":"integer"}}"""))
        put(tool("layer.rename", "Rename a layer's label.", """{"id":{"type":"integer"},"label":{"type":"string"}}""", listOf("id", "label")))
        put(tool("layer.hidden", "Show or hide a layer. Omit hidden to toggle it.", """{"id":{"type":"integer"},"hidden":{"type":"boolean"}}""", listOf("id")))
        put(tool("layer.lock", "Lock a layer fully (all), only its timing, or unlock it (none). Omit lock to toggle between locked and unlocked.", """{"id":{"type":"integer"},"lock":{"type":"string"}}""", listOf("id")))
        put(tool("layer.parent", "Parent a layer to another layer, or pass parentId 0/null to unparent it. Parent transforms then drive the child.", """{"id":{"type":"integer"},"parentId":{"type":"integer"}}""", listOf("id")))
        put(tool("layer.blend", "Set the layer blend mode, for example normal, multiply, screen, overlay, add or softlight.", """{"id":{"type":"integer"},"blending":{"type":"string"}}""", listOf("id", "blending")))
        put(tool("layer.fill", "Set a layer fill: none, color, media or gradient. Pass an ARGB/RGB hex color such as #ff3366 or #ccff3366.", """{"id":{"type":"integer"},"fillType":{"type":"string"},"color":{"type":"string"}}""", listOf("id")))
        put(tool("layer.attr", "Read, set or remove any raw XML attribute on a layer. Omit value to read, or pass null value to remove the attribute.", """{"id":{"type":"integer"},"name":{"type":"string"},"value":{"type":"string"}}""", listOf("id", "name")))
        put(tool("layer.select_many", "Select several layers for multi-layer edits, or clear the multi-selection with an empty ids array.", """{"ids":{"type":"array","items":{"type":"integer"}}}""", listOf("ids")))
        put(tool("layer.copy", "Copy the selected or given layers to Seuzet's clipboard.", """{"id":{"type":"integer"}}"""))
        put(tool("layer.paste", "Paste copied layers at the playhead.", "{}"))
        put(tool("layer.bounds", "World-space bounds [x1,y1,x2,y2] of a layer at a time, or at the playhead.", """{"id":{"type":"integer"},"timeMs":{"type":"number"}}""", listOf("id")))
        put(tool("text.set", "Edit a text layer's content, font, size, alignment, wrap width or fill color. Only supplied fields change.", """{"id":{"type":"integer"},"content":{"type":"string"},"font":{"type":"string"},"size":{"type":"number"},"align":{"type":"string"},"wrapWidth":{"type":"integer"},"color":{"type":"string"}}""", listOf("id")))
        put(tool("keyframe.set", "Update the value or easing of the keyframe nearest a time on one property.", """{"id":{"type":"integer"},"property":{"type":"string"},"timeMs":{"type":"number"},"value":{"type":"string"},"easing":{"type":"string"}}""", listOf("id", "property", "timeMs")))
        put(tool("keyframe.move", "Move the keyframe nearest fromMs to toMs on one property.", """{"id":{"type":"integer"},"property":{"type":"string"},"fromMs":{"type":"number"},"toMs":{"type":"number"}}""", listOf("id", "property", "fromMs", "toMs")))
        put(tool("keyframe.easing", "Set the easing of the keyframe nearest a time: linear, ease, ease-in, ease-out, bounce, elastic or a cubicBezier string.", """{"id":{"type":"integer"},"property":{"type":"string"},"timeMs":{"type":"number"},"easing":{"type":"string"}}""", listOf("id", "property", "timeMs", "easing")))
        put(tool("bookmark.list", "List all timeline bookmarks in milliseconds with their frame numbers.", "{}"))
        put(tool("bookmark.toggle", "Add or remove a bookmark at a time, or at the playhead.", """{"timeMs":{"type":"number"}}"""))
        put(tool("bookmark.clear", "Remove every bookmark from the project.", "{}"))
        put(tool("effect.move", "Move an effect to another position in the layer's effect stack.", """{"id":{"type":"integer"},"from":{"type":"integer"},"to":{"type":"integer"}}""", listOf("id", "from", "to")))
        put(tool("effect.duplicate", "Duplicate an effect on a layer, keeping all its values and keyframes.", """{"id":{"type":"integer"},"index":{"type":"integer"}}""", listOf("id", "index")))
        put(tool("scene.attr", "Read, set or remove a raw attribute on the scene root. Omit value to read; pass null to remove.", """{"name":{"type":"string"},"value":{"type":"string"}}""", listOf("name")))
        put(tool("scene.fonts", "List fonts used by the project and whether each one is installed locally.", "{}"))
        put(tool("fonts.install", "Download every missing font used by the project and wait until the rebuilt text layout is applied. Returns the fonts that are still missing.", "{}"))
        put(tool("project.save", "Save the project to disk immediately and flush pending saves.", "{}"))
        put(tool("effect.catalog", "The complete installed effect catalogue, including every category and imported pack. Paged so thousands of effects are readable. Returns id, key, name, category and parameter count; use effect.info for full parameters.", """{"category":{"type":"string"},"query":{"type":"string"},"offset":{"type":"integer"},"limit":{"type":"integer"}}"""))
        put(tool("effect.categories", "Every effect category with its display name and exact effect count. Use these keys with effect.catalog.", "{}"))
        put(tool("effect.info", "Full details for one effect: description, origin, category, presets, shortcuts and every editable parameter with type, default, range, step, unit and choice options.", """{"effectId":{"type":"string"}}""", listOf("effectId")))
        put(tool("asset.roots", "List the app's asset folders (project media, projects, effects, fonts, templates, presets, recovery, models, plugins, extensions, tools, brushes, downloads, image library, online audio, AI) with file counts and sizes.", "{}"))
        put(tool("asset.list", "Browse files in one asset root. path is relative to the root; recursive lists subfolders. Returns name, relative path, size, modified time and type.", """{"root":{"type":"string"},"path":{"type":"string"},"recursive":{"type":"boolean"},"limit":{"type":"integer"}}"""))
        put(tool("asset.import", "Copy a content://, file:// or direct https:// file into an asset folder without placing it on the timeline. Root is project-media (default) or ai. Returns the stored file URI, ready for media.add.", """{"uri":{"type":"string"},"root":{"type":"string"},"name":{"type":"string"},"overwrite":{"type":"boolean"}}""", listOf("uri")))
        put(tool("asset.remove", "Delete one file from a media asset folder (project-media, ai, downloader, image-library, online-audio or tool-data). Files still used by the open project are refused. This cannot be undone.", """{"root":{"type":"string"},"path":{"type":"string"}}""", listOf("root", "path")))
        put(tool("project.list", "Every saved project and element in the library, including damaged files, with size, duration, frame rate, modified time and which one is open.", """{"includeDamaged":{"type":"boolean"}}"""))
        put(tool("project.info", "Read a saved project by id without opening it: dimensions, duration, layer/effect/media counts, versions and file size.", """{"id":{"type":"string"}}""", listOf("id")))
        put(tool("project.create", "Create a new empty project and save it to the library. Set open true to switch the editor to it.", """{"title":{"type":"string"},"width":{"type":"integer"},"height":{"type":"integer"},"fps":{"type":"integer"},"bgColor":{"type":"string"},"open":{"type":"boolean"}}"""))
        put(tool("project.duplicate", "Duplicate a saved project with all its media, then optionally open the copy.", """{"id":{"type":"string"},"open":{"type":"boolean"}}""", listOf("id")))
        put(tool("project.rename", "Change the title of a saved project, or of the open project when id is omitted.", """{"id":{"type":"string"},"title":{"type":"string"}}""", listOf("title")))
        put(tool("project.versions", "List the automatic version history of a saved project, newest first, with timestamps in milliseconds.", """{"id":{"type":"string"}}"""))
        put(tool("project.restore", "Restore a saved project version by time from project.versions. The current state is snapshotted first; the editor reloads when restoring the open project.", """{"id":{"type":"string"},"time":{"type":"integer"}}""", listOf("time")))
        put(tool("project.delete", "Delete a saved project, its media and versions. Never deletes the project that is currently open. Cannot be undone.", """{"id":{"type":"string"}}""", listOf("id")))
        put(tool("project.open", "Switch the editor to another saved project. The current project is flushed first; the call returns before the new project finishes loading.", """{"id":{"type":"string"}}""", listOf("id")))
        put(tool("library.presets", "List saved layer presets in the library with title, size and duration. Apply them from the presets screen.", "{}"))
        put(tool("library.templates", "List installed templates with title, size, duration and layer count. Use project.create with a template recipe or open one from the home screen.", "{}"))
        put(tool("app.settings", "Read playback and preview settings: previewQuality, backgroundPreview, fullMotionBlur, useProxies, pixelMode, gridMode, cameraMode, soloMode.", "{}"))
        put(tool("app.setting", "Change one playback or preview setting. Names are the same as app.settings.", """{"name":{"type":"string"},"value":{"type":"string"}}""", listOf("name", "value")))
    }

    private fun tool(name: String, description: String, properties: String, required: List<String> = emptyList()) =
        JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject(properties)).put("required", JSONArray(required)))

    fun catalog(): List<Pair<String, String>> = toolDefinitions().let { list ->
        (0 until list.length()).map { i -> list.getJSONObject(i).let { it.getString("name") to it.getString("description") } }
    }

    internal fun context(): Context? = appContext
}

/** AureaMCP-style permission groups over Seuzet's tool catalogue. */
internal object McpToolGroups {
    val groups = listOf("read", "edit", "media", "device_media", "delete")

    fun groupOf(name: String, args: JSONObject): String = when (name) {
        "layer.delete", "keyframe.remove", "keyframe.clear", "effect.remove", "asset.remove", "project.delete" -> "delete"
        "media.add" -> if (args.optString("uri").startsWith("http")) "media" else "device_media"
        "media.replace", "fonts.install", "asset.import" -> "media"
        "scene.info", "scene.xml", "layer.list", "layer.attrs", "property.list", "keyframe.list",
        "expression.get", "expression.eval", "media.list", "effect.list", "effect.list_on_layer",
        "effect.catalog", "effect.categories", "effect.info", "asset.roots", "asset.list",
        "project.list", "project.info", "project.versions", "library.presets", "library.templates",
        "time.set", "preview.render", "app.info", "app.settings", "bookmark.list", "scene.fonts", "layer.bounds" -> "read"
        else -> "edit"
    }

    fun detailOf(name: String, args: JSONObject): String = when (name) {
        "layer.delete" -> "Delete the selected layer"
        "keyframe.remove" -> "Remove a keyframe at ${args.opt("timeMs") ?: "?"}ms on layer ${args.opt("id") ?: "?"}"
        "effect.remove" -> "Remove effect ${args.opt("index") ?: "?"} from layer ${args.opt("id") ?: "?"}"
        "group.ungroup" -> "Ungroup layer ${args.opt("id") ?: "the selection"}"
        "bookmark.clear" -> "Remove every timeline bookmark"
        else -> args.toString().take(300)
    }
}

object McpBridge {
    @Volatile private var current: EditorState? = null
    @Volatile private var appContext: Context? = null
    private val main = Handler(Looper.getMainLooper())

    fun attach(state: EditorState, context: Context? = null) {
        current = state
        if (context != null) appContext = context.applicationContext
    }

    fun detach(state: EditorState) {
        if (current === state) {
            current = null
            appContext = null
        }
    }

    internal fun context(): Context? = appContext

    fun stateOrNull(): EditorState? = current

    /** Asks the person to approve a gated call; denies after 85 s (AureaMCP-style). */
    fun askUser(agent: String, tool: String, detail: String): Boolean {
        val state = current ?: return false
        val ask = McpAsk(agent, tool, detail)
        main.post { state.mcpAsk = ask }
        val answered = ask.latch.await(85, TimeUnit.SECONDS)
        if (state.mcpAsk === ask) state.mcpAsk = null
        return answered && ask.approved
    }

    /** Renders one preview frame to PNG bytes (preview.render tool). */
    fun renderPreview(args: JSONObject): Pair<ByteArray, String>? = onMain { state ->
        val scene = state.scene
        val timeMs = args.optInt("timeMs", state.timeMs)
        val maxSide = args.optInt("maxSide", 960).coerceIn(64, 1920)
        val scale = minOf(1f, maxSide / maxOf(scene.width, scene.height).coerceAtLeast(1).toFloat())
        val w = (scene.width * scale).roundToInt().coerceAtLeast(1)
        val h = (scene.height * scale).roundToInt().coerceAtLeast(1)
        val file = File.createTempFile("schnitt-mcp-frame", ".png")
        try {
            val okRender = runBlocking { state.engine.stillPng(scene, timeMs, w, h, file) }
            if (okRender && file.length() > 0) file.readBytes() to "Frame at ${timeMs}ms (${w}x${h})" else null
        } finally {
            file.delete()
        }
    }

    fun <T> onMain(block: (EditorState) -> T): T {
        val state = current ?: error("Open a project first: the editor is not attached")
        if (Looper.myLooper() == Looper.getMainLooper()) return block(state)
        var result: Result<T>? = null
        val latch = CountDownLatch(1)
        main.post { result = runCatching { block(state) }; latch.countDown() }
        check(latch.await(120, TimeUnit.SECONDS)) { "editor did not answer" }
        return result!!.getOrThrow()
    }
}

internal object McpTools {
    fun call(name: String, args: JSONObject, context: Context? = null): String = when (name) {
        "scene.info" -> McpBridge.onMain { state ->
            val s = state.scene
            JSONObject().put("projectId", state.projectId).put("title", s.title)
                .put("width", s.width).put("height", s.height).put("fps", s.fps)
                .put("durationMs", s.totalTime).put("layers", s.layers.size).put("media", s.media.size)
                .put("effects", s.layers.sumOf { it.effects.size })
                .put("selectedId", state.selectedId ?: JSONObject.NULL)
                .put("timeMs", state.timeMs).put("playing", state.playing)
                .put("inGroup", state.inGroup).put("groupPath", JSONArray(state.groupPath)).toString(2)
        }
        "scene.xml" -> McpBridge.onMain { state ->
            val xml = state.scene.toXml()
            if (xml.length <= 1_500_000) xml else
                "PROJECT XML IS TOO LARGE TO SEND IN ONE CALL. Use layer.list, layer.attrs, property.list and effect.list_on_layer for targeted inspection.\n" + xml.take(1_500_000)
        }
        "scene.apply_xml" -> McpBridge.onMain { state ->
            val scene = Scene.parse(args.getString("xml"))
            state.edit("mcp-xml") { scene }
            "applied ${scene.layers.size} layers and ${scene.media.size} media items"
        }
        "scene.change" -> McpBridge.onMain { state ->
            var scene = state.scene
            val width = args.optInt("width", scene.width)
            val height = args.optInt("height", scene.height)
            val fps = args.optInt("fps", scene.fps)
            val bgColor = args.optString("bgColor").takeIf { it.isNotBlank() }?.let { colourOf(it) } ?: scene.bgColor
            if (width != scene.width || height != scene.height || fps != scene.fps || bgColor != scene.bgColor) {
                state.changeSettings(width.coerceIn(16, 16384), height.coerceIn(16, 16384), fps.coerceIn(1, 9999), bgColor)
            }
            var attrs = 0
            if (args.has("title")) {
                val title = args.getString("title").take(120)
                state.edit("mcp-title") { it.withTitle(title) }
                attrs++
            }
            val depthOrder = args.optBoolean("depthOrder", scene.depthOrder)
            val precompose = args.optString("precompose", scene.precompose)
            val retime = args.optString("retime", scene.retime)
            if (depthOrder != scene.depthOrder || precompose != scene.precompose || retime != scene.retime) {
                state.edit("mcp-scene-attrs") { current ->
                    Scene(current.node
                        .with("depthOrder", if (depthOrder) "true" else null)
                        .with("precompose", precompose.takeUnless { it == "dynamicResolution" })
                        .with("retime", retime.takeUnless { it == "off" }))
                }
                attrs++
            }
            "changed project" + if (attrs > 0 || bgColor != scene.bgColor) "" else " (nothing to change)"
        }
        "layer.list" -> McpBridge.onMain { state ->
            JSONArray().apply {
                for (l in state.scene.layers) put(JSONObject().put("id", l.id).put("label", l.label).put("kind", l.kind)
                    .put("start", l.startTime).put("end", l.endTime).put("selected", l.id == state.selectedId)
                    .put("chosen", l.id in MultiSelect.ids)
                    .put("parent", l.node["parent"]?.toLongOrNull() ?: JSONObject.NULL).put("hidden", l.hidden)
                    .put("effects", l.effects.size))
            }.toString(2)
        }
        "layer.select" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            require(state.scene.layer(id) != null) { "no layer $id" }
            state.selectedId = id
            "selected $id"
        }
        "layer.add" -> McpBridge.onMain { state ->
            val kind = args.optString("kind", "null")
            when (kind) {
                "camera" -> state.addCamera()
                "light" -> state.addLight()
                "text" -> {
                    state.addText()
                    val id = state.selectedId
                    if (id != null) {
                        val text = args.optString("text", "")
                        state.edit("mcp-text") { s ->
                            var next = s.update(id) { it.withContent(text) }
                            val label = args.optString("label", "")
                            if (label.isNotBlank()) next = next.update(id) { it.copy(node = it.node.with("label", label.take(120))) }
                            next
                        }
                    }
                }
                "image", "video", "audio" -> return@onMain mediaAdd(state, args, context, kind)
                else -> state.addNull()
            }
            "added $kind"
        }
        "layer.delete" -> McpBridge.onMain { state -> state.deleteSelected(); "deleted" }
        "layer.set" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            val property = args.getString("property")
            val value = args.getString("value")
            val layer = state.scene.layer(id) ?: error("no layer $id")
            when (property) {
                "content" -> state.edit("mcp-content") { s -> s.update(id) { it.withContent(value) } }
                "label", "startTime", "endTime", "parent", "hidden", "clippingMask", "fillType", "mediaFillMode", "font", "align", "wrapWidth" -> {
                    state.edit("mcp-attr") { s -> s.update(id) { it.copy(node = it.node.with(property, value.takeIf { property != "parent" } ?: value)) } }
                }
                "size" -> if (layer.kind == "text") state.edit("mcp-attr") { s -> s.update(id) { it.copy(node = it.node.with("size", value)) } }
                else -> {
                    val ref = refOf(layer, property)
                    require(layer.element(ref) != null) { "no property $property" }
                    val values = floats(value)
                    state.edit("mcp-set") { s -> s.update(id) { it.withValue(ref, formatFloats(values)) } }
                }
            }
            "set $property"
        }
        "layer.attrs" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            JSONObject(layer.node.attrs).toString(2)
        }
        "layer.reorder" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            require(state.scene.layer(id) != null) { "no layer $id" }
            val index = args.getInt("index")
            state.edit("mcp-reorder") { it.reorder(id, index.coerceAtLeast(0)) }
            "reordered $id to $index"
        }
        "property.list" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            JSONArray().apply {
                for (ref in listOf(PropRef.Location, PropRef.Scale, PropRef.Rotation, PropRef.Opacity, PropRef.Tilt)) {
                    val element = layer.element(ref) ?: continue
                    put(JSONObject().put("property", ref.name).put("value", element["value"]).put("keyframes", element.keyframes.size)
                        .put("expression", element.children.firstOrNull { it.name == "expression" }?.get("value") ?: JSONObject.NULL))
                }
                for (node in layer.node.children) if (node.name == "property") put(JSONObject().put("property", node["name"]).put("value", node["value"])
                    .put("keyframes", node.keyframes.size).put("expression", node.children.firstOrNull { it.name == "expression" }?.get("value") ?: JSONObject.NULL))
            }.toString(2)
        }
        "keyframe.add" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            val property = args.getString("property")
            val layer = state.scene.layer(id) ?: error("no layer $id")
            val ref = refOf(layer, property)
            val element = layer.element(ref) ?: error("no property $property")
            val span = (layer.endTime - layer.startTime).coerceAtLeast(1)
            val t = ((args.getDouble("timeMs") - layer.startTime) / span).toFloat().coerceIn(0f, 1f)
            val value = args.optString("value").ifBlank { element["value"] ?: "0" }
            val keys = element.keyframes.filter { kotlin.math.abs(it.t - t) > 1e-5f } + Keyframe(t, value, args.optString("easing", "linear"))
            state.edit("mcp-key") { s -> s.update(id) { it.withElement(ref, element.withKeyframes(keys.sortedBy { k -> k.t })) } }
            "keyframe $property at $t"
        }
        "keyframe.list" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val ref = refOf(layer, args.getString("property"))
            JSONArray().apply { layer.element(ref)?.keyframes?.forEach { put(JSONObject().put("t", it.t).put("value", it.v).put("easing", it.e ?: "linear")) } }.toString(2)
        }
        "keyframe.remove" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val property = args.getString("property")
            val ref = refOf(layer, property)
            val element = layer.element(ref) ?: error("no property $property")
            val span = (layer.endTime - layer.startTime).coerceAtLeast(1)
            val t = ((args.getDouble("timeMs") - layer.startTime) / span).toFloat()
            val nearest = element.keyframes.minByOrNull { kotlin.math.abs(it.t - t) } ?: error("no keyframes")
            val keys = element.keyframes.filter { it !== nearest }
            state.edit("mcp-key-remove") { sc -> sc.update(layer.id) { it.withElement(ref, element.withKeyframes(keys)) } }
            "removed keyframe at ${nearest.t}"
        }
        "expression.get" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            layer.expressionText(refOf(layer, args.getString("property"))) ?: ""
        }
        "expression.set" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val property = args.getString("property")
            state.edit("mcp-expression") { it.bakeExpression(layer.id, refOf(layer, property), args.getString("expression"), property) }
            "baked $property"
        }
        "expression.eval" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val ms = args.optDouble("timeMs", state.timeMs.toDouble())
            val span = (layer.endTime - layer.startTime).coerceAtLeast(1)
            val t = ((ms - layer.startTime) / span).toFloat().coerceIn(0f, 1f)
            Expressions.parts(args.getString("expression")).mapIndexed { i, part ->
                Expressions.evaluate(part, (ms - layer.startTime).toFloat() / 1000f, t, state.scene.frameAt(ms.toInt()), state.scene.fps,
                    state.scene.width, state.scene.height, i, 0f)
            }.joinToString(",")
        }
        "media.list" -> McpBridge.onMain { state ->
            val uses = state.scene.media.associate { media -> media.uri to state.scene.layers.count { media.uri in it.node.mediaUris() } }
            JSONArray().apply {
                for (media in state.scene.media) put(JSONObject().put("uri", media.uri).put("title", media.title).put("type", media.type)
                    .put("size", media.size).put("duration", media.duration).put("width", media.width).put("height", media.height)
                    .put("uses", uses[media.uri] ?: 0).put("missing", state.scene.isMissing(media.uri)))
            }.toString(2)
        }
        "media.add" -> mediaAdd(McpBridge.onMain { it }, args, context, args.optString("kind", "auto"))
        "media.replace" -> mediaReplace(McpBridge.onMain { it }, args, context)
        "asset.roots" -> McpBridge.onMain { state -> assetRoots(state, context ?: McpBridge.context() ?: error("No editor context available")) }
        "asset.list" -> McpBridge.onMain { state -> assetList(state, args, context ?: McpBridge.context() ?: error("No editor context available")) }
        "asset.import" -> assetImport(McpBridge.onMain { it }, args, context)
        "asset.remove" -> McpBridge.onMain { state -> assetRemove(state, args, context ?: McpBridge.context() ?: error("No editor context available")) }
        "effect.list" -> effectList(args, context)
        "effect.catalog" -> effectCatalog(args, context)
        "effect.categories" -> effectCategories(context)
        "effect.info" -> effectInfo(args, context)
        "effect.add" -> effectAdd(McpBridge.onMain { it }, args, context)
        "effect.list_on_layer" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            JSONArray().apply {
                layer.effects.forEachIndexed { index, effect ->
                    put(JSONObject().put("index", index).put("id", effect["id"]).put("properties", JSONObject().apply {
                        for (p in effect.children.filter { it.name == "property" }) put(p["name"].orEmpty(), p["value"])
                    }))
                }
            }.toString(2)
        }
        "effect.set" -> effectSet(McpBridge.onMain { it }, args)
        "effect.remove" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val index = args.getInt("index")
            require(index in layer.effects.indices) { "no effect $index" }
            state.edit("mcp-effect-remove") { s -> s.update(layer.id) { it.removeEffect(index) } }
            "removed effect $index"
        }
        "group.create" -> McpBridge.onMain { state ->
            val label = args.optString("label", "")
            if (args.optBoolean("empty", false)) state.addEmptyGroup()
            else {
                val ids = if (args.has("ids")) {
                    val a = args.getJSONArray("ids")
                    (0 until a.length()).map { a.getLong(it) }.toSet()
                } else state.chosenLayers.map { it.id }.toSet()
                require(ids.isNotEmpty()) { "pass ids or select layers first" }
                state.groupLayers(ids, args.optString("blend").takeIf { it.isNotBlank() })
            }
            val id = state.selectedId ?: error("could not create the group")
            require(state.scene.layer(id)?.kind == "embedScene") { "those layers could not be grouped" }
            if (label.isNotBlank()) state.renameLayer(id, label.take(120))
            "created group $id"
        }
        "group.enter" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            val layer = state.scene.layer(id) ?: error("no layer $id")
            require(layer.isPlainGroup) { "layer $id is not a group" }
            state.selectedId = id
            state.enterGroup(id)
            require(state.groupPath.lastOrNull() == id) { "could not enter group $id (it may be locked)" }
            JSONObject().put("groupPath", JSONArray(state.groupPath)).put("timeMs", state.timeMs).put("durationMs", state.scene.totalTime).toString(2)
        }
        "group.exit" -> McpBridge.onMain { state ->
            if (args.optBoolean("all", false)) state.leaveGroups() else state.exitGroup()
            JSONObject().put("groupPath", JSONArray(state.groupPath)).put("timeMs", state.timeMs).toString(2)
        }
        "group.ungroup" -> McpBridge.onMain { state ->
            args.optLong("id", -1L).takeIf { it > 0L }?.let { id ->
                require(state.scene.layer(id) != null) { "no layer $id" }
                state.selectedId = id
            }
            require(state.ungroupSelected()) { "select a group to ungroup" }
            "ungrouped"
        }
        "layer.rename" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            require(state.scene.layer(id) != null) { "no layer $id" }
            state.renameLayer(id, args.getString("label").take(120))
            "renamed $id"
        }
        "layer.hidden" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            val layer = state.scene.layer(id) ?: error("no layer $id")
            val hidden = if (args.has("hidden")) args.getBoolean("hidden") else !layer.hidden
            if (args.has("hidden")) state.edit("mcp-hidden") { s -> s.update(id) { it.withHidden(hidden) } }
            else state.toggleHidden(id)
            "layer $id is now ${if (hidden) "hidden" else "visible"}"
        }
        "layer.lock" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            val layer = state.scene.layer(id) ?: error("no layer $id")
            val lock = if (args.has("lock")) args.getString("lock").takeUnless { it.equals("none", true) || it.isBlank() }
                else if (layer.locked || layer.timingLocked) null else "all"
            state.setLock(id, lock?.let { if (it == "timing") "timing" else "all" })
            "lock " + (lock ?: "off")
        }
        "layer.parent" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            require(state.scene.layer(id) != null) { "no layer $id" }
            val parent = args.optLong("parentId", 0L).takeIf { it > 0L }
            state.selectedId = id
            state.setParent(parent)
            "parented $id to ${parent ?: "root"}"
        }
        "layer.blend" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            require(state.scene.layer(id) != null) { "no layer $id" }
            state.edit("mcp-blend") { s -> s.update(id) { it.withBlend(args.getString("blending")) } }
            "set blending"
        }
        "layer.fill" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            require(state.scene.layer(id) != null) { "no layer $id" }
            val type = args.optString("fillType", "color")
            val color = args.optString("color").takeIf { it.isNotBlank() }?.let(::colourOf)
            state.edit("mcp-fill") { s -> s.update(id) { it.withFill(type, color) } }
            "fill $type" + (color?.let { " #" + "%08x".format(it) } ?: "")
        }
        "layer.attr" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            val layer = state.scene.layer(id) ?: error("no layer $id")
            val name = args.getString("name")
            if (!args.has("value")) layer.node[name] ?: ""
            else {
                val value = if (args.isNull("value")) null else args.getString("value")
                state.edit("mcp-attr-raw") { s -> s.update(id) { it.copy(node = it.node.with(name, value)) } }
                if (value == null) "removed $name" else "set $name"
            }
        }
        "layer.select_many" -> McpBridge.onMain { state ->
            val a = args.getJSONArray("ids")
            val ids = (0 until a.length()).map { a.getLong(it) }.filter { state.scene.layer(it) != null }.toSet()
            MultiSelect.ids = ids
            MultiSelect.active = ids.isNotEmpty()
            if (ids.isNotEmpty()) state.selectedId = ids.first()
            "selected ${ids.size} layer(s)"
        }
        "layer.copy" -> McpBridge.onMain { state ->
            args.optLong("id", -1L).takeIf { it > 0L }?.let { id ->
                require(state.scene.layer(id) != null) { "no layer $id" }
                MultiSelect.clear()
                state.selectedId = id
            }
            state.copySelected()
            "copied"
        }
        "layer.paste" -> McpBridge.onMain { state ->
            require(state.canPaste) { "copy a layer first" }
            state.pasteLayer()
            "pasted at ${state.timeMs}ms"
        }
        "layer.bounds" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            require(state.scene.layer(id) != null) { "no layer $id" }
            val ms = args.optDouble("timeMs", state.timeMs.toDouble()).toInt()
            val bounds = runBlocking { state.engine.layerBounds(id, ms) } ?: error("no bounds at ${ms}ms")
            JSONArray(bounds.toList()).toString()
        }
        "text.set" -> McpBridge.onMain { state ->
            val id = args.getLong("id")
            val layer = state.scene.layer(id) ?: error("no layer $id")
            require(layer.kind == "text") { "layer $id is not text" }
            val color = args.optString("color").takeIf { it.isNotBlank() }?.let(::colourOf)
            state.edit("mcp-text") { s ->
                s.update(id) { current ->
                    var next = current
                    if (args.has("content")) next = next.withContent(args.getString("content"))
                    if (args.has("font")) next = next.withFont(args.getString("font"))
                    if (args.has("size")) next = next.withTextSize(args.getDouble("size").toFloat())
                    if (args.has("align")) next = next.withTextAlign(args.getString("align"))
                    if (args.has("wrapWidth")) next = next.withWrapWidth(args.getInt("wrapWidth"))
                    if (color != null) next = next.withFill(next.fillType.takeUnless { it == "none" } ?: "color", color)
                    next
                }
            }
            val font = args.optString("font").takeIf { it.isNotBlank() }
            if (font != null) {
                state.engine.setScene(state.project)
                // Download the font off the main thread, then ask the engine
                // to render again so the new face shows up right away.
                val engine = state.engine
                Thread {
                    runCatching { runBlocking(Dispatchers.IO) { engine.fonts?.resolve(font, download = true) } }
                    runCatching { McpBridge.onMain { s -> s.engine.setScene(s.project) } }
                }.apply { isDaemon = true }.start()
            }
            "updated text"
        }
        "keyframe.set" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val property = args.getString("property")
            val ref = refOf(layer, property)
            val element = layer.element(ref) ?: error("no property $property")
            val span = (layer.endTime - layer.startTime).coerceAtLeast(1)
            val t = ((args.getDouble("timeMs") - layer.startTime) / span).toFloat()
            val nearest = element.keyframes.indices.minByOrNull { kotlin.math.abs(element.keyframes[it].t - t) } ?: error("no keyframes")
            val keys = element.keyframes.toMutableList()
            val old = keys[nearest]
            keys[nearest] = old.copy(
                v = if (args.has("value")) args.getString("value") else old.v,
                e = if (args.has("easing")) args.getString("easing") else old.e,
            )
            state.edit("mcp-key-set") { s -> s.update(layer.id) { it.withElement(ref, element.withKeyframes(keys)) } }
            "updated keyframe at ${old.t}"
        }
        "keyframe.move" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val property = args.getString("property")
            val ref = refOf(layer, property)
            val element = layer.element(ref) ?: error("no property $property")
            val span = (layer.endTime - layer.startTime).coerceAtLeast(1)
            fun timeOf(ms: Double) = ((ms - layer.startTime) / span).toFloat().coerceIn(0f, 1f)
            val from = timeOf(args.getDouble("fromMs"))
            val to = timeOf(args.getDouble("toMs"))
            val keys = element.keyframes.toMutableList()
            val nearest = keys.indices.minByOrNull { kotlin.math.abs(keys[it].t - from) } ?: error("no keyframes")
            keys[nearest] = keys[nearest].copy(t = to)
            state.edit("mcp-key-move") { s -> s.update(layer.id) { it.withElement(ref, element.withKeyframes(keys.sortedBy { k -> k.t })) } }
            "moved keyframe to $to"
        }
        "keyframe.easing" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val property = args.getString("property")
            val ref = refOf(layer, property)
            val element = layer.element(ref) ?: error("no property $property")
            val span = (layer.endTime - layer.startTime).coerceAtLeast(1)
            val t = ((args.getDouble("timeMs") - layer.startTime) / span).toFloat()
            val keys = element.keyframes.toMutableList()
            val nearest = keys.indices.minByOrNull { kotlin.math.abs(keys[it].t - t) } ?: error("no keyframes")
            keys[nearest] = keys[nearest].copy(e = args.getString("easing"))
            state.edit("mcp-key-easing") { s -> s.update(layer.id) { it.withElement(ref, element.withKeyframes(keys)) } }
            "set easing at ${keys[nearest].t}"
        }
        "bookmark.list" -> McpBridge.onMain { state ->
            val scene = state.scene
            JSONArray().apply {
                for (ms in scene.bookmarks) put(JSONObject().put("timeMs", ms).put("frame", scene.frameAt(ms)))
            }.toString(2)
        }
        "bookmark.toggle" -> McpBridge.onMain { state ->
            val frame = state.scene.frameAt(args.optDouble("timeMs", state.timeMs.toDouble()).toInt())
            state.edit("mcp-bookmark") { it.withBookmarkToggled(frame) }
            "bookmarks: ${state.scene.bookmarks.size}"
        }
        "bookmark.clear" -> McpBridge.onMain { state ->
            state.edit("mcp-bookmark-clear") { it.withoutBookmarks() }
            "bookmarks cleared"
        }
        "effect.move" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val from = args.getInt("from")
            val to = args.getInt("to")
            require(from in layer.effects.indices && to in layer.effects.indices) { "effect index out of range" }
            state.edit("mcp-effect-move") { s -> s.update(layer.id) { it.moveEffect(from, to) } }
            "moved effect $from to $to"
        }
        "effect.duplicate" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val index = args.getInt("index")
            require(index in layer.effects.indices) { "no effect $index" }
            state.edit("mcp-effect-copy") { s -> s.update(layer.id) { it.duplicateEffect(index) } }
            "duplicated effect $index"
        }
        "scene.attr" -> McpBridge.onMain { state ->
            val name = args.getString("name")
            if (!args.has("value")) state.scene.node[name] ?: ""
            else {
                val value = if (args.isNull("value")) null else args.getString("value")
                state.edit("mcp-scene-attr") { Scene(it.node.with(name, value)) }
                if (value == null) "removed $name" else "set $name"
            }
        }
        "scene.fonts" -> McpBridge.onMain { state ->
            JSONArray().apply {
                for (name in state.project.fontNames()) put(JSONObject().put("name", name)
                    .put("installed", state.engine.fonts?.localFile(name) != null))
            }.toString(2)
        }
        "fonts.install" -> {
            val library = McpBridge.onMain { it.engine.fonts } ?: error("font library unavailable")
            val missing = McpBridge.onMain { state -> runBlocking(Dispatchers.IO) { library.missing(state.project) } }
            if (missing.isEmpty()) "all fonts are installed"
            else {
                // Drive the same overlay/state path as opening a project and
                // tapping Download, instead of a detached thread that could
                // never invalidate the prepared text cache.
                McpBridge.onMain { state ->
                    state.downloadFonts?.invoke(false) ?: error("the editor is still opening; try again")
                }
                val deadline = System.currentTimeMillis() + 180_000
                while (System.currentTimeMillis() < deadline && McpBridge.onMain { s -> s.fontsDownloading || s.fontsApplying }) {
                    Thread.sleep(200)
                }
                val remaining = McpBridge.onMain { state -> runBlocking(Dispatchers.IO) { library.missing(state.project) } }
                if (remaining.isEmpty()) "installed ${missing.size} font(s)"
                else "downloaded ${missing.size - remaining.size} of ${missing.size}; still missing: ${remaining.joinToString(", ").take(200)}" +
                    (library.lastError?.let { " ($it)" } ?: "")
            }
        }
        "project.save" -> McpBridge.onMain { state ->
            state.saver.commit(state.project)
            state.saver.flush()
            "saved"
        }
        "project.list" -> McpBridge.onMain { state ->
            val includeDamaged = args.optBoolean("includeDamaged", true)
            JSONArray().apply {
                for (info in state.store.list(includeDamaged)) put(JSONObject()
                    .put("id", info.id).put("title", info.title).put("width", info.width).put("height", info.height)
                    .put("fps", info.fps).put("durationMs", info.durationMs).put("sizeBytes", info.sizeBytes)
                    .put("modified", info.modified).put("isElement", info.isElement).put("damaged", info.damaged)
                    .put("current", info.id == state.projectId)
                    .put("thumbnail", info.thumbnail?.let { "file://${it.absolutePath}" } ?: JSONObject.NULL))
            }.toString(2)
        }
        "project.info" -> McpBridge.onMain { state -> projectInfo(state, args) }
        "project.create" -> McpBridge.onMain { state ->
            val title = args.optString("title", "Untitled").take(120)
            val scene = Scene.create(
                title, args.optInt("width", 1080).coerceIn(16, 16_384),
                args.optInt("height", 1920).coerceIn(16, 16_384), args.optInt("fps", 30).coerceIn(1, 240),
                parseColor(args.optString("bgColor", "#ff000000")) ?: 0,
            )
            val id = state.store.create(scene)
            val open = args.optBoolean("open", false)
            if (open) state.openProject?.invoke(id) ?: error("Open the editor before asking it to switch projects")
            JSONObject().put("id", id).put("title", title).put("opening", open).toString(2)
        }
        "project.duplicate" -> McpBridge.onMain { state ->
            val source = args.optString("id", state.projectId)
            val copy = state.store.duplicate(source) ?: error("no readable project $source")
            val open = args.optBoolean("open", false)
            if (open) state.openProject?.invoke(copy) ?: error("Open the editor before asking it to switch projects")
            JSONObject().put("id", copy).put("source", source).put("opening", open).toString(2)
        }
        "project.rename" -> McpBridge.onMain { state ->
            val title = args.getString("title").trim().take(120)
            require(title.isNotEmpty()) { "title cannot be empty" }
            val id = args.optString("id", "").takeIf { it.isNotBlank() }
            if (id == null || id == state.projectId) {
                state.edit("mcp-project-title") { it.withTitle(title) }
                "renamed the open project"
            } else {
                val scene = state.store.load(id) ?: error("no readable project $id")
                state.store.save(id, scene.withTitle(title))
                "renamed $id"
            }
        }
        "project.versions" -> McpBridge.onMain { state ->
            val id = args.optString("id", state.projectId)
            JSONArray().apply {
                for (version in state.store.versions.list(id)) put(JSONObject()
                    .put("time", version.time).put("date", java.util.Date(version.time).toString())
                    .put("sizeBytes", version.file.length()).put("hasThumbnail", version.thumbnail.exists()))
            }.toString(2)
        }
        "project.restore" -> McpBridge.onMain { state ->
            val id = args.optString("id", state.projectId)
            val time = args.getLong("time")
            val version = state.store.versions.list(id).firstOrNull { it.time == time }
                ?: error("no version $time for project $id")
            val current = id == state.projectId
            if (current) {
                state.playing = false
                state.commitTyping()
                state.saver.commit(state.project)
                state.saver.flush().get()
            }
            state.store.restore(id, version)
            if (current) state.openProject?.invoke(id) ?: error("Open the editor before restoring its project")
            "restored ${if (current) "the open project" else id} to $time" + if (current) "; reloading" else ""
        }
        "project.delete" -> McpBridge.onMain { state ->
            val id = args.getString("id")
            require(id != state.projectId) { "Close the project before deleting it" }
            require(state.store.exists(id)) { "no project $id" }
            state.store.delete(id, (context ?: McpBridge.context())?.getExternalFilesDir(null)?.resolve("ai"))
            "deleted project $id"
        }
        "project.open" -> McpBridge.onMain { state ->
            val id = args.getString("id")
            require(state.store.exists(id)) { "no project $id" }
            if (id == state.projectId) "already open" else {
                state.openProject?.invoke(id) ?: error("Open the editor before asking it to switch projects")
                "opening project $id"
            }
        }
        "library.presets" -> McpBridge.onMain {
            val app = context ?: McpBridge.context() ?: error("No editor context available")
            JSONArray().apply {
                for (preset in PresetStore(app).list()) put(JSONObject()
                    .put("id", preset.id).put("title", preset.scene.title)
                    .put("width", preset.scene.width).put("height", preset.scene.height)
                    .put("durationMs", preset.scene.totalTime).put("layers", preset.scene.layers.size)
                    .put("hasLayer", preset.layer != null))
            }.toString(2)
        }
        "library.templates" -> McpBridge.onMain {
            val app = context ?: McpBridge.context() ?: error("No editor context available")
            val dir = File(app.filesDir, "templates")
            JSONArray().apply {
                for (folder in dir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }) {
                    val file = File(folder, "scene.xml").takeIf { it.isFile } ?: continue
                    val scene = runCatching { Scene.parse(file.readText()) }.getOrNull() ?: continue
                    put(JSONObject().put("id", folder.name).put("title", scene.title)
                        .put("width", scene.width).put("height", scene.height)
                        .put("durationMs", scene.totalTime).put("layers", scene.layers.size))
                }
            }.toString(2)
        }
        "app.settings" -> McpBridge.onMain { state ->
            JSONObject().put("previewQuality", state.settings.previewQuality.name)
                .put("backgroundPreview", state.settings.backgroundPreview)
                .put("fullMotionBlur", state.settings.fullMotionBlur)
                .put("useProxies", state.settings.useProxies)
                .put("transitionInPreview", state.settings.transitionInPreview)
                .put("scrubSnap", state.settings.scrubSnap)
                .put("lighterPreview", state.settings.lighterPreview)
                .put("pixelMode", state.pixelMode).put("gridMode", state.gridMode)
                .put("cameraMode", state.cameraMode).put("soloMode", state.soloMode)
                .put("playing", state.playing).put("timeMs", state.timeMs).toString(2)
        }
        "app.setting" -> McpBridge.onMain { state ->
            val name = args.getString("name")
            val raw = args.optString("value")
            fun flag() = truthy(raw)
            when (name.lowercase()) {
                "previewquality" -> state.settings.previewQuality = PreviewQuality.entries.firstOrNull { it.name.equals(raw, true) }
                    ?: error("use ${PreviewQuality.entries.joinToString(", ") { it.name }}")
                "backgroundpreview" -> state.settings.backgroundPreview = flag()
                "fullmotionblur" -> state.settings.fullMotionBlur = flag()
                "useproxies" -> state.settings.useProxies = flag()
                "transitioninpreview" -> state.settings.transitionInPreview = flag()
                "scrubsnap" -> state.settings.scrubSnap = flag()
                "lighterpreview" -> state.settings.lighterPreview = flag()
                "pixelmode" -> state.pixelMode = flag()
                "gridmode" -> state.gridMode = flag()
                "cameramode" -> state.cameraMode = flag()
                "solomode" -> state.soloMode = raw.toIntOrNull() ?: error("soloMode is 0, 1 or 2")
                "playing" -> state.playing = flag()
                else -> error("unknown setting $name")
            }
            "set $name"
        }
        "time.set" -> McpBridge.onMain { state ->
            val ms = args.getDouble("timeMs").toInt()
            state.frame = state.scene.frameAt(ms).coerceIn(0, state.scene.lastFrame)
            if (args.has("playing")) state.playing = args.getBoolean("playing")
            "time ${state.timeMs}"
        }
        "preview.render" -> McpBridge.renderPreview(args)?.second ?: error("could not render frame")
        "edit.undo" -> McpBridge.onMain { state -> state.undo(); "undone" }
        "edit.redo" -> McpBridge.onMain { state -> state.redo(); "redone" }
        "layer.duplicate" -> McpBridge.onMain { state ->
            args.optLong("id", -1L).takeIf { it > 0L }?.let { id ->
                require(state.scene.layer(id) != null) { "no layer $id" }
                state.selectedId = id
            }
            val before = state.selectedId
            state.duplicateSelected()
            val copy = state.selectedId
            require(copy != null && copy != before) { "select a layer first" }
            "duplicated into layer $copy"
        }
        "layer.split" -> McpBridge.onMain { state ->
            args.optLong("id", -1L).takeIf { it > 0L }?.let { id ->
                require(state.scene.layer(id) != null) { "no layer $id" }
                state.selectedId = id
            }
            if (args.has("timeMs")) state.frame = state.scene.frameAt(args.getDouble("timeMs").toInt()).coerceIn(0, state.scene.lastFrame)
            val before = state.scene.layers.size
            state.split()
            require(state.scene.layers.size > before) { "nothing to split at ${state.timeMs}ms" }
            "split at ${state.timeMs}ms"
        }
        "layer.trim" -> McpBridge.onMain { state ->
            args.optLong("id", -1L).takeIf { it > 0L }?.let { id ->
                require(state.scene.layer(id) != null) { "no layer $id" }
                state.selectedId = id
            }
            if (args.has("timeMs")) state.frame = state.scene.frameAt(args.getDouble("timeMs").toInt()).coerceIn(0, state.scene.lastFrame)
            val before = state.scene.node
            when (args.optString("edge", "start")) {
                "end" -> state.trimEnd()
                else -> state.trimStart()
            }
            require(state.scene.node !== before) { "nothing to trim at ${state.timeMs}ms" }
            "trimmed ${args.optString("edge", "start")} to ${state.timeMs}ms"
        }
        "keyframe.clear" -> McpBridge.onMain { state ->
            val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
            val property = args.getString("property")
            val ref = refOf(layer, property)
            val element = layer.element(ref) ?: error("no property $property")
            state.edit("mcp-key-clear") { s -> s.update(layer.id) { it.withElement(ref, element.withKeyframes(emptyList())) } }
            "cleared keyframes on $property"
        }
        "export.open" -> McpBridge.onMain { state ->
            state.playing = false
            state.exportOpen = true
            "export sheet opened at ${state.timeMs}ms"
        }
        "app.info" -> JSONObject().put("name", "Seuzet")
            .put("package", context?.packageName ?: "official.seuzet.video")
            .put("versionName", app.absentmotion.BuildConfig.VERSION_NAME)
            .put("versionCode", app.absentmotion.BuildConfig.VERSION_CODE)
            .put("mcpRunning", McpServer.running)
            .put("mcpEndpoint", if (McpServer.running) McpServer.address() else JSONObject.NULL)
            .put("permissionGroups", JSONArray(McpToolGroups.groups))
            .put("tools", McpServer.toolDefinitions().length())
            .toString(2)
        else -> error("unknown tool $name")
    }

    private fun refOf(layer: app.absentmotion.model.Layer, property: String): PropRef =
        if (layer.element(PropRef(PropRef.Kind.Transform, property)) != null) PropRef(PropRef.Kind.Transform, property) else PropRef(PropRef.Kind.Child, property)

    private fun floats(text: String): FloatArray =
        text.split(',', ' ', '\t').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray().takeIf { it.isNotEmpty() } ?: floatArrayOf(0f)

    private val NamedColours = mapOf(
        "transparent" to 0x00000000, "black" to 0xFF000000.toInt(), "white" to 0xFFFFFFFF.toInt(),
        "red" to 0xFFFF0000.toInt(), "green" to 0xFF00FF00.toInt(), "blue" to 0xFF0000FF.toInt(),
        "yellow" to 0xFFFFFF00.toInt(), "cyan" to 0xFF00FFFF.toInt(), "magenta" to 0xFFFF00FF.toInt(),
        "orange" to 0xFFFF9800.toInt(), "purple" to 0xFF9C27B0.toInt(), "pink" to 0xFFFF69B4.toInt(),
        "gray" to 0xFF808080.toInt(), "grey" to 0xFF808080.toInt(),
    )

    /** Accepts #RRGGBB, #AARRGGBB, 0xRRGGBB or a few common colour names. */
    private fun colourOf(text: String): Int {
        val trimmed = text.trim()
        NamedColours[trimmed.lowercase()]?.let { return it }
        val hex = trimmed.removePrefix("#").removePrefix("0x").removePrefix("0X")
        if (hex.length == 3) {
            val full = hex.map { "$it$it" }.joinToString("")
            return (0xFF000000L or (full.toLongOrNull(16) ?: error("bad colour '$text'"))).toInt()
        }
        val value = hex.toLongOrNull(16) ?: error("bad colour '$text'")
        return when (hex.length) {
            6 -> (0xFF000000L or value).toInt()
            8 -> value.toInt()
            else -> error("use #RRGGBB or #AARRGGBB, got '$text'")
        }
    }

    private fun truthy(text: String): Boolean =
        text.trim().lowercase() in setOf("1", "true", "on", "yes", "enable", "enabled")

    private fun mediaAdd(state: EditorState, args: JSONObject, context: Context?, requested: String): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val source = args.getString("uri")
        val copy = args.optBoolean("copy", true)
        val media = materialize(app, source)
        var tempUsed = false
        try {
            val kind = requested.takeIf { it == "audio" || it == "video" || it == "image" } ?: guessKind(app, media)
            val declaration = runBlocking(Dispatchers.IO) { declarationFor(app, media, kind) }?.named(media.name)
                ?: error("${media.name} is not a readable $kind file (${media.mime.ifBlank { "unknown type" }}). Use a direct media URL or pick the file again.")
            val kept = if (copy) runBlocking(Dispatchers.IO) {
                keepCopy(app, state.settings, state.store, state.projectId, declaration, state.scene, always = copy)
            } else declaration
            tempUsed = media.temp != null && kept.uri == Uri.fromFile(media.temp).toString()
            val label = args.optString("label", "")
            val atMs = args.optDouble("atMs", state.timeMs.toDouble())
            val duration = args.optDouble("durationSec", -1.0)
            return McpBridge.onMain { current ->
                current.frame = current.scene.frameAt(atMs.toInt()).coerceIn(0, current.scene.lastFrame)
                when {
                    kept.type.startsWith("audio/") -> current.addAudio(kept)
                    kept.type.startsWith("video/") -> current.addVideo(kept)
                    else -> current.addImage(kept)
                }
                val id = current.selectedId ?: error("layer was not created")
                if (label.isNotBlank() || duration > 0) current.edit("mcp-media") { scene ->
                    var next = scene.update(id) { layer ->
                        var node = layer.node
                        if (label.isNotBlank()) node = node.with("label", label.take(120))
                        if (duration > 0) node = node.with("endTime", "${scene.endTimeFor(scene.frameAt(current.timeMs), (duration * 1000).toInt())}")
                        layer.copy(node = node)
                    }
                    next
                }
                "added ${kept.type} ${kept.title} as layer $id"
            }
        } finally {
            if (media.temp != null && copy && !tempUsed) media.temp.delete()
        }
    }

    private fun mediaReplace(state: EditorState, args: JSONObject, context: Context?): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val old = args.getString("old")
        val source = args.getString("uri")
        val copy = args.optBoolean("copy", true)
        val media = materialize(app, source)
        var tempUsed = false
        try {
            val requested = args.optString("kind", "auto")
            val kind = requested.takeIf { it == "audio" || it == "video" || it == "image" } ?: guessKind(app, media)
            val declaration = runBlocking(Dispatchers.IO) { declarationFor(app, media, kind) }?.named(media.name)
                ?: error("${media.name} is not a readable $kind file (${media.mime.ifBlank { "unknown type" }}). Use a direct media URL or pick the file again.")
            val kept = if (copy) runBlocking(Dispatchers.IO) {
                keepCopy(app, state.settings, state.store, state.projectId, declaration, state.scene, always = copy)
            } else declaration
            tempUsed = media.temp != null && kept.uri == Uri.fromFile(media.temp).toString()
            McpBridge.onMain { current -> current.edit("mcp-media-replace") { it.replaceMedia(old, kept) } }
            return "replaced $old with ${kept.uri}"
        } finally {
            if (media.temp != null && copy && !tempUsed) media.temp.delete()
        }
    }

    private fun effectList(args: JSONObject, context: Context?): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val catalog = EffectCatalog.read(app)
        val query = args.optString("query", "").trim().lowercase()
        val category = args.optString("category", "").trim().lowercase()
        val limit = args.optInt("limit", 40).coerceIn(1, 120)
        val matches = catalog.listed().filter { effect ->
            (category.isEmpty() || effect.category == category) &&
                (query.isEmpty() || effect.name.lowercase().contains(query) || effect.id.lowercase().contains(query) || effect.key.lowercase().contains(query))
        }.take(limit)
        return JSONArray().apply {
            for (effect in matches) put(JSONObject().put("id", effect.id).put("key", effect.key).put("name", effect.name)
                .put("category", effect.category).put("description", effect.description)
                .put("presets", JSONArray(effect.presets.map { it.name }))
                .put("params", JSONArray().apply {
                    for (p in effect.params) put(JSONObject().put("id", p.id).put("label", p.label).put("type", p.kind)
                        .put("default", p.default).put("min", p.min).put("max", p.max).put("step", p.step)
                        .put("options", JSONArray(p.options)))
                }))
        }.toString(2)
    }

    private fun effectCatalog(args: JSONObject, context: Context?): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val catalog = EffectCatalog.read(app)
        val category = args.optString("category", "").trim().lowercase()
        val query = args.optString("query", "").trim().lowercase()
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val limit = args.optInt("limit", 100).coerceIn(1, 500)
        val matches = catalog.listed(category.ifBlank { null }).filter { effect ->
            query.isEmpty() || effect.name.lowercase().contains(query) || effect.id.lowercase().contains(query) ||
                effect.key.lowercase().contains(query) || effect.aliases.any { it.lowercase().contains(query) }
        }
        val page = matches.drop(offset).take(limit)
        return JSONObject().put("total", matches.size).put("offset", offset).put("count", page.size)
            .put("category", category.ifBlank { "all" })
            .put("effects", JSONArray().apply {
                for (effect in page) put(JSONObject().put("id", effect.id).put("key", effect.key).put("name", effect.name)
                    .put("category", effect.category).put("origin", effect.origin).put("available", effect.available)
                    .put("description", effect.description).put("params", effect.params.size)
                    .put("presets", effect.presets.size).put("presetNames", JSONArray(effect.presets.map { it.name })))
            }).toString(2)
    }

    private fun effectCategories(context: Context?): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val catalog = EffectCatalog.read(app)
        return JSONArray().apply {
            for ((key, name) in catalog.categories) put(JSONObject().put("id", key).put("name", name)
                .put("count", catalog.listed(key).size))
        }.toString(2)
    }

    private fun effectInfo(args: JSONObject, context: Context?): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val catalog = EffectCatalog.read(app)
        val wanted = args.optString("effectId", "").trim()
        require(wanted.isNotEmpty()) { "effectId is required" }
        val effect = catalog.find(wanted)
            ?: catalog.definitions.firstOrNull { it.key.equals(wanted, true) || it.name.equals(wanted, true) }
            ?: catalog.definitions.firstOrNull { it.name.contains(wanted, true) || it.key.contains(wanted, true) }
            ?: error("no effect '$wanted'")
        return JSONObject().put("id", effect.id).put("key", effect.key).put("name", effect.name)
            .put("category", effect.category).put("description", effect.description)
            .put("origin", effect.origin).put("available", effect.available).put("since", effect.since)
            .put("native", effect.native).put("external", effect.external)
            .put("aliases", JSONArray(effect.aliases))
            .put("presets", JSONArray().apply {
                for (preset in effect.presets) put(JSONObject().put("name", preset.name).put("slug", preset.slug)
                    .put("values", JSONObject().apply { for ((k, v) in preset.values) put(k, v) })
                    .put("keyframes", JSONArray().apply {
                        for ((param, keys) in preset.keys) put(JSONObject().put("parameter", param).put("keys", JSONArray().apply {
                            for (k in keys) put(JSONObject().put("t", k.t).put("value", k.v).put("easing", k.e ?: "linear"))
                        }))
                    }))
            })
            .put("shortcuts", JSONArray().apply {
                for (s in effect.shortcuts) put(JSONObject().put("key", s.key).put("name", s.name).put("description", s.description))
            })
            .put("params", JSONArray().apply {
                for (p in effect.params) put(JSONObject().put("id", p.id).put("label", p.label).put("type", p.type)
                    .put("kind", p.kind).put("default", p.default).put("min", p.min).put("max", p.max)
                    .put("step", p.step).put("unit", p.unit).put("percent", p.percent).put("pixels", p.pixels)
                    .put("options", JSONArray(p.options)).put("choiceValues", JSONArray(p.choiceValues.map { it.toString() }))
                    .put("section", p.section ?: JSONObject.NULL).put("after", p.after ?: JSONObject.NULL)
                    .put("showWhen", p.showWhen?.let { (key, values) -> JSONObject().put(key, JSONArray(values.toList())) } ?: JSONObject.NULL))
            }).toString(2)
    }

    private fun assetRootMap(state: EditorState, app: Context): LinkedHashMap<String, File> = linkedMapOf(
        "project-media" to state.store.mediaDir(state.projectId),
        "projects" to File(app.filesDir, "projects"),
        "effects" to File(app.filesDir, "effects-added"),
        "fonts" to File(app.filesDir, "fonts"),
        "templates" to File(app.filesDir, "templates"),
        "presets" to File(app.filesDir, "presets"),
        "recovery" to File(app.filesDir, "recovery"),
        "models" to File(app.filesDir, "models"),
        "plugins" to File(app.filesDir, "plugins"),
        "extensions" to File(app.filesDir, "extensions"),
        "tools" to File(app.filesDir, "tools"),
        "tool-data" to File(app.filesDir, "tool-data"),
        "brushes" to File(app.filesDir, "brushes"),
        "downloader" to File(app.filesDir, "downloader"),
        "image-library" to File(app.filesDir, "image-library"),
        "online-audio" to File(app.filesDir, "online-audio"),
        "goldmotion" to File(app.filesDir, "goldmotion"),
        "ai" to (app.getExternalFilesDir(null)?.resolve("ai") ?: File(app.filesDir, "ai")),
    )

    private fun assetRoots(state: EditorState, app: Context): String {
        val roots = assetRootMap(state, app)
        return JSONObject().put("projectId", state.projectId).put("folders", JSONArray().apply {
            for ((name, folder) in roots) {
                var files = 0L
                var bytes = 0L
                var seen = 0
                if (folder.isDirectory) folder.walkTopDown().forEach { file ->
                    if (++seen > 50_000) return@forEach
                    if (file.isFile) { files++; bytes += file.length() }
                }
                put(JSONObject().put("root", name).put("path", folder.absolutePath).put("exists", folder.exists())
                    .put("files", files).put("bytes", bytes))
            }
        }).toString(2)
    }

    private fun assetList(state: EditorState, args: JSONObject, app: Context): String {
        val roots = assetRootMap(state, app)
        val name = args.optString("root", "project-media")
        val root = roots[name] ?: error("unknown asset root '$name'; use ${roots.keys.joinToString(", ")}")
        val start = assetFile(root, args.optString("path", ""))
        require(start.exists()) { "no such folder: ${args.optString("path")}" }
        require(start.isDirectory) { "${args.optString("path")} is a file; browse its parent folder" }
        val recursive = args.optBoolean("recursive", false)
        val limit = args.optInt("limit", 200).coerceIn(1, 1000)
        val found = if (recursive) {
            start.walkTopDown().maxDepth(10).filter { it != start }.take(limit).toList()
        } else {
            start.listFiles().orEmpty().sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })).take(limit)
        }
        return JSONObject().put("root", name).put("path", start.relativeToOrSelf(root).path.replace('\\', '/'))
            .put("count", found.size).put("entries", JSONArray().apply {
                for (file in found) put(JSONObject().put("name", file.name)
                    .put("path", file.relativeToOrSelf(root).path.replace('\\', '/'))
                    .put("directory", file.isDirectory).put("sizeBytes", if (file.isFile) file.length() else 0L)
                    .put("modified", file.lastModified()).put("extension", file.extension.lowercase()))
            }).toString(2)
    }

    private fun assetImport(state: EditorState, args: JSONObject, context: Context?): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val name = args.optString("root", "project-media")
        require(name == "project-media" || name == "ai") { "asset.import can write to project-media or ai" }
        val root = assetRootMap(state, app)[name] ?: error("no asset root $name")
        root.mkdirs()
        val media = materialize(app, args.getString("uri"))
        try {
            val wanted = args.optString("name", "").trim().ifBlank { media.name }
            val clean = wanted.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().take(120)
                .ifBlank { "asset-${System.currentTimeMillis()}" }
            val target = assetFile(root, clean)
            require(!target.exists() || args.optBoolean("overwrite", false)) { "$clean already exists in $name" }
            val source = media.temp ?: media.uri.path?.let(::File)
            require(source != null && source.isFile) { "cannot read ${media.name}" }
            source.inputStream().buffered().use { input -> target.outputStream().buffered().use { output -> input.copyTo(output) } }
            return JSONObject().put("root", name).put("path", target.relativeTo(root).path.replace('\\', '/'))
                .put("uri", Uri.fromFile(target).toString()).put("sizeBytes", target.length())
                .put("url", "file://${target.absolutePath}").toString(2)
        } finally {
            media.temp?.delete()
        }
    }

    private fun assetRemove(state: EditorState, args: JSONObject, app: Context): String {
        val roots = assetRootMap(state, app)
        val name = args.getString("root")
        require(name in setOf("project-media", "ai", "downloader", "image-library", "online-audio", "tool-data")) {
            "asset.remove is limited to media folders; use the app to remove installed $name files"
        }
        val root = roots[name] ?: error("unknown asset root '$name'")
        val target = assetFile(root, args.getString("path"))
        require(target.isFile) { "not a file: ${args.getString("path")}" }
        if (name == "project-media") {
            val fileUri = Uri.fromFile(target).toString()
            val used = state.project.node.mediaUris().any { it == fileUri || it.contains(target.absolutePath) }
            require(!used) { "that file is used by the open project; remove the layer or replace the media first" }
        }
        val size = target.length()
        require(target.delete()) { "could not delete ${target.name}" }
        return "deleted ${target.name} ($size bytes)"
    }

    private fun assetFile(root: File, path: String): File {
        val base = root.canonicalFile
        val target = File(base, path).canonicalFile
        require(target == base || target.path.startsWith(base.path + File.separator)) { "path escapes the asset folder" }
        return target
    }

    private fun projectInfo(state: EditorState, args: JSONObject): String {
        val id = args.getString("id")
        val scene = state.store.load(id) ?: error("no readable project $id")
        return JSONObject().put("id", id).put("title", scene.title).put("width", scene.width).put("height", scene.height)
            .put("fps", scene.fps).put("durationMs", scene.totalTime).put("layers", scene.layers.size)
            .put("effects", scene.layers.sumOf { it.effects.size }).put("media", scene.media.size)
            .put("isElement", scene.isElement).put("current", id == state.projectId)
            .put("sizeBytes", runCatching { state.store.text(id)?.length ?: 0 }.getOrDefault(0))
            .put("versions", state.store.versions.list(id).size)
            .put("thumbnail", state.store.thumbnailFile(id).takeIf { it.exists() }?.let { "file://${it.absolutePath}" } ?: JSONObject.NULL)
            .toString(2)
    }

    private fun effectAdd(state: EditorState, args: JSONObject, context: Context?): String {
        val app = context ?: McpBridge.context() ?: error("No editor context available")
        val catalog = EffectCatalog.read(app)
        val wanted = args.optString("effectId", "").trim()
        val effect = catalog.definitions.firstOrNull { it.id == wanted }
            ?: catalog.definitions.firstOrNull { it.key.equals(wanted, true) || it.name.equals(wanted, true) }
            ?: catalog.definitions.firstOrNull { it.name.contains(wanted, true) || it.key.contains(wanted, true) }
            ?: error("no effect '$wanted'")
        val preset = args.optString("preset", "").takeIf { it.isNotBlank() }?.let { name ->
            effect.presets.firstOrNull { it.slug.equals(name, true) || it.name.equals(name, true) }
        }
        val ids = if (args.has("layerIds")) {
            val a = args.getJSONArray("layerIds")
            (0 until a.length()).map { a.getLong(it) }.toSet()
        } else state.chosenLayers.map { it.id }.toSet()
        if (ids.isEmpty()) error("select a layer first or pass layerIds")
        val properties = args.optJSONObject("properties")
        val added = state.addEffectToChosen(ids) { layer ->
            val node = effect.instance(preset, layer.endTime - layer.startTime)
            properties?.let { applyEffectProperties(node, it, layer.endTime - layer.startTime) } ?: node
        }
        if (added == 0) error("none of those layers can take effects")
        state.engine.loadEffectAsync(effect)
        return "added ${effect.name} to $added layer(s)"
    }

    private fun effectSet(state: EditorState, args: JSONObject): String {
        val layer = state.scene.layer(args.getLong("id")) ?: error("no layer")
        val index = args.getInt("index")
        require(index in layer.effects.indices) { "no effect $index" }
        val name = args.getString("name")
        val value = args.getString("value")
        val t = args.optDouble("timeMs", Double.NaN)
        state.edit("mcp-effect-set") { scene ->
            scene.update(layer.id) { current ->
                current.withEffect(index) { effect ->
                    val property = effect.effectProperty(name) ?: XmlNode("property", mapOf("name" to name, "type" to "float"))
                    val updated = when {
                        t.isNaN() -> property.with("value", value)
                        else -> {
                            val span = (layer.endTime - layer.startTime).coerceAtLeast(1)
                            val local = ((t - layer.startTime) / span).toFloat().coerceIn(0f, 1f)
                            val keys = property.keyframes.toMutableList()
                            keys.removeAll { kotlin.math.abs(it.t - local) < 1e-5f }
                            keys += Keyframe(local, value, args.optString("easing", "linear"))
                            property.withKeyframes(keys.sortedBy { it.t })
                        }
                    }
                    effect.copy(children = if (effect.effectProperty(name) == null) effect.children + updated else effect.children.map { if (it === effect.effectProperty(name)) updated else it })
                }
            }
        }
        return "set $name"
    }

    private fun applyEffectProperties(effect: XmlNode, values: JSONObject, lengthMs: Int): XmlNode {
        var node = effect
        for (key in values.keys()) {
            val existing = node.effectProperty(key)
            val property = existing ?: XmlNode("property", mapOf("name" to key, "type" to "float"))
            val updated = when (val raw = values.opt(key)) {
                is JSONArray -> {
                    val array = raw
                    if (array.length() > 0 && array.opt(0) is JSONObject) {
                        val keys = (0 until array.length()).mapNotNull { i ->
                            val item = array.optJSONObject(i) ?: return@mapNotNull null
                            val at = if (item.has("timeMs")) (item.optDouble("timeMs") / lengthMs).toFloat() else item.optDouble("t", 0.0).toFloat()
                            val v = item.opt("value")?.toString() ?: item.optString("v", "0")
                            Keyframe(at.coerceIn(0f, 1f), v, item.optString("easing", "linear"))
                        }
                        property.withKeyframes(keys.sortedBy { it.t })
                    } else property.with("value", (0 until array.length()).joinToString(",") { array.opt(it).toString() })
                }
                null -> property.with("value", "0")
                else -> property.with("value", raw.toString())
            }
            node = if (existing == null) node.copy(children = node.children + updated)
            else node.copy(children = node.children.map { if (it === existing) updated else it })
        }
        return node
    }

    private data class Materialized(val uri: Uri, val temp: File?, val name: String, val mime: String)

    private fun MediaDeclaration.named(name: String): MediaDeclaration =
        if (name.isBlank()) this else MediaDeclaration(node.with("filename", name).with("title", name))

    private suspend fun declarationFor(context: Context, media: Materialized, kind: String): MediaDeclaration? {
        val mime = media.mime.takeIf { it.startsWith("$kind/") }
        return when (kind) {
            "audio" -> audioDeclaration(context, media.uri, mime)
            "image" -> imageDeclaration(context, media.uri)
            "video" -> videoDeclaration(context, media.uri, mime)
            else -> null
        }
    }

    private fun guessKind(context: Context, media: Materialized): String {
        val mime = media.mime.ifBlank { runCatching { context.contentResolver.getType(media.uri) }.getOrNull().orEmpty() }.lowercase()
        if (mime.startsWith("audio/")) return "audio"
        if (mime.startsWith("image/")) return "image"
        if (mime.startsWith("video/")) return "video"
        val name = media.name.lowercase()
        when {
            name.matches(Regex(".*\\.(mp3|m4a|wav|aac|ogg|opus|flac)$")) -> return "audio"
            name.matches(Regex(".*\\.(png|jpe?g|webp|gif|bmp|heic|avif|svg)$")) -> return "image"
            name.matches(Regex(".*\\.(mp4|m4v|mov|webm|mkv|avi|3gp|ts|mts)$")) -> return "video"
        }
        sniffMime(media.temp)?.let { sniffed ->
            if (sniffed.startsWith("audio/")) return "audio"
            if (sniffed.startsWith("image/")) return "image"
            if (sniffed.startsWith("video/")) return "video"
        }
        error("Could not tell whether ${media.name} is audio, video or an image. Pass kind=audio, kind=video or kind=image.")
    }

    private fun materialize(context: Context, source: String): Materialized {
        val parsed = Uri.parse(source)
        return when (parsed.scheme?.lowercase()) {
            "http", "https" -> downloadMedia(context, source)
            "content" -> copyPickedMedia(context, parsed)
            "file" -> Materialized(parsed, null, parsed.lastPathSegment?.substringAfterLast('/') ?: "media", runCatching { context.contentResolver.getType(parsed) }.getOrNull().orEmpty())
            else -> Materialized(parsed, null, parsed.lastPathSegment?.substringAfterLast('/') ?: "media", runCatching { context.contentResolver.getType(parsed) }.getOrNull().orEmpty())
        }
    }

    private fun downloadMedia(context: Context, source: String): Materialized {
        val connection = (URL(source).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 60_000
            readTimeout = 180_000
            setRequestProperty("User-Agent", "Seuzet/1.0")
            setRequestProperty("Accept", "*/*")
        }
        var file: File? = null
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("The media URL answered HTTP $code. Use a direct download link, not a sharing page.")
            val declaredSize = connection.contentLengthLong
            if (declaredSize > MAX_IMPORT_BYTES) error("The media URL is larger than 512 MB")
            val headerName = connection.getHeaderField("Content-Disposition").orEmpty().let(::dispositionName)
            val urlName = URLDecoder.decode(URL(source).path.substringAfterLast('/'), "UTF-8")
            val rawName = headerName.ifBlank { urlName }.ifBlank { "agent-media" }
            val headerType = connection.contentType?.substringBefore(';').orEmpty().trim()
            val mime = resolveMime(headerType, rawName)
            val extension = extensionFor(mime, rawName)
            val name = ensureExtension(rawName, extension)
            file = File.createTempFile("agent-media-", ".$extension", context.cacheDir)
            connection.inputStream.use { input -> copyLimited(input, file) }
            if (file.length() <= 0L) error("The media URL returned an empty file")
            val sniffed = sniffMime(file)
            if (sniffed == null && (headerType.startsWith("text/") || looksLikeHtml(file))) {
                error("The media URL returned a web page, not a media file. Use a direct download link.")
            }
            val resolved = when {
                mime.startsWith("audio/") || mime.startsWith("video/") || mime.startsWith("image/") -> mime
                sniffed != null -> sniffed
                else -> mime
            }
            return Materialized(Uri.fromFile(file), file, name, resolved)
        } catch (t: Throwable) {
            file?.delete()
            throw t
        } finally {
            connection.disconnect()
        }
    }

    private fun copyPickedMedia(context: Context, parsed: Uri): Materialized {
        var name = ""
        context.contentResolver.query(parsed, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) name = cursor.getString(0).orEmpty()
        }
        val mime = runCatching { context.contentResolver.getType(parsed) }.getOrNull().orEmpty()
        val extension = extensionFor(mime, name)
        val safeName = ensureExtension(name.ifBlank { "picked-media" }, extension)
        val file = File.createTempFile("agent-media-", ".$extension", context.cacheDir)
        try {
            context.contentResolver.openInputStream(parsed)?.use { input -> copyLimited(input, file) }
                ?: error("The picked file could not be opened")
            if (file.length() <= 0L) error("The picked file is empty")
            return Materialized(Uri.fromFile(file), file, safeName, resolveMime(mime, safeName))
        } catch (e: SecurityException) {
            file.delete()
            error("Seuzet does not have permission to read that content:// URI. Pick the file again from the picker.")
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
    }

    private fun copyLimited(input: InputStream, file: File) {
        file.outputStream().buffered().use { output ->
            val buffer = ByteArray(256 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_IMPORT_BYTES) error("The media file is larger than 512 MB")
                output.write(buffer, 0, n)
            }
        }
    }

    private fun dispositionName(header: String): String {
        if (header.isBlank()) return ""
        val extended = Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)
        if (extended != null) return runCatching { URLDecoder.decode(extended.trim(), "UTF-8") }.getOrDefault(extended.trim())
        return Regex("filename=\"?([^\";]+)", RegexOption.IGNORE_CASE).find(header)?.groupValues?.get(1)?.trim().orEmpty()
    }

    private fun resolveMime(header: String, name: String): String {
        val clean = header.substringBefore(';').trim().lowercase()
        if (clean.isNotBlank() && clean != "application/octet-stream" && clean != "binary/octet-stream") return clean
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "3gp" -> "video/3gpp"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "ogg", "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> clean
        }
    }

    private fun extensionFor(mime: String, name: String): String {
        val named = name.substringAfterLast('.', "").lowercase()
        if (named in setOf("mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp", "mp3", "m4a", "wav", "aac", "ogg", "opus", "flac", "png", "jpg", "jpeg", "webp", "gif", "ts")) return named
        return when {
            mime.contains("quicktime") -> "mov"
            mime.contains("webm") -> "webm"
            mime.contains("matroska") -> "mkv"
            mime.contains("x-msvideo") -> "avi"
            mime.contains("mpeg") && mime.startsWith("audio/") -> "mp3"
            mime.contains("wav") -> "wav"
            mime.contains("aac") -> "aac"
            mime.contains("ogg") || mime.contains("opus") -> "ogg"
            mime.contains("flac") -> "flac"
            mime.startsWith("audio/") -> "m4a"
            mime.contains("png") -> "png"
            mime.contains("jpeg") -> "jpg"
            mime.contains("webp") -> "webp"
            mime.contains("gif") -> "gif"
            mime.startsWith("image/") -> "jpg"
            mime.startsWith("video/") -> "mp4"
            else -> "bin"
        }
    }

    private fun ensureExtension(name: String, extension: String): String {
        val cleaned = name.substringAfterLast('/').substringAfterLast('\\').trim().take(120)
        val base = cleaned.ifBlank { "agent-media" }
        return if (base.substringAfterLast('.', "").lowercase() == extension) base else "$base.$extension"
    }

    private fun looksLikeHtml(file: File): Boolean = runCatching {
        val head = ByteArray(64)
        val count = file.inputStream().use { it.read(head) }
        val text = String(head, 0, count.coerceAtLeast(0), Charsets.UTF_8).trimStart().lowercase()
        text.startsWith("<!doctype") || text.startsWith("<html")
    }.getOrDefault(false)

    private fun sniffMime(file: File?): String? {
        if (file == null || !file.isFile) return null
        val head = ByteArray(16)
        val count = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
        if (count < 4) return null
        fun ascii(start: Int, length: Int) = String(head, start, length, Charsets.US_ASCII)
        if (head[0] == 0x89.toByte() && ascii(1, 3) == "PNG") return "image/png"
        if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) return "image/jpeg"
        if (ascii(0, 3) == "GIF") return "image/gif"
        if (ascii(0, 4) == "RIFF" && count >= 12) return when (ascii(8, 4)) {
            "WAVE" -> "audio/wav"
            "AVI " -> "video/x-msvideo"
            else -> null
        }
        if (ascii(0, 4) == "fLaC") return "audio/flac"
        if (ascii(0, 4) == "OggS") return "audio/ogg"
        if (ascii(0, 3) == "ID3") return "audio/mpeg"
        if (count >= 12 && ascii(4, 4) == "ftyp") {
            val brand = ascii(8, 4)
            return if (brand == "M4A " || brand == "M4B ") "audio/mp4" else "video/mp4"
        }
        if (count >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()) return "video/x-matroska"
        if (head[0] == 0x47.toByte()) return "video/mp2t"
        if (head[0] == 0xFF.toByte() && (head[1].toInt() and 0xF6) == 0xF0) return "audio/aac"
        return null
    }

    private const val MAX_IMPORT_BYTES = 512L shl 20
}
