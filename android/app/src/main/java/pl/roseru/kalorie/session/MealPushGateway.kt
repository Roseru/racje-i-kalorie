package pl.roseru.kalorie.session

import pl.roseru.kalorie.core.sync.PushBatch
import pl.roseru.kalorie.core.sync.PushProtocol
import java.net.URL
import pl.roseru.kalorie.core.network.RestExchange
import pl.roseru.kalorie.core.network.apiBaseUrl

/** Sends a previously frozen envelope. Persistence, authentication, retry and ACK belong to callers. */
internal interface MealPushGateway {
    suspend fun post(session: ApiSession, batch: PushBatch, beforeSend: suspend () -> Unit): BootstrapHttpResult
}

internal class HttpsMealPushGateway(base: String,
    private val transport: RestExchange) : MealPushGateway {
    private val endpoint = URL(apiBaseUrl(base) + "/sync/push")

    override suspend fun post(session: ApiSession, batch: PushBatch, beforeSend: suspend () -> Unit) =
        HttpsJsonTransport.request(endpoint, "POST", session, null, transport, beforeSend,
            maxBytes = PushProtocol.MAX_RESPONSE_BYTES, requireNoStore = true, privateErrors = true, push = batch)
}
