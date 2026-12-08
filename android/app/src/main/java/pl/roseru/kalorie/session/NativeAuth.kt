package pl.roseru.kalorie.session

import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.connectivity.ConnectionBuilder
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import pl.roseru.kalorie.core.catalog.StrictJson
import pl.roseru.kalorie.core.network.NetworkAccessGate
import pl.roseru.kalorie.core.network.NetworkOperationCancellation
import pl.roseru.kalorie.core.requireHttps
import pl.roseru.kalorie.core.validateAuthCallback
import java.net.URI

enum class NativeAuthStep {
    LOGIN, EMAIL, EMAIL_CODE, REGISTER, TOTP
}

internal val NativeAuthStep.submitsPassword: Boolean
    get() = this == NativeAuthStep.LOGIN || this == NativeAuthStep.REGISTER

data class NativeAuthPrompt(
    val step: NativeAuthStep,
    val message: String? = null,
    val registrationEmail: String? = null,
    val codeDelivery: Int = 0,
    val resendAvailableAt: Long = 0,
    val localMailHint: String? = null,
)

internal val nativeRegistrationUsername = Regex("[A-Za-z0-9][A-Za-z0-9._-]{2,31}")

internal class NativeAuthFlow(
    private val request: AuthorizationRequest,
    private val issuer: String,
    private val applicationId: String,
    private val connectionBuilder: ConnectionBuilder,
    private val network: NetworkAccessGate,
) {
    private val issuerUri = requireHttps(issuer)
    private val cookies = mutableListOf<Cookie>()
    private var challenge: Challenge? = null
    private var registrationEmail: String? = null
    private var codeDelivery = 0
    private var resendAvailableAt = 0L

    private class Challenge(val step: NativeAuthStep, val action: URI, val email: String?)

    sealed interface Result {
        data class Prompt(val value: NativeAuthPrompt) : Result
        class Authorized(val value: AuthorizationResponse) : Result
        data object BrowserRequired : Result
    }

    suspend fun start(registration: Boolean): Result {
        val target = URI(request.toUri().toString())
        val endpoint = issuer.trimEnd('/') + "/protocol/openid-connect/auth"
        require(target.toString().substringBefore('?') == endpoint)
        val startUrl = if (registration) URI(
            issuer.trimEnd('/') + "/protocol/openid-connect/registrations?" + target.rawQuery
        ) else target
        return exchange(startUrl)
    }

    suspend fun submit(step: NativeAuthStep, values: Map<String, String>): Result {
        val current = checkNotNull(challenge)
        require(current.step == step)
        val form = FormBody.Builder()
        var requestedEmail: String? = null
        fun field(name: String, limit: Int) {
            form.add(name, values.getValue(name).also { require(it.length in 1..limit) })
        }
        when (step) {
            NativeAuthStep.LOGIN -> {
                field("username", 254)
                field("password", 1024)
            }
            NativeAuthStep.EMAIL -> requestedEmail = values.getValue("email").also {
                require(it.length in 1..254)
                form.add("email", it)
            }
            NativeAuthStep.EMAIL_CODE -> if (values.containsKey("code")) field("code", 8) else {
                requestedEmail = (values["email"] ?: checkNotNull(registrationEmail)).also {
                    require(it.length in 1..254)
                    form.add("email", it)
                }
            }
            NativeAuthStep.REGISTER -> {
                form.add("email", checkNotNull(current.email))
                val username = values.getValue("username")
                require(nativeRegistrationUsername.matches(username))
                form.add("username", username)
                field("password", 1024)
                field("password-confirm", 1024)
            }
            NativeAuthStep.TOTP -> field("otp", 12)
        }
        val bytes = Buffer().use { buffer -> form.build().writeTo(buffer); buffer.readByteArray() }
        try {
            challenge = null
            val result = exchange(current.action, bytes, passwordSubmission = step.submitsPassword)
            if (result !is Result.Prompt) return result
            val prompt = result.value
            if (requestedEmail != null) {
                if (prompt.step == NativeAuthStep.EMAIL || prompt.message == null) registrationEmail = requestedEmail
                if (prompt.step == NativeAuthStep.EMAIL_CODE && prompt.message == null) {
                    codeDelivery++
                    resendAvailableAt = SystemClock.elapsedRealtime() + 60_000
                }
            }
            return Result.Prompt(prompt.copy(
                registrationEmail = registrationEmail,
                codeDelivery = codeDelivery,
                resendAvailableAt = resendAvailableAt,
                localMailHint = if (prompt.step == NativeAuthStep.EMAIL_CODE) localRegistrationMailHint(issuerUri) else null,
            ))
        } finally {
            bytes.fill(0)
        }
    }

    private fun issuerEndpoint(uri: URI): Uri {
        require(!uri.isOpaque && uri.scheme == issuerUri.scheme && uri.host == issuerUri.host &&
            uri.port == issuerUri.port && uri.rawUserInfo == null && uri.rawFragment == null)
        val path = issuerUri.rawPath.trimEnd('/') + "/"
        require(uri.rawPath.startsWith(path) && uri.rawPath == uri.normalize().rawPath)
        require(uri.rawPath.startsWith(path + "login-actions/") ||
            uri.rawPath == path + "protocol/openid-connect/auth" ||
            uri.rawPath == path + "protocol/openid-connect/registrations")
        require(!uri.rawPath.contains('%') && !uri.rawPath.contains('\\'))
        return Uri.parse(uri.toString())
    }

    private suspend fun exchange(
        start: URI,
        initialData: ByteArray? = null,
        passwordSubmission: Boolean = false,
    ): Result {
        val permit = network.captureAllowed()
        return withContext(Dispatchers.IO + NetworkOperationCancellation(currentCoroutineContext().job)) {
            var uri = start
            var data = initialData
            repeat(8) {
                network.requireCurrent(permit)
                val target = issuerEndpoint(uri)
                val cookieUrl = uri.toString().toHttpUrl()
                val connection = connectionBuilder.openConnection(target)
                try {
                    connection.setRequestProperty("X-Calorie-Native-Auth", "1")
                    val cookieHeader = cookies.filter { it.expiresAt > System.currentTimeMillis() && it.matches(cookieUrl) }
                        .joinToString("; ") { "${it.name}=${it.value}" }
                    if (cookieHeader.isNotEmpty()) connection.setRequestProperty("Cookie", cookieHeader)
                    data?.let { body ->
                        if (passwordSubmission) connection.readTimeout = 60_000
                        connection.requestMethod = "POST"
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                        connection.setFixedLengthStreamingMode(body.size)
                        connection.outputStream.use { it.write(body) }
                    }
                    val status = connection.responseCode
                    connection.headerFields.entries.filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                        .flatMap { it.value }.take(12).forEach { header ->
                            val cookie = Cookie.parse(cookieUrl, header) ?: return@forEach
                            if (!cookie.hostOnly || cookie.value.length > 8_192) return@forEach
                            cookies.removeAll { it.name == cookie.name && it.path == cookie.path }
                            if (cookie.expiresAt > System.currentTimeMillis() && cookies.size < 12) cookies.add(cookie)
                        }
                    if (status in setOf(301, 302, 303, 307, 308)) {
                        val location = checkNotNull(connection.getHeaderField("Location"))
                        require(location.length <= 16_384)
                        val next = uri.resolve(location)
                        if (next.scheme == applicationId) {
                            network.requireCurrent(permit)
                            validateAuthCallback(next.toString(), applicationId, issuer)
                            val response = AuthorizationResponse.Builder(request).fromUri(Uri.parse(next.toString())).build()
                            require(response.state == request.state && !response.authorizationCode.isNullOrEmpty())
                            return@withContext Result.Authorized(response)
                        }
                        require(data == null || status == 302 || status == 303)
                        uri = next
                        data = null
                    } else {
                        network.requireCurrent(permit)
                        if (status >= 500) error("Identity service unavailable")
                        val type = connection.contentType?.substringBefore(';')?.trim()
                        if (type != "application/vnd.calorie.auth+json") return@withContext Result.BrowserRequired
                        val document = checkNotNull(if (status >= 400) connection.errorStream else connection.inputStream)
                            .use { input ->
                                val limit = 16_384
                                val bytes = ByteArray(limit + 1)
                                var count = 0
                                while (count < bytes.size) {
                                    val read = input.read(bytes, count, bytes.size - count)
                                    if (read < 0) break
                                    count += read
                                }
                                require(count <= limit)
                                StrictJson.read(bytes.copyOf(count))
                            }
                        val stepValue = document.getString("step")
                        if (stepValue == "browser_required") return@withContext Result.BrowserRequired
                        val step = NativeAuthStep.valueOf(stepValue.uppercase(java.util.Locale.ROOT))
                        val action = URI(document.getString("action"))
                        issuerEndpoint(action)
                        require(action.rawPath.startsWith(issuerUri.rawPath.trimEnd('/') + "/login-actions/"))
                        val email = if (step == NativeAuthStep.REGISTER) document.getString("email") else null
                        challenge = Challenge(step, action, email)
                        return@withContext Result.Prompt(NativeAuthPrompt(step, message(step, document.optString("error"))))
                    }
                } finally {
                    connection.disconnect()
                }
            }
            error("Too many identity redirects")
        }
    }

    private fun message(step: NativeAuthStep, error: String): String? = when (error) {
        "" -> null
        "code_invalid" -> "Nieprawidłowy kod. Spróbuj ponownie."
        "code_expired" -> "Kod wygasł lub przekroczono limit prób. Poproś o nowy kod."
        "mail_unavailable" -> "Poczta jest teraz niedostępna. Spróbuj ponownie później."
        "mail_wait" -> "Odczekaj minutę, zanim poprosisz o nowy kod."
        "email_invalid" -> "Podaj prawidłowy adres e-mail."
        "already_registered" -> "Dla tego adresu istnieje już konto. Wróć do logowania."
        "username_invalid" -> "Wybierz nazwę użytkownika w podanym formacie."
        "username_taken" -> "Ta nazwa użytkownika jest zajęta. Wybierz inną."
        "password_invalid" -> "Użyj co najmniej 12 znaków i hasła innego niż nazwa użytkownika."
        else -> when (step) {
            NativeAuthStep.LOGIN -> "Sprawdź nazwę użytkownika lub e-mail oraz hasło."
            NativeAuthStep.TOTP -> "Sprawdź kod z aplikacji uwierzytelniającej."
            else -> "Sprawdź wpisane dane i spróbuj ponownie."
        }
    }
}
