package pl.aimasterpro.app.network

import org.json.JSONArray
import org.json.JSONObject
import pl.aimasterpro.app.core.ChatResponse
import pl.aimasterpro.app.core.CommunicationLogSanitizer
import pl.aimasterpro.app.core.ProviderEndpointPolicy
import pl.aimasterpro.app.core.ProviderConfig
import pl.aimasterpro.app.core.ProviderKind
import pl.aimasterpro.app.core.TokenUsageResult
import java.net.HttpURLConnection
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.net.ConnectException
import java.io.IOException
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ProviderException(
    val httpCode: Int?,
    message: String,
    val responseBody: String = "",
    val category: String = "UNKNOWN",
    /** Transport phase at failure; empty for failures before an HTTP request was started. */
    val phase: String = "",
    /** True only when a POST may have reached the provider but its outcome is unknown. */
    val requestMayHaveBeenProcessed: Boolean = false
) : Exception(message)

internal object ProviderHttpAuth {
    fun normalizeApiKey(raw: String): String {
        var value = raw.trim()
        while (value.startsWith("Bearer ", ignoreCase = true)) value = value.substringAfter(' ').trim()
        return value
    }

    fun authorizationHeaderValue(headerName: String, rawApiKey: String): String? {
        val key = normalizeApiKey(rawApiKey)
        if (key.isBlank()) return null
        return if (headerName.equals("Authorization", ignoreCase = true)) "Bearer $key" else key
    }
}

internal object ProviderHttpDiagnostics {
    fun redactErrorBody(rawBody: String, rawApiKey: String): String {
        var safe = rawBody
        val key = ProviderHttpAuth.normalizeApiKey(rawApiKey)
        if (key.isNotBlank()) {
            safe = safe.replace(key, "[REDACTED]")
            val encodedKey = java.net.URLEncoder.encode(key, "UTF-8")
            if (encodedKey != key) safe = safe.replace(encodedKey, "[REDACTED]")
        }
        var searchFrom = 0
        while (true) {
            val start = safe.indexOf("Bearer ", searchFrom, ignoreCase = true)
            if (start < 0) break
            val tokenStart = start + 7
            val tokenEndCandidate = safe.indexOfAny(charArrayOf(' ', '"', '\'', '<', '>'), tokenStart)
            val tokenEnd = if (tokenEndCandidate < 0) safe.length else tokenEndCandidate
            if (tokenEnd > tokenStart) {
                safe = safe.replaceRange(tokenStart, tokenEnd, "[REDACTED]")
                searchFrom = tokenStart + 10
            } else searchFrom = tokenEnd
        }
        return safeFailureDetail(safe, 2500)
    }

    /** Sanitizes provider-controlled diagnostics before they enter exceptions or local logs. */
    fun safeFailureDetail(raw: String, maxLength: Int = 500): String =
        CommunicationLogSanitizer.sanitize(raw).take(maxLength.coerceIn(0, 2500))

    fun httpFailureHint(code: Int, category: String, responseBody: String = ""): String {
        val detail = responseBody.lowercase(java.util.Locale.ROOT)
        return when (code) {
            400 -> "HTTP 400: dostawca odrzucił żądanie. Sprawdź ID modelu, endpoint i format payloadu; wymagane pola zależą od dostawcy."
            401 -> when {
                "user not found" in detail || "user_not_found" in detail ->
                    "HTTP 401 / User not found: dostawca nie rozpoznaje konta powiązanego z kluczem. Sprawdź, czy klucz API pochodzi od tego dostawcy i czy Base URL wskazuje właściwy endpoint. Zmiana ID modelu nie naprawi niezgodnego konta lub klucza."
                "expired" in detail || "revoked" in detail || "deactivated" in detail ->
                    "HTTP 401: klucz API wygasł, został cofnięty lub dezaktywowany. Wygeneruj nowy klucz w panelu właściwego dostawcy i zaktualizuj zapisane poświadczenie."
                "invalid api key" in detail || "incorrect api key" in detail || "invalid token" in detail || "unauthorized" in detail ->
                    "HTTP 401: klucz API jest nieprawidłowy lub nie został zaakceptowany. Sprawdź dostawcę, Base URL, pełną wartość klucza i wymagany typ nagłówka."
                else ->
                    "HTTP 401: dostawca odrzucił autoryzację. Sprawdź klucz API, jego uprawnienia, konto i wymagany typ nagłówka."
            }
            403 -> when {
                "model" in detail && ("access" in detail || "permission" in detail || "not allowed" in detail) ->
                    "HTTP 403: konto lub klucz nie ma uprawnień do tego modelu. Sprawdź dostęp modelu w panelu dostawcy albo wybierz model udostępniony temu kontu."
                "account" in detail && ("disabled" in detail || "suspended" in detail) ->
                    "HTTP 403: dostawca zgłasza zablokowane lub zawieszone konto. Sprawdź stan konta u dostawcy."
                else ->
                    "HTTP 403: klucz został rozpoznany, ale dostawca odmawia dostępu. Sprawdź uprawnienia konta i dostęp do modelu."
            }
            404 -> "HTTP 404: nie znaleziono endpointu lub modelu. Sprawdź Base URL i identyfikator modelu."
            else -> "Dostawca zwrócił HTTP $code ($category)."
        }
    }
}
/** Synchronous transport with strict error classification, retry, and token usage extraction. */
data class ProviderModelInfo(
    val id: String,
    val name: String = id,
    val contextLength: Long? = null,
    val promptPricePerMillion: Double? = null,
    val completionPricePerMillion: Double? = null,
    /** true/false only when provider metadata is explicit; null means unknown. */
    val freeByPricing: Boolean? = null,
    val description: String = "",
    /** USD per million tokens for cached input reads, when explicitly published by the provider. */
    val cachedPromptPricePerMillion: Double? = null,
    /** USD per million tokens for default (5-minute) cache writes. */
    val cachedPromptWritePricePerMillion: Double? = null,
    /** USD per million tokens for 1-hour cache writes. */
    val cachedPromptWrite1hPricePerMillion: Double? = null,
    /** USD per million tokens for reasoning tokens when the provider prices them separately. */
    val internalReasoningPricePerMillion: Double? = null
)

/** Only classify an OpenRouter model as free when every published token path is free. */
internal fun resolveOpenRouterFreePricing(
    modelId: String,
    isOpenRouter: Boolean,
    promptPrice: Double?,
    completionPrice: Double?,
    cachedReadPrice: Double?,
    cacheWritePrice: Double?,
    internalReasoningPrice: Double? = null,
    cacheWrite1hPrice: Double? = null,
    hasInvalidPriceMetadata: Boolean = false
): Boolean? {
    if (!isOpenRouter) return null
    if (hasInvalidPriceMetadata) return false
    val hasPricing = promptPrice != null && completionPrice != null
    val explicitlyFree = modelId.equals("openrouter/free", true) || modelId.endsWith(":free", true)
    val hasPaidCacheRate = (cachedReadPrice != null && cachedReadPrice > 0.0) ||
        (cacheWritePrice != null && cacheWritePrice > 0.0) ||
        (cacheWrite1hPrice != null && cacheWrite1hPrice > 0.0) ||
        (internalReasoningPrice != null && internalReasoningPrice > 0.0)
    return when {
        hasPaidCacheRate -> false
        hasPricing && promptPrice == 0.0 && completionPrice == 0.0 -> true
        hasPricing -> false
        explicitlyFree -> true
        else -> null
    }
}

class ProviderClient(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 45_000
) {
    class RequestScope internal constructor(
        val epoch: Long,
        internal val parent: RequestScope? = null
    ) {
        internal val cancelled = AtomicBoolean(false)
    }

    private data class ActiveRequest(val epoch: Long, val scope: RequestScope?)

    private val cancellationEpoch = AtomicLong(0L)
    private val requestScopeLocal = ThreadLocal<RequestScope?>()
    private val allowInsecureLanOllamaLocal = ThreadLocal<Boolean>()
    private val activeConnections = ConcurrentHashMap<HttpURLConnection, ActiveRequest>()
    private val unscopedEpoch = Long.MIN_VALUE

    /**
     * Creates an independent top-level operation scope.
     * Starting a model test, audit, or another chat must not cancel unrelated active work.
     * Global invalidation is reserved for the explicit cancelActiveRequests() action.
     */
    fun beginRequestScope(): RequestScope = RequestScope(cancellationEpoch.get())

    /** Creates an independently cancellable child for one agent within a batch. */
    fun childRequestScope(parent: RequestScope): RequestScope {
        if (isCancelled(parent)) throw cancelledException()
        return RequestScope(parent.epoch, parent)
    }

    /** Cancels only this agent's in-flight calls; sibling scopes in the same batch remain active. */
    fun cancelRequestScope(scope: RequestScope) {
        scope.cancelled.set(true)
        activeConnections.entries.toList().forEach { (connection, active) ->
            if (isWithinScope(active.scope, scope)) runCatching { connection.disconnect() }
        }
    }

    /** Immediately disconnects in-flight HTTP calls and invalidates every scoped call. */
    fun cancelActiveRequests() {
        val newEpoch = cancellationEpoch.incrementAndGet()
        disconnectOlderScopes(newEpoch)
    }

    private fun disconnectOlderScopes(newEpoch: Long) {
        activeConnections.entries.toList().forEach { (connection, active) ->
            if (active.epoch != unscopedEpoch && active.epoch < newEpoch) runCatching { connection.disconnect() }
        }
    }

    private fun isWithinScope(candidate: RequestScope?, ancestor: RequestScope): Boolean {
        var current = candidate
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent
        }
        return false
    }

    private fun isCancelled(scope: RequestScope?): Boolean {
        if (Thread.currentThread().isInterrupted) return true
        if (scope == null) return false
        if (scope.epoch != cancellationEpoch.get()) return true
        var current: RequestScope? = scope
        while (current != null) {
            if (current.cancelled.get()) return true
            current = current.parent
        }
        return false
    }

    private fun cancelledException(phase: String = "", method: String = ""): ProviderException =
        if (method.equals("POST", true) && phase.isNotBlank() && phase != "CONNECT") {
            ProviderException(null, "Żądanie POST anulowano po rozpoczęciu wysyłania; wynik rozliczenia jest nieznany.",
                category = "CANCELLED", phase = phase, requestMayHaveBeenProcessed = true)
        } else {
            ProviderException(null, "Żądanie anulowane przez użytkownika.", category = "CANCELLED")
        }

    private fun request(url: String, method: String, apiKey: String, body: JSONObject? = null, authHeader: String = "Authorization", extraHeaders: Map<String, String> = emptyMap()): JSONObject {
        val scope = requestScopeLocal.get()
        val epoch = scope?.epoch ?: unscopedEpoch
        if (isCancelled(scope)) throw cancelledException()
        val endpoint = ProviderEndpointPolicy.validate(url, apiKey, allowInsecureLanOllamaLocal.get() == true)
        if (!endpoint.allowed) throw ProviderException(null, endpoint.message, category = endpoint.category)
        val parsedUrl = endpoint.url ?: throw ProviderException(null, "Nie udało się zweryfikować endpointu.", category = "INVALID_ENDPOINT")
        val conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            requestMethod = method
            connectTimeout = connectTimeoutMs.coerceAtLeast(1)
            readTimeout = readTimeoutMs.coerceAtLeast(1)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Connection", "close")
            ProviderHttpAuth.authorizationHeaderValue(authHeader, apiKey)?.let { setRequestProperty(authHeader, it) }
            extraHeaders.forEach { (name, value) -> setRequestProperty(name, value) }
            if (body != null) { doOutput = true; setRequestProperty("Content-Type", "application/json; charset=utf-8") }
        }
        activeConnections[conn] = ActiveRequest(epoch, scope)
        if (isCancelled(scope)) {
            activeConnections.remove(conn)
            conn.disconnect()
            throw cancelledException()
        }
        var phase = "CONNECT"
        try {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            if (body != null) {
                phase = "WRITE_REQUEST"
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)); it.flush() }
            }
            if (isCancelled(scope)) throw cancelledException(phase, method)
            phase = "WAIT_RESPONSE"
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            phase = "READ_RESPONSE"
            val text = stream?.use { BoundedResponseReader.readUtf8(it) }.orEmpty()
            if (isCancelled(scope)) throw cancelledException(phase, method)

            if (code !in 200..299) {
                val category = when (code) {
                    400 -> "BAD_REQUEST"
                    401 -> "AUTH_UNAUTHORIZED"
                    403 -> "FORBIDDEN"
                    404 -> "ENDPOINT_NOT_FOUND"
                    408 -> "HTTP_REQUEST_TIMEOUT"
                    429 -> "RATE_LIMIT_QUOTA"
                    in 500..599 -> "SERVER_ERROR"
                    else -> "HTTP_ERROR"
                }
                val ambiguousServerOutcome = method.equals("POST", true) && (code == 408 || code in 500..599)
                val safeBody = ProviderHttpDiagnostics.redactErrorBody(text, apiKey)
                val diagnostic = ProviderHttpDiagnostics.httpFailureHint(code, category, safeBody)
                throw ProviderException(
                    code, "$diagnostic ${safeBody.take(200)}".trim(),
                    safeBody, category = category, phase = phase,
                    requestMayHaveBeenProcessed = ambiguousServerOutcome
                )
            }
            if (text.isBlank()) throw ProviderException(code, "Dostawca zwrócił pustą odpowiedź HTTP $code.", category = "EMPTY_RESPONSE", phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true))
            return try { JSONObject(text) } catch (e: Exception) {
                val safeBody = ProviderHttpDiagnostics.redactErrorBody(text, apiKey)
                val safeParserDetail = ProviderHttpDiagnostics.safeFailureDetail(e.message.orEmpty(), 300)
                val hint = if (safeParserDetail.isBlank()) "Nieprawidłowy JSON od dostawcy." else "Nieprawidłowy JSON od dostawcy ($safeParserDetail)."
                throw ProviderException(code, hint, safeBody, category = "INVALID_RESPONSE", phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true))
            }
        } catch (e: ProviderException) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            throw e
        } catch (e: UnknownHostException) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            val detail = ProviderHttpDiagnostics.safeFailureDetail(e.message ?: "UnknownHostException")
            throw ProviderException(null, "DNS_ERROR podczas $phase dla hosta ${parsedUrl.host}: $detail", category = "DNS_ERROR", phase = phase)
        } catch (e: SocketTimeoutException) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            val category = when (phase) {
                "CONNECT", "WRITE_REQUEST" -> "CONNECT_TIMEOUT"
                "WAIT_RESPONSE" -> "RESPONSE_TIMEOUT"
                else -> "READ_TIMEOUT"
            }
            val detail = ProviderHttpDiagnostics.safeFailureDetail(e.message ?: "SocketTimeoutException")
            throw ProviderException(null, "$category podczas $phase dla ${parsedUrl.host}: $detail", category = category, phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true) && phase != "CONNECT")
        } catch (e: ConnectException) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            val detail = ProviderHttpDiagnostics.safeFailureDetail(e.message ?: "ConnectException")
            throw ProviderException(null, "CONNECT_ERROR dla ${parsedUrl.host}: $detail", category = "CONNECT_ERROR", phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true) && phase != "CONNECT")
        } catch (e: BoundedResponseReader.ResponseTooLargeException) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            throw ProviderException(null, ProviderHttpDiagnostics.safeFailureDetail(e.message ?: "Odpowiedź dostawcy jest zbyt duża."), category = "RESPONSE_TOO_LARGE", phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true))
        } catch (e: BoundedResponseReader.InvalidUtf8Exception) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            throw ProviderException(null, ProviderHttpDiagnostics.safeFailureDetail(e.message ?: "Nieprawidłowe kodowanie odpowiedzi."), category = "INVALID_RESPONSE_ENCODING", phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true))
        } catch (e: IOException) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            val detail = ProviderHttpDiagnostics.safeFailureDetail(e.message ?: "IOException")
            throw ProviderException(null, "NETWORK_IO podczas $phase dla ${parsedUrl.host}: $detail", category = "NETWORK_IO", phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true) && phase != "CONNECT")
        } catch (e: Exception) {
            if (isCancelled(scope)) throw cancelledException(phase, method)
            val detail = ProviderHttpDiagnostics.safeFailureDetail(e.message ?: e.javaClass.simpleName)
            throw ProviderException(null, "NETWORK_ERROR podczas $phase dla ${parsedUrl.host}: $detail", category = "NETWORK_ERROR", phase = phase, requestMayHaveBeenProcessed = method.equals("POST", true) && phase != "CONNECT")
        } finally {
            activeConnections.remove(conn)
            conn.disconnect()
        }
    }

    /** Retry only failures that are safe to repeat. A POST is retried only if DNS/connection
     * failed before an HTTP connection could be established; read timeouts are never replayed. */
    private fun requestWithRetry(url: String, method: String, apiKey: String, body: JSONObject? = null, authHeader: String = "Authorization", extraHeaders: Map<String, String> = emptyMap()): JSONObject {
        val maxAttempts = 3
        val scope = requestScopeLocal.get()
        var lastException: ProviderException? = null
        for (attempt in 1..maxAttempts) {
            if (isCancelled(scope)) throw cancelledException()
            try {
                return request(url, method, apiKey, body, authHeader, extraHeaders)
            } catch (e: ProviderException) {
                if (e.category == "CANCELLED" || isCancelled(scope)) {
                    if (e.requestMayHaveBeenProcessed) throw e
                    throw cancelledException()
                }
                lastException = e
                val safeNetworkFailure = e.category in setOf("DNS_ERROR", "CONNECT_ERROR") && !e.requestMayHaveBeenProcessed
                val retryableRead = method.equals("GET", ignoreCase = true) &&
                    (e.category in setOf("CONNECT_TIMEOUT", "RESPONSE_TIMEOUT", "READ_TIMEOUT", "NETWORK_IO") ||
                     (e.httpCode != null && e.httpCode in 500..599))
                val retryable = retryableRead || (safeNetworkFailure && attempt < maxAttempts)
                if (!retryable || attempt >= maxAttempts) throw e
                val exponential = (350L * (1L shl (attempt - 1))).coerceAtMost(2_000L)
                val jitter = ThreadLocalRandom.current().nextLong(0L, 251L)
                if (isCancelled(scope)) throw cancelledException()
                try { Thread.sleep(exponential + jitter) } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ProviderException(null, "Przerwano oczekiwanie przed ponowieniem: ${ProviderHttpDiagnostics.safeFailureDetail(e.message.orEmpty())}", category = "INTERRUPTED")
                }
            }
        }
        throw lastException ?: ProviderException(null, "Nieznany błąd żądania sieciowego", category = "NETWORK_ERROR")
    }

    fun chat(config: ProviderConfig, systemPrompt: String, userText: String, attachmentMime: String = "", attachmentBase64: String = "",
             scope: RequestScope? = null, conversationHistory: List<ConversationTurn> = emptyList()): ChatResponse {
        val requestScope = scope
        if (isCancelled(requestScope)) throw cancelledException()
        requestScopeLocal.set(requestScope)
        allowInsecureLanOllamaLocal.set(config.allowInsecureLanOllama)
        return try {
            if (isCancelled(scope)) throw cancelledException()
            val boundedHistory = ConversationContextBuilder.build(conversationHistory, userText)
            chatInternal(config, systemPrompt, userText, attachmentMime, attachmentBase64, boundedHistory)
        } catch (e: ProviderException) {
            // Schema/shape validation happens after a successful HTTP response; that POST may
            // already be billable even though the provider payload cannot be consumed.
            if (e.category == "INVALID_RESPONSE" && !e.requestMayHaveBeenProcessed) {
                throw ProviderException(
                    e.httpCode, e.message ?: "Nieprawidłowa odpowiedź dostawcy.", e.responseBody,
                    e.category, e.phase.ifBlank { "READ_RESPONSE" }, requestMayHaveBeenProcessed = true
                )
            }
            throw e
        } finally {
            requestScopeLocal.remove()
            allowInsecureLanOllamaLocal.remove()
        }
    }

    private fun responseModel(result: JSONObject, configuredModel: String, field: String = "model"): String =
        (result.opt(field) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: configuredModel

    /** Extracts text from OpenAI-compatible string or multimodal content and refusal payloads. */
    private fun openAiResponseText(message: JSONObject): String? {
        val content = message.opt("content")
        val contentText = when (content) {
            is String -> content.trim()
            is JSONArray -> (0 until content.length()).mapNotNull { index ->
                val part = content.optJSONObject(index) ?: return@mapNotNull null
                if (part.optString("type") != "text") return@mapNotNull null
                (part.opt("text") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            }.joinToString("\n").trim()
            else -> ""
        }
        if (contentText.isNotEmpty()) return contentText
        return (message.opt("refusal") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Maps documented Gemini block reasons to stable, non-provider-controlled diagnostics. */
    private fun geminiBlockReason(reason: String?): String? = when (reason?.uppercase()) {
        "SAFETY" -> "filtry bezpieczeństwa"
        "RECITATION" -> "ochrona przed odtwarzaniem treści"
        "BLOCKLIST" -> "lista blokowanych treści"
        "PROHIBITED_CONTENT" -> "zasady dotyczące niedozwolonych treści"
        "SPII" -> "ochrona danych osobowych"
        "IMAGE_SAFETY" -> "filtry bezpieczeństwa obrazu"
        else -> null
    }

    /** A candidate can carry text alongside a blocking finish reason; never expose that text. */
    private fun geminiCandidateBlockReason(candidate: JSONObject): String? {
        geminiBlockReason(candidate.optString("finishReason"))?.let { return it }
        val ratings = candidate.optJSONArray("safetyRatings") ?: return null
        return (0 until ratings.length()).firstNotNullOfOrNull { index ->
            val rating = ratings.optJSONObject(index) ?: return@firstNotNullOfOrNull null
            if (rating.opt("blocked") == true) "filtry bezpieczeństwa" else null
        }
    }

    private fun geminiCandidateText(candidate: JSONObject): String? {
        if (geminiCandidateBlockReason(candidate) != null) return null
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: return null
        return (0 until parts.length()).mapNotNull { index ->
            val part = parts.optJSONObject(index) ?: return@mapNotNull null
            if (part.opt("thought") == true) return@mapNotNull null
            (part.opt("text") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        }.joinToString("\n").trim().takeIf { it.isNotEmpty() }
    }

    private fun geminiCandidateWasTruncated(candidate: JSONObject): Boolean =
        candidate.optString("finishReason").equals("MAX_TOKENS", ignoreCase = true)

    /** Reads JSON token counters without JSONObject's permissive numeric/string coercion. */
    private fun exactNonNegativeCount(obj: JSONObject?, key: String, defaultIfMissing: Long? = null): Long? {
        if (obj == null || !obj.has(key)) return defaultIfMissing
        if (obj.isNull(key)) return null
        val value = obj.opt(key)
        val count = when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> return null
        }
        return count.takeIf { it >= 0L }
    }

    /** Optional metadata must be absent or an actual JSON object; malformed shapes cannot mean zero usage. */
    private fun optionalJsonObjectFieldIsValid(obj: JSONObject?, key: String): Boolean {
        if (obj == null || !obj.has(key)) return true
        return obj.opt(key) is JSONObject
    }

    private fun preferredUsageCount(
        primary: JSONObject?, primaryKey: String, fallback: JSONObject?, fallbackKey: String
    ): Long? = if (primary?.has(primaryKey) == true) {
        exactNonNegativeCount(primary, primaryKey)
    } else {
        exactNonNegativeCount(fallback, fallbackKey)
    }

    private fun validUsageBreakdown(
        input: Long?, output: Long?, reportedTotal: Long?, cached: Long?, reasoning: Long?,
        reportedTotalFieldValid: Boolean = true,
        cacheWrite: Long? = 0L,
        cacheWrite1h: Long? = 0L
    ): Boolean {
        if (!reportedTotalFieldValid || input == null || output == null || cached == null || reasoning == null || cacheWrite == null || cacheWrite1h == null) return false
        val cachedAndWritten = try { Math.addExact(Math.addExact(cached, cacheWrite), cacheWrite1h) } catch (_: ArithmeticException) { return false }
        if (cachedAndWritten > input || reasoning > output) return false
        val sum = try { Math.addExact(input, output) } catch (_: ArithmeticException) { return false }
        return reportedTotal == null || reportedTotal == sum
    }

    private fun chatInternal(config: ProviderConfig, systemPrompt: String, userText: String, attachmentMime: String, attachmentBase64: String,
                             history: List<ConversationTurn>): ChatResponse = when (config.kind) {
        ProviderKind.ANTHROPIC -> {
            val root = config.baseUrl.trimEnd('/').ifBlank { "https://api.anthropic.com/v1" }
            val endpoint = if (root.endsWith("/messages")) root else "$root/messages"
            val contentBlocks = JSONArray().put(JSONObject().put("type", "text").put("text", userText))
            if (attachmentBase64.isNotBlank()) {
                when {
                    attachmentMime.startsWith("image/") -> contentBlocks.put(JSONObject().put("type", "image").put("source", JSONObject().put("type", "base64").put("media_type", attachmentMime).put("data", attachmentBase64)))
                    attachmentMime == "application/pdf" -> contentBlocks.put(JSONObject().put("type", "document").put("source", JSONObject().put("type", "base64").put("media_type", "application/pdf").put("data", attachmentBase64)))
                    else -> throw ProviderException(null, "Ten typ załącznika nie jest obsługiwany przez Anthropic.", category = "UNSUPPORTED_ATTACHMENT")
                }
            }
            val messages = ProviderConversationPayloads.anthropic(history, contentBlocks)
            val result = requestWithRetry(endpoint, "POST", config.apiKey,
                JSONObject().put("model", config.model).put("max_tokens", 4096).put("system", systemPrompt).put("messages", messages),
                authHeader = "x-api-key", extraHeaders = mapOf("anthropic-version" to "2023-06-01"))
            val content = result.optJSONArray("content")
                ?: throw ProviderException(null, "Anthropic zwrócił odpowiedź bez tablicy content.", category = "INVALID_RESPONSE")
            val text = (0 until content.length()).mapNotNull { index ->
                content.optJSONObject(index)?.takeIf { it.optString("type") == "text" }
                    ?.opt("text") as? String
            }.joinToString("\n").trim()
            if (text.isBlank()) throw ProviderException(null, "Anthropic nie zwrócił tekstowej treści odpowiedzi.", category = "INVALID_RESPONSE")

            val usageObj = result.optJSONObject("usage")
            // Anthropic reports uncached input, cache reads, and cache writes separately.
            // All three are billable input, but reads and writes can have different rates.
            val uncachedInput = exactNonNegativeCount(usageObj, "input_tokens")
            val output = exactNonNegativeCount(usageObj, "output_tokens")
            val cacheRead = exactNonNegativeCount(usageObj, "cache_read_input_tokens", 0L)
            val cacheCreationTotal = exactNonNegativeCount(usageObj, "cache_creation_input_tokens", 0L)
            val cacheCreation = usageObj?.optJSONObject("cache_creation")
            val cacheWrite = if (cacheCreation != null) {
                exactNonNegativeCount(cacheCreation, "ephemeral_5m_input_tokens", 0L)
            } else cacheCreationTotal
            val cacheWrite1h = if (cacheCreation != null) {
                exactNonNegativeCount(cacheCreation, "ephemeral_1h_input_tokens", 0L)
            } else 0L
            val cacheWriteSum = if (cacheWrite != null && cacheWrite1h != null) {
                runCatching { Math.addExact(cacheWrite, cacheWrite1h) }.getOrNull()
            } else null
            val cacheBreakdownValid = cacheCreation == null ||
                (cacheCreationTotal != null && cacheWriteSum != null && cacheCreationTotal == cacheWriteSum)
            val cached = cacheRead
            val input = if (uncachedInput != null && cached != null && cacheWriteSum != null) {
                runCatching { Math.addExact(Math.addExact(uncachedInput, cached), cacheWriteSum) }.getOrNull()
            } else null
            val reasoningDetails = usageObj?.optJSONObject("output_tokens_details")
            val reasoning = exactNonNegativeCount(reasoningDetails, "thinking_tokens", 0L)
            val reasoningKnown = reasoningDetails?.has("thinking_tokens") == true &&
                reasoningDetails?.isNull("thinking_tokens") == false && reasoning != null
            val metadataObjectsValid =
                optionalJsonObjectFieldIsValid(usageObj, "cache_creation") &&
                    optionalJsonObjectFieldIsValid(usageObj, "output_tokens_details")
            val realUsage = metadataObjectsValid && cacheBreakdownValid && validUsageBreakdown(
                input, output, null, cached, reasoning, cacheWrite = cacheWrite, cacheWrite1h = cacheWrite1h
            )
            val finalInput = if (realUsage) input!! else (systemPrompt.length.toLong() + history.sumOf { it.content.length.toLong() } + userText.length.toLong()) / 4L
            val finalOutput = if (realUsage) output!! else text.length / 4.toLong()
            val finalTotal = if (realUsage) Math.addExact(finalInput, finalOutput) else finalInput + finalOutput
            val finalCached = if (realUsage) cached!! else 0L
            val finalCacheWrite = if (realUsage) cacheWrite!! else 0L
            val finalCacheWrite1h = if (realUsage) cacheWrite1h!! else 0L
            val finalReasoning = if (realUsage) reasoning!! else 0L
            val status = if (realUsage) "REAL" else "ESTIMATED"

            ChatResponse(text, TokenUsageResult(finalInput, finalOutput, finalTotal, finalReasoning, finalCached, status, finalCacheWrite, finalCacheWrite1h, realUsage && reasoningKnown), providerId = config.id, model = responseModel(result, config.model))
        }
        ProviderKind.OPENAI_COMPATIBLE -> {
            val root = config.baseUrl.trimEnd('/')
            val endpoint = if (root.endsWith("/chat/completions")) root else "$root/chat/completions"
            val userContent: Any = if (attachmentBase64.isBlank()) userText else {
                if (attachmentMime == "application/pdf") throw ProviderException(null, "Ten endpoint OpenAI-compatible nie otrzymuje PDF jako załącznika. Wybierz Gemini lub Anthropic albo wklej tekst z PDF.", category = "UNSUPPORTED_ATTACHMENT")
                if (!attachmentMime.startsWith("image/")) throw ProviderException(null, "Ten typ załącznika nie jest obsługiwany.", category = "UNSUPPORTED_ATTACHMENT")
                JSONArray().put(JSONObject().put("type", "text").put("text", userText))
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:$attachmentMime;base64,$attachmentBase64")))
            }
            val messages = ProviderConversationPayloads.openAi(systemPrompt, history, userContent)
            val result = requestWithRetry(endpoint, "POST", config.apiKey,
                JSONObject().put("model", config.model).put("messages", messages))

            val choices = result.optJSONArray("choices")?.takeIf { it.length() > 0 }
                ?: throw ProviderException(null, "Dostawca zwrócił pustą lub nieprawidłową tablicę choices.", category = "INVALID_RESPONSE")
            val message = choices.optJSONObject(0)?.optJSONObject("message")
                ?: throw ProviderException(null, "Dostawca nie zwrócił obiektu message w pierwszym wyborze.", category = "INVALID_RESPONSE")
            val text = openAiResponseText(message)
                ?: throw ProviderException(null, "Dostawca nie zwrócił tekstowej treści message.content ani message.refusal.", category = "INVALID_RESPONSE")

            val usageObj = result.optJSONObject("usage")
            val input = preferredUsageCount(usageObj, "prompt_tokens", result, "prompt_eval_count")
            val output = preferredUsageCount(usageObj, "completion_tokens", result, "eval_count")
            val reportedTotal = exactNonNegativeCount(usageObj, "total_tokens")
            val reportedTotalFieldValid = usageObj == null || !usageObj.has("total_tokens") || reportedTotal != null
            val promptDetails = usageObj?.optJSONObject("prompt_tokens_details")
            val cached = exactNonNegativeCount(promptDetails, "cached_tokens", 0L)
            val cacheWriteRaw = exactNonNegativeCount(promptDetails, "cache_write_tokens", 0L)
            val hasTtlBreakdown = promptDetails?.has("cache_write_5m_tokens") == true ||
                promptDetails?.has("cache_write_1h_tokens") == true ||
                usageObj?.has("claude_cache_creation_5_m_tokens") == true ||
                usageObj?.has("claude_cache_creation_1_h_tokens") == true
            val cacheWrite = when {
                promptDetails?.has("cache_write_5m_tokens") == true ->
                    exactNonNegativeCount(promptDetails, "cache_write_5m_tokens", 0L)
                usageObj?.has("claude_cache_creation_5_m_tokens") == true ->
                    exactNonNegativeCount(usageObj, "claude_cache_creation_5_m_tokens", 0L)
                hasTtlBreakdown -> 0L
                else -> cacheWriteRaw
            }
            val cacheWrite1h = when {
                promptDetails?.has("cache_write_1h_tokens") == true ->
                    exactNonNegativeCount(promptDetails, "cache_write_1h_tokens", 0L)
                usageObj?.has("claude_cache_creation_1_h_tokens") == true ->
                    exactNonNegativeCount(usageObj, "claude_cache_creation_1_h_tokens", 0L)
                else -> 0L
            }
            val reasoningDetails = usageObj?.optJSONObject("completion_tokens_details")
            val reasoning = exactNonNegativeCount(reasoningDetails, "reasoning_tokens", 0L)
            val reasoningKnown = reasoningDetails?.has("reasoning_tokens") == true &&
                reasoningDetails?.isNull("reasoning_tokens") == false && reasoning != null
            val metadataObjectsValid =
                optionalJsonObjectFieldIsValid(usageObj, "prompt_tokens_details") &&
                    optionalJsonObjectFieldIsValid(usageObj, "completion_tokens_details")
            val realUsage = metadataObjectsValid && validUsageBreakdown(input, output, reportedTotal, cached, reasoning, reportedTotalFieldValid, cacheWrite, cacheWrite1h)

            val finalInput = if (realUsage) input!! else (systemPrompt.length.toLong() + history.sumOf { it.content.length.toLong() } + userText.length.toLong()) / 4L
            val finalOutput = if (realUsage) output!! else text.length / 4.toLong()
            val finalTotal = if (realUsage) Math.addExact(finalInput, finalOutput) else finalInput + finalOutput
            val finalCached = if (realUsage) cached!! else 0L
            val finalCacheWrite = if (realUsage) cacheWrite!! else 0L
            val finalCacheWrite1h = if (realUsage) cacheWrite1h!! else 0L
            val finalReasoning = if (realUsage) reasoning!! else 0L
            val status = if (realUsage) "REAL" else "ESTIMATED"

            ChatResponse(text, TokenUsageResult(finalInput, finalOutput, finalTotal, finalReasoning, finalCached, status, finalCacheWrite, finalCacheWrite1h, realUsage && reasoningKnown), providerId = config.id, model = responseModel(result, config.model))
        }
        ProviderKind.GEMINI -> {
            val root = config.baseUrl.trimEnd('/')
            if (root.contains("/openai")) {
                // Official Google Gemini OpenAI-compatible endpoint: https://generativelanguage.googleapis.com/v1beta/openai/
                val endpoint = if (root.endsWith("/chat/completions")) root else "$root/chat/completions"
                val messages = ProviderConversationPayloads.openAi(systemPrompt, history, userText)
                val result = requestWithRetry(endpoint, "POST", config.apiKey,
                    JSONObject().put("model", config.model).put("messages", messages),
                    authHeader = "Authorization")
                val choices = result.optJSONArray("choices")?.takeIf { it.length() > 0 }
                    ?: throw ProviderException(null, "Gemini OpenAI-compatible zwrócił pustą lub nieprawidłową tablicę choices.", category = "INVALID_RESPONSE")
                val message = choices.optJSONObject(0)?.optJSONObject("message")
                    ?: throw ProviderException(null, "Gemini OpenAI-compatible nie zwrócił obiektu message.", category = "INVALID_RESPONSE")
                val text = openAiResponseText(message)
                    ?: throw ProviderException(null, "Gemini OpenAI-compatible nie zwrócił tekstowej treści message.content ani message.refusal.", category = "INVALID_RESPONSE")

                val usageObj = result.optJSONObject("usage")
                val input = exactNonNegativeCount(usageObj, "prompt_tokens")
                val output = exactNonNegativeCount(usageObj, "completion_tokens")
                val reportedTotal = exactNonNegativeCount(usageObj, "total_tokens")
                val reportedTotalFieldValid = usageObj == null || !usageObj.has("total_tokens") || reportedTotal != null
                val promptDetails = usageObj?.optJSONObject("prompt_tokens_details")
                val cached = exactNonNegativeCount(promptDetails, "cached_tokens", 0L)
                val cacheWrite = exactNonNegativeCount(promptDetails, "cache_write_tokens", 0L)
                val cacheWrite1h = exactNonNegativeCount(promptDetails, "cache_write_1h_tokens", 0L)
                val reasoningDetails = usageObj?.optJSONObject("completion_tokens_details")
                val reasoning = exactNonNegativeCount(reasoningDetails, "reasoning_tokens", 0L)
                val reasoningKnown = reasoningDetails?.has("reasoning_tokens") == true
                val metadataObjectsValid =
                    optionalJsonObjectFieldIsValid(usageObj, "prompt_tokens_details") &&
                        optionalJsonObjectFieldIsValid(usageObj, "completion_tokens_details")
                val realUsage = metadataObjectsValid && validUsageBreakdown(input, output, reportedTotal, cached, reasoning, reportedTotalFieldValid, cacheWrite, cacheWrite1h)
                val finalInput = if (realUsage) input!! else (systemPrompt.length.toLong() + history.sumOf { it.content.length.toLong() } + userText.length.toLong()) / 4L
                val finalOutput = if (realUsage) output!! else text.length / 4L
                val finalTotal = if (realUsage) Math.addExact(finalInput, finalOutput) else finalInput + finalOutput
                val finalCached = if (realUsage) cached!! else 0L
                val finalCacheWrite = if (realUsage) cacheWrite!! else 0L
                val finalCacheWrite1h = if (realUsage) cacheWrite1h!! else 0L
                val status = if (realUsage) "REAL" else "ESTIMATED"
                ChatResponse(text, TokenUsageResult(finalInput, finalOutput, finalTotal, if (realUsage) reasoning!! else 0L, finalCached, status, finalCacheWrite, finalCacheWrite1h, realUsage && reasoningKnown), providerId = config.id, model = responseModel(result, config.model))
            } else {
                // Native Gemini REST API
                val normalizedKey = ProviderHttpAuth.normalizeApiKey(config.apiKey)
                val keyQuery = if (normalizedKey.isNotBlank()) {
                    "?key=${java.net.URLEncoder.encode(normalizedKey, "UTF-8")}"
                } else ""
                val endpoint = "$root/models/${config.model}:generateContent$keyQuery"
                val parts = JSONArray().put(JSONObject().put("text", userText))
                if (attachmentBase64.isNotBlank()) {
                    if (!(attachmentMime.startsWith("image/") || attachmentMime == "application/pdf")) throw ProviderException(null, "Gemini: obsługiwane załączniki to obrazy i PDF.", category = "UNSUPPORTED_ATTACHMENT")
                    parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", attachmentMime).put("data", attachmentBase64)))
                }
                val contents = ProviderConversationPayloads.geminiContents(history, parts)
                val requestBody = ProviderConversationPayloads.geminiNativeRequest(systemPrompt, contents)
                val result = requestWithRetry(endpoint, "POST", "", requestBody)
                val candidates = result.optJSONArray("candidates")?.takeIf { it.length() > 0 }
                if (candidates == null) {
                    val blockReason = geminiBlockReason(
                        result.optJSONObject("promptFeedback")?.optString("blockReason")
                    )
                    if (blockReason != null) {
                        throw ProviderException(null, "Gemini zablokował odpowiedź: $blockReason.", category = "CONTENT_BLOCKED")
                    }
                    throw ProviderException(null, "Gemini nie zwrócił żadnego kandydata odpowiedzi.", category = "INVALID_RESPONSE")
                }
                val text = (0 until candidates.length()).mapNotNull { index ->
                    candidates.optJSONObject(index)?.let(::geminiCandidateText)
                }.firstOrNull()
                if (text.isNullOrBlank()) {
                    val candidateBlock = (0 until candidates.length()).mapNotNull { index ->
                        candidates.optJSONObject(index)?.let(::geminiCandidateBlockReason)
                    }.firstOrNull()
                    val blockReason = candidateBlock ?: geminiBlockReason(
                        result.optJSONObject("promptFeedback")?.optString("blockReason")
                    )
                    if (blockReason != null) {
                        throw ProviderException(null, "Gemini zablokował odpowiedź: $blockReason.", category = "CONTENT_BLOCKED")
                    }
                    val wasTruncated = (0 until candidates.length()).any { index ->
                        candidates.optJSONObject(index)?.let(::geminiCandidateWasTruncated) == true
                    }
                    if (wasTruncated) {
                        throw ProviderException(null, "Gemini zakończył generowanie przed zwróceniem tekstu (limit tokenów).", category = "RESPONSE_TRUNCATED")
                    }
                    throw ProviderException(null, "Gemini nie zwrócił tekstowej treści odpowiedzi.", category = "INVALID_RESPONSE")
                }

                val meta = result.optJSONObject("usageMetadata")
                val input = exactNonNegativeCount(meta, "promptTokenCount")
                val output = exactNonNegativeCount(meta, "candidatesTokenCount")
                val total = exactNonNegativeCount(meta, "totalTokenCount")
                val totalFieldValid = meta == null || !meta.has("totalTokenCount") || total != null
                val cached = exactNonNegativeCount(meta, "cachedContentTokenCount", 0L)
                val reasoning = exactNonNegativeCount(meta, "thoughtsTokenCount", 0L)
                val reasoningKnown = meta?.has("thoughtsTokenCount") == true &&
                    meta?.isNull("thoughtsTokenCount") == false && reasoning != null
                val realUsage = validUsageBreakdown(input, output, total, cached, reasoning, totalFieldValid)

                val finalInput = if (realUsage) input!! else (systemPrompt.length.toLong() + history.sumOf { it.content.length.toLong() } + userText.length.toLong()) / 4L
                val finalOutput = if (realUsage) output!! else text.length / 4.toLong()
                val finalTotal = if (realUsage) Math.addExact(finalInput, finalOutput) else finalInput + finalOutput
                val finalCached = if (realUsage) cached!! else 0L
                val finalReasoning = if (realUsage) reasoning!! else 0L
                val status = if (realUsage) "REAL" else "ESTIMATED"

                ChatResponse(text, TokenUsageResult(finalInput, finalOutput, finalTotal, finalReasoning, finalCached, status, reasoningTokensKnown = realUsage && reasoningKnown),
                    providerId = config.id, model = responseModel(result, config.model, "modelVersion"))
            }
        }
    }

    /**
     * Model discovery is an independent operation: it must not be cancelled merely because
     * another chat scope starts, but it must remain cancellable by an explicit global teardown.
     */
    /** Reject malformed model-catalog envelopes instead of silently presenting an empty catalog. */
    private fun requireModelArray(json: JSONObject, field: String): JSONArray {
        val value = json.opt(field)
        if (value !is JSONArray) {
            throw ProviderException(null, "Dostawca zwrócił nieprawidłową listę modeli (pole $field).", category = "INVALID_RESPONSE")
        }
        return value
    }

    fun discoverModelDetails(
        config: ProviderConfig,
        scope: RequestScope = beginRequestScope()
    ): List<ProviderModelInfo> {
        if (isCancelled(scope)) throw cancelledException()
        val previousScope = requestScopeLocal.get()
        val previousLanOptIn = allowInsecureLanOllamaLocal.get()
        requestScopeLocal.set(scope)
        allowInsecureLanOllamaLocal.set(config.allowInsecureLanOllama)
        return try {
            when (config.kind) {
                ProviderKind.ANTHROPIC -> {
                    val root = config.baseUrl.trimEnd('/').ifBlank { "https://api.anthropic.com/v1" }
                    val json = requestWithRetry("$root/models", "GET", config.apiKey, authHeader = "x-api-key", extraHeaders = mapOf("anthropic-version" to "2023-06-01"))
                    val arr = requireModelArray(json, "data")
                    (0 until arr.length()).mapNotNull { i ->
                        val o = arr.optJSONObject(i) ?: return@mapNotNull null
                        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        ProviderModelInfo(id, o.optString("display_name", id), o.optLong("context_length", -1L).takeIf { it > 0 })
                    }.sortedBy { it.id }
                }
                ProviderKind.OPENAI_COMPATIBLE -> {
                    val root = config.baseUrl.trimEnd('/').removeSuffix("/chat/completions")
                    val json = requestWithRetry("$root/models", "GET", config.apiKey)
                    val arr = requireModelArray(json, "data")
                    val isOpenRouter = root.contains("openrouter.ai", true)
                    (0 until arr.length()).mapNotNull { i ->
                        val o = arr.optJSONObject(i) ?: return@mapNotNull null
                        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val pricing = o.optJSONObject("pricing")
                        val promptRaw = pricing?.optString("prompt")
                        val completionRaw = pricing?.optString("completion")
                        val cachedReadRaw = pricing?.optString("input_cache_read")
                        val cachedWriteRaw = pricing?.optString("input_cache_write")
                        val cachedWrite1hRaw = pricing?.optString("input_cache_write_1h")
                        val reasoningRaw = pricing?.optString("internal_reasoning")
                        val prompt = promptRaw?.toDoubleOrNull()?.times(1_000_000.0)
                            ?.takeIf { it.isFinite() && it >= 0.0 }
                        val completion = completionRaw?.toDoubleOrNull()?.times(1_000_000.0)
                            ?.takeIf { it.isFinite() && it >= 0.0 }
                        val cachedRead = cachedReadRaw?.toDoubleOrNull()?.times(1_000_000.0)
                            ?.takeIf { it.isFinite() && it >= 0.0 }
                        val cachedWrite = cachedWriteRaw?.toDoubleOrNull()?.times(1_000_000.0)
                            ?.takeIf { it.isFinite() && it >= 0.0 }
                        val cachedWrite1h = cachedWrite1hRaw?.toDoubleOrNull()?.times(1_000_000.0)
                            ?.takeIf { it.isFinite() && it >= 0.0 }
                        val reasoning = reasoningRaw?.toDoubleOrNull()?.times(1_000_000.0)
                            ?.takeIf { it.isFinite() && it >= 0.0 }
                        val invalidPriceMetadata =
                            (o.has("pricing") && !o.isNull("pricing") && pricing == null) ||
                                (pricing != null && (
                                    (pricing.has("prompt") && prompt == null) ||
                                        (pricing.has("completion") && completion == null) ||
                                        (pricing.has("input_cache_read") && cachedRead == null) ||
                                        (pricing.has("input_cache_write") && cachedWrite == null) ||
                                        (pricing.has("input_cache_write_1h") && cachedWrite1h == null) ||
                                        (pricing.has("internal_reasoning") && reasoning == null)
                                    ))
                        val free = resolveOpenRouterFreePricing(
                            id, isOpenRouter, prompt, completion, cachedRead, cachedWrite,
                            reasoning, cachedWrite1h, invalidPriceMetadata
                        )
                        ProviderModelInfo(
                            id = id,
                            name = o.optString("name", id),
                            contextLength = o.optLong("context_length", -1L).takeIf { it > 0 },
                            promptPricePerMillion = if (invalidPriceMetadata) null else prompt,
                            completionPricePerMillion = if (invalidPriceMetadata) null else completion,
                            freeByPricing = free,
                            description = o.optString("description", ""),
                            cachedPromptPricePerMillion = cachedRead,
                            cachedPromptWritePricePerMillion = cachedWrite,
                            cachedPromptWrite1hPricePerMillion = cachedWrite1h,
                            internalReasoningPricePerMillion = reasoning
                        )
                    }.sortedBy { it.id }
                }
                ProviderKind.GEMINI -> {
                    val root = config.baseUrl.trimEnd('/').ifBlank { "https://generativelanguage.googleapis.com/v1beta" }
                    if (root.contains("/openai")) {
                        val json = requestWithRetry("$root/models", "GET", config.apiKey)
                        val arr = requireModelArray(json, "data")
                        (0 until arr.length()).mapNotNull { i ->
                            val o = arr.optJSONObject(i) ?: return@mapNotNull null
                            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                            ProviderModelInfo(id, o.optString("name", id), o.optLong("context_length", -1L).takeIf { it > 0 })
                        }.sortedBy { it.id }
                    } else {
                        val normalizedKey = ProviderHttpAuth.normalizeApiKey(config.apiKey)
                        val keyQuery = if (normalizedKey.isNotBlank()) {
                            "?key=${java.net.URLEncoder.encode(normalizedKey, "UTF-8")}"
                        } else ""
                        val json = requestWithRetry("$root/models$keyQuery", "GET", "")
                        val arr = requireModelArray(json, "models")
                        (0 until arr.length()).mapNotNull { i ->
                            val o = arr.optJSONObject(i) ?: return@mapNotNull null
                            val id = o.optString("name").removePrefix("models/").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                            ProviderModelInfo(id, o.optString("displayName", id), o.optLong("inputTokenLimit", -1L).takeIf { it > 0 }, description = o.optString("description", ""))
                        }.sortedBy { it.id }
                    }
                }
            }
        } finally {
            if (previousScope == null) requestScopeLocal.remove() else requestScopeLocal.set(previousScope)
            if (previousLanOptIn == null) allowInsecureLanOllamaLocal.remove() else allowInsecureLanOllamaLocal.set(previousLanOptIn)
        }
    }

    fun discoverModels(config: ProviderConfig): List<String> = discoverModelDetails(config).map { it.id }
}
