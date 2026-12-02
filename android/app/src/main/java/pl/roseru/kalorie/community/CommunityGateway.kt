package pl.roseru.kalorie.community

import pl.roseru.kalorie.core.network.RestExchange
import pl.roseru.kalorie.core.network.apiBaseUrl
import pl.roseru.kalorie.session.ApiSession
import pl.roseru.kalorie.session.JSON_REQUEST_TYPE
import pl.roseru.kalorie.session.privateJsonHeaders
import pl.roseru.kalorie.session.readJsonResponse
import java.net.URL
import java.net.URLEncoder

internal class CommunityHttpResult(val status:Int,val bytes:ByteArray,val retryAfter:String?) {
    override fun toString()="CommunityHttpResult(status=$status)"
}
internal interface CommunityGateway {
    suspend fun request(session:ApiSession,epoch:String,method:String,path:String,body:String?=null,key:String?=null,
        ifMatch:String?=null,beforeSend:suspend ()->Unit):CommunityHttpResult
}

internal class HttpsCommunityGateway(base:String,private val transport: RestExchange):CommunityGateway {
    private val base=apiBaseUrl(base)
    override suspend fun request(session:ApiSession,epoch:String,method:String,path:String,body:String?,key:String?,
        ifMatch:String?,beforeSend:suspend ()->Unit):CommunityHttpResult {
        require(method in setOf("GET","POST","PUT","DELETE"))
        require(path.startsWith("/community/products") || path.startsWith("/products"))
        require(!path.contains('#') && !path.contains('\\') && !path.contains("..") && path.none {it.isISOControl()})
        CommunityProtocol.uuid(epoch);key?.let {CommunityProtocol.uuid(it)}
        ifMatch?.let {require(Regex("^\"(0|[1-9][0-9]{0,18})\"$").matches(it))}
        val payload=body?.toByteArray(Charsets.UTF_8)
        require(payload==null || (method in setOf("POST","PUT") && payload.size<=1_048_576))
        val headers = privateJsonHeaders(session)
        headers["X-Sync-Epoch"] = epoch
        key?.let { headers["Idempotency-Key"] = it }
        ifMatch?.let { headers["If-Match"] = it }
        if (payload != null) headers["Content-Type"] = JSON_REQUEST_TYPE
        return transport.exchange(URL(base + path), method, headers, payload, beforeSend = beforeSend) { response ->
            val bytes = readJsonResponse(response, 4 * 1_048_576, requireNoStore = true, requireNonEmpty = true)
            CommunityHttpResult(response.status, bytes, response.header("Retry-After"))
        }
    }
    companion object {
        fun encode(value:String)=URLEncoder.encode(value,Charsets.UTF_8.name())
    }
}
