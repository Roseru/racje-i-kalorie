package pl.roseru.kalorie.catalogupdate

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import pl.roseru.kalorie.core.catalog.CatalogManifest
import pl.roseru.kalorie.core.catalog.CatalogPackageReader
import pl.roseru.kalorie.core.network.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

class CatalogTransferRejected(val code:String):Exception(code)

internal sealed interface CatalogHttpResult {
    class Success(val bytes:ByteArray?=null):CatalogHttpResult
    data object Missing:CatalogHttpResult
    class Retry(val value:String?):CatalogHttpResult
}
internal interface CatalogDownloadGateway {
    suspend fun manifest(permit:NetworkPermit):CatalogHttpResult
    suspend fun download(manifest:CatalogManifest,target:File,permit:NetworkPermit,progress:(Long,Long)->Unit):CatalogHttpResult
}

/** Public same-origin GET only: no session, bearer, redirects, cookies or arbitrary manifest URL. */
internal class HttpsCatalogDownloadGateway(base:String,private val gate:NetworkAccessGate,
    private val transport: RestExchange,
    private val manifestTimeoutMillis:Long=30_000,private val downloadTimeoutMillis:Long=120_000):CatalogDownloadGateway {
    init {require(manifestTimeoutMillis in 1L..30_000L && downloadTimeoutMillis in 1L..120_000L)}
    private val base=apiBaseUrl(base)
    override suspend fun manifest(permit:NetworkPermit):CatalogHttpResult {
        val output=ByteArrayOutputStream()
        val result=request(URL("$base/offline-package/manifest"),"application/json",CatalogPackageReader.MAX_MANIFEST,
            manifestTimeoutMillis,output,null,permit){_,_->}
        return if(result is CatalogHttpResult.Success)CatalogHttpResult.Success(output.toByteArray()) else result
    }
    override suspend fun download(manifest:CatalogManifest,target:File,permit:NetworkPermit,progress:(Long,Long)->Unit):CatalogHttpResult {
        require(manifest.packageId==CatalogPackageReader.OFFICIAL_ID && manifest.kind=="official")
        require(manifest.path=="base-pl.${manifest.release}.json.gz" && manifest.release>0)
        return target.outputStream().use { output->
            request(URL("$base/offline-package/${manifest.path}"),"application/gzip",manifest.compressedBytes,
                downloadTimeoutMillis,output,manifest.sha256,permit,progress)
        }
    }
    private suspend fun request(url:URL,type:String,limit:Int,timeout:Long,output:OutputStream,
        hash:String?,permit:NetworkPermit,progress:(Long,Long)->Unit): CatalogHttpResult {
        gate.requireCurrent(permit)
        require(limit in 1..CatalogPackageReader.MAX_GZIP)
        val headers = mapOf("Accept" to type, "Accept-Encoding" to "identity", "Cache-Control" to "no-cache")
        return transport.exchange(url, "GET", headers, permit = permit, timeoutMillis = timeout) { response ->
            when (response.status) {
                404 -> return@exchange CatalogHttpResult.Missing
                429, 503 -> return@exchange CatalogHttpResult.Retry(response.header("Retry-After"))
                200 -> Unit
                else -> throw CatalogTransferRejected("catalog_http")
            }
            if (!response.contentType.equals(type, ignoreCase = true))
                throw CatalogTransferRejected("catalog_content_type")
            val encoding = response.header("Content-Encoding")?.trim()
            if (encoding != null && !encoding.equals("identity", true))
                throw CatalogTransferRejected("catalog_content_encoding")
            val length = response.contentLength
            if (length == 0L || length > limit || (hash != null && length >= 0 && length != limit.toLong()))
                throw CatalogTransferRejected("catalog_size")
            val etag = response.header("ETag")
            if (hash != null && etag != null && etag != "\"$hash\"")
                throw CatalogTransferRejected("catalog_etag")
            var received = 0L
            progress(0, limit.toLong())
            response.input().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    response.checkActive()
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - received + 1).toInt())
                    response.checkActive()
                    if (count < 0) break
                    if (count == 0 || received + count > limit) throw CatalogTransferRejected("catalog_size")
                    output.write(buffer, 0, count)
                    received += count
                    progress(received, limit.toLong())
                }
            }
            if (hash != null && received != limit.toLong()) throw CatalogTransferRejected("compressed_size")
            if (length >= 0 && received != length) throw CatalogTransferRejected("catalog_size")
            CatalogHttpResult.Success()
        }
    }
}