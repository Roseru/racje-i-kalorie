package pl.roseru.kalorie.session

import java.net.URI

internal fun localRegistrationMailHint(issuer: URI): String? {
    if (issuer.scheme != "https" || issuer.host !in setOf("10.0.2.2", "127.0.0.1", "localhost") ||
        issuer.path.trimEnd('/') != "/realms/kalorie") return null
    val port = when (issuer.port) {
        39443 -> 39080
        39743 -> 39780
        39843 -> 39880
        else -> return null
    }
    return "Sprawdź Mailpit na komputerze: http://127.0.0.1:$port"
}
