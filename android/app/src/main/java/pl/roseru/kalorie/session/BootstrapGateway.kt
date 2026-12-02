package pl.roseru.kalorie.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import pl.roseru.kalorie.core.BootstrapProtocol
import pl.roseru.kalorie.core.SessionIdentity
import pl.roseru.kalorie.core.RankingConsentAttempt
import pl.roseru.kalorie.core.RankingQuery
import pl.roseru.kalorie.core.NemesisQuery
import pl.roseru.kalorie.core.NemesisReadProtocol
import pl.roseru.kalorie.core.PhotoHttpRequest
import pl.roseru.kalorie.core.NemesisAttempt
import pl.roseru.kalorie.core.catalog.StrictJson
import pl.roseru.kalorie.data.OwnerLease
import pl.roseru.kalorie.core.sync.SnapshotQuery
import pl.roseru.kalorie.core.sync.SnapshotProtocol
import pl.roseru.kalorie.core.sync.PushBatch
import pl.roseru.kalorie.core.sync.SyncProtocolScope
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import pl.roseru.kalorie.core.network.RestExchange
import pl.roseru.kalorie.core.network.RestResponse
import pl.roseru.kalorie.core.network.apiBaseUrl

/** Captured credentials stay internal and are never part of UI state or a generated toString. */
internal class ApiSession(val identity: SessionIdentity, val lease: OwnerLease,
    internal val accessToken: String, internal val authState: String, internal val revision: Long) {
    override fun toString() = "ApiSession(redacted)"
}

internal class BootstrapHttpResult(val status: Int, val body: ByteArray, val retryAfter: String? = null, val etag: String? = null) {
    override fun toString() = "BootstrapHttpResult(status=$status)"
}

internal interface BootstrapGateway {
    suspend fun post(session: ApiSession, operationId: String, beforeSend: suspend () -> Unit): BootstrapHttpResult
}

internal interface ProfileGateway {
    suspend fun get(session: ApiSession, beforeSend: suspend () -> Unit): BootstrapHttpResult
}
internal interface PhotoCapabilitiesGateway : ProfileGateway
internal class HttpsPhotoCapabilitiesGateway(base: String,
    private val transport: RestExchange) : PhotoCapabilitiesGateway {
    private val url = URL(apiBaseUrl(base) + "/ai/capabilities")
    override suspend fun get(session: ApiSession, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(url, "GET", session, null, transport, beforeSend, requireNoStore = true, privateErrors = true)
}
internal interface MotivationGateway : ProfileGateway
internal interface RankingGateway {
    suspend fun get(session: ApiSession, query: RankingQuery, beforeSend: suspend () -> Unit): BootstrapHttpResult
}
internal interface NemesisGateway {
    suspend fun get(session: ApiSession, epoch: String, query: NemesisQuery, beforeSend: suspend () -> Unit): BootstrapHttpResult
}
internal interface NemesisWriteGateway {
    suspend fun send(session: ApiSession, request: NemesisAttempt, beforeSend: suspend () -> Unit): BootstrapHttpResult
}
internal interface RankingConsentGateway {
    suspend fun put(session: ApiSession, request: RankingConsentAttempt, beforeSend: suspend () -> Unit): BootstrapHttpResult
}
internal interface SnapshotGateway {
    suspend fun get(session: ApiSession, query: SnapshotQuery, beforeSend: suspend () -> Unit): BootstrapHttpResult
}

internal object BootstrapHttpProtocol {
    const val MAX_BYTES = 65_536
    fun endpoint(base: String): URL = URL(apiBaseUrl(base) + "/me/bootstrap")
    /** No server text is displayed/logged. Only strictly shaped codes drive decisions. */
    fun errorCode(body: ByteArray): String {
        require(body.size in 1..MAX_BYTES)
        val json = StrictJson.read(body)
        require(json.keys().asSequence().toSet() == setOf("code", "message", "details", "request_id"))
        val code = json.get("code") as String
        require(Regex("[a-z][a-z0-9_]{0,99}").matches(code))
        require((json.get("message") as String).length <= 4096)
        require(BootstrapProtocol.uuid.matches(json.get("request_id") as String))
        val details = json.get("details") as JSONArray
        require(details.length() <= 20)
        for (index in 0 until details.length()) {
            val detail = details.getJSONObject(index)
            require(detail.keys().asSequence().toSet() == setOf("field", "reason"))
            require((detail.get("field") as String).length <= 255 && (detail.get("reason") as String).length <= 4096)
        }
        return code
    }
    fun retrySeconds(value: String?, nowMillis: Long): Long {
        if (value == null || value.length > 128) return 30
        val trimmed = value.trim()
        if (Regex("[0-9]{1,12}").matches(trimmed)) return trimmed.toLong()
        return try {
            val target = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            if (target <= nowMillis) 0 else Math.addExact(Math.subtractExact(target, nowMillis), 999) / 1000
        } catch (_: Exception) { 30 }
    }
    fun read(stream: InputStream, maxBytes: Int = MAX_BYTES, beforeRead: () -> Unit = {}): ByteArray {
        require(maxBytes in 1..SnapshotProtocol.MAX_BYTES)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            beforeRead()
            val count = stream.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - output.size()))
            if (count == -1) break
            output.write(buffer, 0, count)
            require(output.size() <= maxBytes)
        }
        return output.toByteArray()
    }
}

/** System TLS/hostname verification; no redirects, caches, body or application-level retries. */
internal class HttpsBootstrapGateway(base: String,
    private val transport: RestExchange) : BootstrapGateway {
    private val url = BootstrapHttpProtocol.endpoint(base)
    override suspend fun post(session: ApiSession, operationId: String, beforeSend: suspend () -> Unit): BootstrapHttpResult {
        require(BootstrapProtocol.uuid.matches(operationId))
        return HttpsJsonTransport.request(url, "POST", session, operationId, transport, beforeSend)
    }
}

internal class HttpsProfileGateway(base: String,
    private val transport: RestExchange) : ProfileGateway {
    private val url = URL(apiBaseUrl(base) + "/me")
    override suspend fun get(session: ApiSession, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(url, "GET", session, null, transport, beforeSend)
}
internal class HttpsMotivationGateway(base: String,
    private val transport: RestExchange) : MotivationGateway {
    private val url = URL(apiBaseUrl(base) + "/me/motivation")
    override suspend fun get(session: ApiSession, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(url, "GET", session, null, transport, beforeSend, requireNoStore = true)
}
internal class HttpsSnapshotGateway(base: String,
    private val transport: RestExchange) : SnapshotGateway {
    private val endpoint = apiBaseUrl(base) + "/sync/pull"
    override suspend fun get(session: ApiSession, query: SnapshotQuery, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(URL(endpoint + "?" + query.encoded()), "GET", session, null, transport, beforeSend, SnapshotProtocol.MAX_BYTES,
            requireNoStore=true,privateErrors=true,syncScope=query.protocolScope)
}

internal class HttpsRankingConsentGateway(base: String,
    private val transport: RestExchange) : RankingConsentGateway {
    private val url = URL(apiBaseUrl(base) + "/me/consents")
    override suspend fun put(session: ApiSession, request: RankingConsentAttempt, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(url, "PUT", session, request.key, transport, beforeSend, requireNoStore = true, consent = request)
}

internal class HttpsRankingGateway(base: String,
    private val transport: RestExchange) : RankingGateway {
    private val endpoint = apiBaseUrl(base) + "/ranking"
    override suspend fun get(session: ApiSession, query: RankingQuery, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(URL(endpoint + "?" + query.encoded()), "GET", session, null, transport, beforeSend, requireNoStore = true)
}

internal class HttpsNemesisGateway(base: String,
    private val transport: RestExchange) : NemesisGateway {
    private val endpoint = apiBaseUrl(base)
    override suspend fun get(session: ApiSession, epoch: String, query: NemesisQuery, beforeSend: suspend () -> Unit): BootstrapHttpResult =
        HttpsJsonTransport.request(URL(endpoint + query.path()), "GET", session, null, transport, beforeSend,
            NemesisReadProtocol.MAX_BYTES, requireNoStore = true, syncEpoch = epoch, privateErrors = true)
}

/** Shared bounded transport; callers cannot supply an arbitrary URL or extra headers. */
internal class HttpsNemesisWriteGateway(base: String,
    private val transport: RestExchange) : NemesisWriteGateway {
    private val endpoint = apiBaseUrl(base)
    override suspend fun send(session: ApiSession, request: NemesisAttempt, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(URL(endpoint + request.command.path()), request.command.method, session, request.key, transport, beforeSend,
            NemesisReadProtocol.MAX_BYTES, requireNoStore = true, syncEpoch = request.epoch, privateErrors = true, nemesis = request)
}

internal object HttpsJsonTransport {
    suspend fun request(url: URL, method: String, session: ApiSession, key: String?,
        transport: RestExchange, beforeSend: suspend () -> Unit,
        maxBytes: Int = BootstrapHttpProtocol.MAX_BYTES, requireNoStore: Boolean = false,
        consent: RankingConsentAttempt? = null, syncEpoch: String? = null, privateErrors: Boolean = false,
        nemesis: NemesisAttempt? = null, photo: PhotoHttpRequest? = null, push: PushBatch? = null,
        syncScope:SyncProtocolScope?=null) : BootstrapHttpResult {
        syncEpoch?.let(NemesisReadProtocol::uuid)
        require(listOfNotNull(consent, nemesis, photo, push).size <= 1)
        if (nemesis != null) require(key == nemesis.key && syncEpoch == nemesis.epoch && method == nemesis.command.method)
        if (photo != null) require(key == photo.key && syncEpoch == photo.epoch && method == photo.method &&
            url.path == "/api/v1" + photo.path)
        if (push != null) require(method == "POST" && key == null && syncEpoch == null &&
            url.path == "/api/v1/sync/push" && url.query == null)
        if(syncScope!=null)require(method=="GET" && url.path=="/api/v1/sync/pull" &&
            key==null && syncEpoch==null && listOfNotNull(consent,nemesis,photo,push).isEmpty())
        val payload = consent?.body() ?: nemesis?.command?.body() ?: photo?.body() ?: push?.body()
        require(session.accessToken.isNotBlank() && session.accessToken.length <= 65_536 &&
            session.accessToken.none { it.isWhitespace() || it.isISOControl() })
        val headers = privateJsonHeaders(session)
        key?.let { headers["Idempotency-Key"] = it }
        syncEpoch?.let { headers["X-Sync-Epoch"] = it }
        (push?.protocolScope ?: syncScope)?.capability?.let { headers["X-Sync-Capability"] = it }
        if (consent != null) {
            require(method == "PUT" && key == consent.key)
            headers["If-Match"] = "\"${consent.baseRevision}\""
            consent.consentEpoch?.let { headers["X-Ranking-Consent-Epoch"] = it }
        }
        nemesis?.command?.baseRevision?.let { headers["If-Match"] = "\"$it\"" }
        if (payload != null) headers["Content-Type"] = photo?.contentType ?: JSON_REQUEST_TYPE
        val deadline = System.nanoTime() + 30_000_000_000L
        val result = transport.exchange(url, method, headers, payload, beforeSend = beforeSend) { response ->
            val status = response.status
            require(status in 200..599 && status !in 300..399)
            if (MealPushObservation.ENABLED && push != null) MealPushObservation.record(
                push.sha256, method, url.path, status, response.header("Cache-Control"), response.header("X-Request-ID")
            )
            if (ApiReadObservation.ENABLED && method == "GET" &&
                url.path in setOf("/api/v1/me", "/api/v1/me/motivation")) ApiReadObservation.record(
                method, url.path, status, response.header("Cache-Control"), response.header("X-Request-ID")
            )
            val retryAfter = response.header("Retry-After")
            // Proxies can return HTML overload responses. Retain the delay and skip the body.
            if (status == 429 || status == 503) return@exchange BootstrapHttpResult(status, ByteArray(0), retryAfter)
            val bytes = readJsonResponse(response, maxBytes, requireNoStore && (status == 200 || privateErrors))
            val etag = if (consent != null) response.header("ETag")?.also { require(it.length <= 32) } else null
            BootstrapHttpResult(status, bytes, retryAfter, etag)
        }
        if (ApiReadObservation.ENABLED && result.status !in setOf(429, 503))
            ApiReadObservation.beforeReturn(method, url.path, result.status, deadline)
        return result
    }
}

internal const val JSON_REQUEST_TYPE = "application/json; charset=utf-8"

internal fun privateJsonHeaders(session: ApiSession): MutableMap<String, String> {
    require(session.accessToken.isNotBlank() && session.accessToken.length <= 65_536 &&
        session.accessToken.none { it.isWhitespace() || it.isISOControl() })
    return mutableMapOf(
        "Authorization" to "Bearer ${session.accessToken}",
        "Accept" to "application/json",
        "Accept-Encoding" to "identity",
        "Cache-Control" to "no-store",
    )
}

internal fun readJsonResponse(
    response: RestResponse,
    successLimit: Int,
    requireNoStore: Boolean,
    requireNonEmpty: Boolean = false,
): ByteArray {
    val status = response.status
    require(status in 200..599 && status !in 300..399)
    if (requireNoStore) require(response.noStore)
    require(response.contentType.equals("application/json", ignoreCase = true))
    require(response.header("Content-Encoding").let { it == null || it.equals("identity", ignoreCase = true) })
    val limit = if (status in 200..299) successLimit else BootstrapHttpProtocol.MAX_BYTES
    val length = response.header("Content-Length")?.let {
        require(Regex("^[0-9]{1,10}$").matches(it))
        it.toLong()
    } ?: response.contentLength
    require(length <= limit)
    val bytes = response.input().use { BootstrapHttpProtocol.read(it, limit, response.checkActive) }
    if (requireNonEmpty) require(bytes.isNotEmpty())
    require(length < 0 || bytes.size.toLong() == length)
    return bytes
}