package pl.roseru.kalorie.core

import org.junit.Assert.assertThrows
import org.junit.Test

class AuthReturnTest {
    private val issuer = "https://auth.example.test/realms/kalorie"
    private val original = "pl.roseru.kalorie"
    private val play = "pl.roseru.kalorie.play"
    private val query = "?state=synthetic-state&code=synthetic-code&iss=$issuer"

    @Test
    fun eachInstallationAcceptsOnlyItsOwnCallback() {
        val applications = listOf(original, play, "$original.qa", "$play.qa")
        for (installed in applications) {
            val callback = AuthReturn.redirect(installed) + query
            validateAuthCallback(callback, installed, issuer)
            for (other in applications - installed) {
                assertThrows(IllegalArgumentException::class.java) {
                    validateAuthCallback(callback, other, issuer)
                }
            }
        }
    }

    @Test
    fun callbackFromAnotherRealmOrWithAmbiguousStateIsRejected() {
        val callback = AuthReturn.redirect(play) + query
        assertThrows(IllegalArgumentException::class.java) {
            validateAuthCallback(callback, play, "$issuer-other")
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateAuthCallback("$callback&state=second", play, issuer)
        }
    }
}
