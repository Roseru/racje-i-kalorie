package pl.roseru.kalorie.core.network

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import pl.roseru.kalorie.core.requireHttps
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.HeaderMap
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Tag
import retrofit2.http.Url
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal fun apiBaseUrl(base: String): String {
    val uri = requireHttps(base)
    require(uri.rawPath == "/api/v1" || uri.rawPath == "/api/v1/")
    return base.trimEnd('/')
}

internal interface RestExchange {
    suspend fun <T> exchange(
        url: URL,
        method: String,
        headers: Map<String, String>,
        payload: ByteArray? = null,
        permit: NetworkPermit? = null,
        timeoutMillis: Long = 30_000,
        beforeSend: suspend () -> Unit = {},
        read: (RestResponse) -> T,
    ): T
}

internal class RestResponse(
    val status: Int,
    private val headerValue: (String) -> String?,
    val contentLength: Long,
    val input: () -> InputStream,
    val checkActive: () -> Unit,
) {
    fun header(name: String): String? = headerValue(name)
    val contentType: String? get() = header("Content-Type")?.substringBefore(';')?.trim()
    val noStore: Boolean get() = header("Cache-Control")?.split(',')?.any {
        it.trim().equals("no-store", ignoreCase = true)
    } == true
}

internal class RetrofitRestExchange(
    private val gate: NetworkAccessGate,
    builder: OkHttpClient.Builder = OkHttpClient.Builder(),
) : RestExchange {
    private val client = builder
        .cache(null)
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val exchange = checkNotNull(request.tag(Exchange::class.java))
            exchange.checkActive()
            chain.proceed(request).use { wire ->
                val response = if (exchange.retryAfter != null) {
                    wire.newBuilder().header("Retry-After", checkNotNull(exchange.retryAfter)).build()
                } else wire
                // Keep socket cancellation and timeouts active until the response is consumed.
                // Retrofit would buffer non-2xx bodies before returning them to a suspend caller.
                exchange.consume(RestResponse(
                    response.code,
                    { name -> response.header(name) },
                    response.body?.contentLength() ?: -1,
                    { checkNotNull(response.body).byteStream() },
                    exchange.checkActive,
                ))
                response.newBuilder()
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val exchange = checkNotNull(request.tag(Exchange::class.java))
            exchange.checkActive()
            val response = chain.proceed(request)
            // OkHttp can repeat an HTTP 503 with Retry-After: 0 even with connection retries off.
            // Suppress that follow-up and return the original header to the gateway.
            val retryAfter = response.header("Retry-After")
            if (response.code == 503 && retryAfter != null) {
                exchange.retryAfter = retryAfter
                response.newBuilder().header("Retry-After", "2147483647").build()
            } else response
        }
        .build()

    private val services = ConcurrentHashMap<String, Routes>()

    private fun routes(url: URL): Routes {
        val base = URL(url.protocol, url.host, url.port, "/api/v1/").toString()
        return services.getOrPut(base) {
            // An origin-specific pool prevents HTTP/2 coalescing from triggering a 421 follow-up.
            val originClient = client.newBuilder().connectionPool(ConnectionPool()).build()
            Retrofit.Builder()
                .baseUrl(base)
                .callFactory { request ->
                    val exchange = checkNotNull(request.tag(Exchange::class.java))
                    originClient.newCall(request).also { call ->
                        call.timeout().timeout(exchange.timeoutMillis, TimeUnit.MILLISECONDS)
                        exchange.call = call
                        exchange.checkActive()
                    }
                }
                .build()
                .create(Routes::class.java)
        }
    }

    override suspend fun <T> exchange(
        url: URL,
        method: String,
        headers: Map<String, String>,
        payload: ByteArray?,
        permit: NetworkPermit?,
        timeoutMillis: Long,
        beforeSend: suspend () -> Unit,
        read: (RestResponse) -> T,
    ): T = coroutineScope {
        requireHttps(url.toString().substringBefore('?'))
        require(url.ref == null && url.path.startsWith("/api/v1/"))
        val admission = permit ?: gate.captureAllowed()
        gate.requireCurrent(admission)
        beforeSend()
        ensureActive()
        gate.requireCurrent(admission)
        require(payload == null || method == "POST" || method == "PUT")
        val routes = routes(url)
        val processed = try {
            withTimeoutOrNull(timeoutMillis) {
                val operation = coroutineContext.job
                val current = {
                    if (!operation.isActive) throw InterruptedIOException("request_cancelled")
                    gate.requireCurrent(admission)
                }
                val exchange = Exchange(timeoutMillis, current, read)
                val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    gate.changes.first { it.issuance != admission.issuance }
                    exchange.call?.cancel()
                }
                try {
                    val body = OneShotBody(payload ?: ByteArray(0), headers["Content-Type"], current)
                    val requestHeaders = headers - "Content-Type"
                    val response = routes.execute(url, method, requestHeaders, body, exchange)
                    response.body()?.close()
                    response.errorBody()?.close()
                    ensureActive()
                    current()
                    checkNotNull(exchange.result)
                } finally {
                    watcher.cancel()
                }
            } ?: throw InterruptedIOException("request_timeout")
        } catch (error: Exception) {
            ensureActive()
            gate.requireCurrent(admission)
            throw error
        }
        gate.requireCurrent(admission)
        @Suppress("UNCHECKED_CAST")
        processed.getOrThrow() as T
    }

    private suspend fun Routes.execute(
        url: URL,
        method: String,
        headers: Map<String, String>,
        body: RequestBody,
        exchange: Exchange,
    ): Response<ResponseBody> {
        val route = if (url.query == null) url.path else ""
        return when (method to route) {
            "POST" to "/api/v1/me/bootstrap" -> bootstrap(headers, exchange, body)
            "GET" to "/api/v1/me" -> profile(headers, exchange)
            "GET" to "/api/v1/me/motivation" -> motivation(headers, exchange)
            "GET" to "/api/v1/ai/capabilities" -> photoCapabilities(headers, exchange)
            "PUT" to "/api/v1/me/consents" -> consents(headers, exchange, body)
            "POST" to "/api/v1/sync/push" -> push(headers, exchange, body)
            "POST" to "/api/v1/ai/food-analyses" -> createPhotoAnalysis(headers, exchange, body)
            "GET" to "/api/v1/offline-package/manifest" -> catalogManifest(headers, exchange)
            else -> when (method) {
                "GET" -> get(url.toString(), headers, exchange)
                "POST" -> post(url.toString(), headers, exchange, body)
                "PUT" -> put(url.toString(), headers, exchange, body)
                "DELETE" -> delete(url.toString(), headers, exchange)
                else -> error("unsupported_http_method")
            }
        }
    }

    private class Exchange(
        val timeoutMillis: Long,
        val checkActive: () -> Unit,
        private val read: (RestResponse) -> Any?,
    ) {
        @Volatile var call: Call? = null
        var retryAfter: String? = null
        @Volatile var result: Result<Any?>? = null
            private set
        fun consume(response: RestResponse) {
            result = try {
                checkActive()
                val value = read(response)
                checkActive()
                Result.success(value)
            } catch (error: Exception) {
                Result.failure(error)
            }
        }
        override fun toString() = "RestExchange(redacted)"
    }

    private class OneShotBody(
        private val bytes: ByteArray,
        private val type: String?,
        private val checkActive: () -> Unit,
    ) : RequestBody() {
        override fun contentType() = type?.toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            var offset = 0
            while (offset < bytes.size) {
                checkActive()
                val count = minOf(4096, bytes.size - offset)
                sink.write(bytes, offset, count)
                offset += count
            }
            checkActive()
        }
    }

    private interface Routes {
        @POST("me/bootstrap")
        suspend fun bootstrap(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange, @Body body: RequestBody): Response<ResponseBody>
        @GET("me")
        suspend fun profile(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange): Response<ResponseBody>
        @GET("me/motivation")
        suspend fun motivation(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange): Response<ResponseBody>
        @GET("ai/capabilities")
        suspend fun photoCapabilities(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange): Response<ResponseBody>
        @PUT("me/consents")
        suspend fun consents(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange, @Body body: RequestBody): Response<ResponseBody>
        @POST("sync/push")
        suspend fun push(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange, @Body body: RequestBody): Response<ResponseBody>
        @POST("ai/food-analyses")
        suspend fun createPhotoAnalysis(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange, @Body body: RequestBody): Response<ResponseBody>
        @GET("offline-package/manifest")
        suspend fun catalogManifest(@HeaderMap headers: Map<String, String>, @Tag exchange: Exchange): Response<ResponseBody>

        // Gateways validate the variable paths and encode their query values themselves.
        @GET
        suspend fun get(@Url url: String, @HeaderMap headers: Map<String, String>, @Tag exchange: Exchange): Response<ResponseBody>
        @POST
        suspend fun post(@Url url: String, @HeaderMap headers: Map<String, String>, @Tag exchange: Exchange, @Body body: RequestBody): Response<ResponseBody>
        @PUT
        suspend fun put(@Url url: String, @HeaderMap headers: Map<String, String>, @Tag exchange: Exchange, @Body body: RequestBody): Response<ResponseBody>
        @DELETE
        suspend fun delete(@Url url: String, @HeaderMap headers: Map<String, String>, @Tag exchange: Exchange): Response<ResponseBody>
    }
}