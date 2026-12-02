package pl.roseru.kalorie.energy

import pl.roseru.kalorie.session.ApiSession
import java.net.URL
import pl.roseru.kalorie.core.network.RestExchange
import pl.roseru.kalorie.core.network.apiBaseUrl
import pl.roseru.kalorie.session.JSON_REQUEST_TYPE
import pl.roseru.kalorie.session.privateJsonHeaders
import pl.roseru.kalorie.session.readJsonResponse

internal class EnergyHttpResult(val status:Int,val bytes:ByteArray,val retryAfter:String?,val etag:String?=null) {
    override fun toString()="EnergyHttpResult(status=$status)"
}
internal interface EnergyGateway {
    suspend fun request(session:ApiSession,epoch:String,method:String,path:String,body:String?=null,key:String?=null,
        ifMatch:String?=null,beforeSend:suspend ()->Unit):EnergyHttpResult
}
internal class HttpsEnergyGateway(base:String,private val transport: RestExchange):EnergyGateway {
    private val base=apiBaseUrl(base)
    override suspend fun request(session:ApiSession,epoch:String,method:String,path:String,body:String?,key:String?,
        ifMatch:String?,beforeSend:suspend ()->Unit):EnergyHttpResult {
        require(method in setOf("GET","POST","PUT") && allowedPath(method,path))
        require(java.util.UUID.fromString(epoch).toString()==epoch)
        key?.let {require(java.util.UUID.fromString(it).toString()==it)}
        ifMatch?.let {require(Regex("^\"[1-9][0-9]{0,9}\"$").matches(it))}
        val payload=body?.toByteArray(Charsets.UTF_8)
        require(payload==null || (method in setOf("POST","PUT") && payload.size in 1..65_536))
        require(if(method=="GET")payload==null && key==null && ifMatch==null else payload!=null && key!=null)
        val headers = privateJsonHeaders(session)
        headers["X-Sync-Epoch"] = epoch
        key?.let { headers["Idempotency-Key"] = it }
        ifMatch?.let { headers["If-Match"] = it }
        if (payload != null) headers["Content-Type"] = JSON_REQUEST_TYPE
        return transport.exchange(URL(base + path), method, headers, payload, beforeSend = beforeSend) { response ->
            val bytes = readJsonResponse(response, 2 * 1_048_576, requireNoStore = true, requireNonEmpty = true)
            EnergyHttpResult(response.status, bytes, response.header("Retry-After"), response.header("ETag"))
        }
    }
    companion object {
        private val uuid="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        private fun allowedPath(method:String,path:String):Boolean=when(method) {
            "GET"->path in setOf("/me","/ai/capabilities","/me/energy/state","/me/energy/analyses?limit=100") ||
                Regex("/me/energy/history\\?after_revision=(0|[1-9][0-9]{0,9})&limit=100").matches(path) || Regex("/me/energy/analyses/$uuid").matches(path)
            "PUT"->path=="/me/consents"
            "POST"->path in setOf("/me/energy/analyses","/me/energy/analyses/accept","/me/energy/analyses/reject","/me/energy/revert","/me/energy/affirm")
            else->false
        }
    }
}
