package pl.roseru.kalorie.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun NativeAuthDialog(
    prompt: NativeAuthPrompt,
    busy: Boolean,
    submit: (NativeAuthStep, Map<String, String>) -> Unit,
    cancel: () -> Unit,
) {
    val step = prompt.step
    // Keep credentials and the email code out of the system's saved instance state.
    var email by remember(prompt.registrationEmail) { mutableStateOf(prompt.registrationEmail.orEmpty()) }
    var identifier by remember(step) { mutableStateOf("") }
    var password by remember(step) { mutableStateOf("") }
    var confirmation by remember(step) { mutableStateOf("") }
    var username by remember(step) { mutableStateOf("") }
    var code by remember(step, prompt.codeDelivery) { mutableStateOf("") }
    val matches = confirmation.isEmpty() || password == confirmation
    val validUsername = nativeRegistrationUsername.matches(username.trim())
    val valid = when (step) {
        NativeAuthStep.LOGIN -> identifier.isNotBlank() && password.isNotEmpty()
        NativeAuthStep.EMAIL -> email.isNotBlank()
        NativeAuthStep.EMAIL_CODE -> code.length == 8
        NativeAuthStep.REGISTER -> validUsername && password.length >= 12 && confirmation == password
        NativeAuthStep.TOTP -> code.isNotEmpty()
    }
    val title = when (step) {
        NativeAuthStep.LOGIN -> "Logowanie"
        NativeAuthStep.EMAIL, NativeAuthStep.REGISTER -> "Utwórz konto"
        NativeAuthStep.EMAIL_CODE -> "Potwierdź adres e-mail"
        NativeAuthStep.TOTP -> "Uwierzytelnianie dwuskładnikowe"
    }
    val action = when (step) {
        NativeAuthStep.LOGIN -> "Zaloguj się"
        NativeAuthStep.EMAIL -> "Wyślij kod"
        NativeAuthStep.EMAIL_CODE, NativeAuthStep.TOTP -> "Potwierdź kod"
        NativeAuthStep.REGISTER -> "Utwórz konto"
    }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                prompt.message?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("native-auth-message")) }
                if (step == NativeAuthStep.LOGIN) {
                    AuthField("Nazwa użytkownika lub e-mail", "native-auth-identifier", identifier,
                        { identifier = it.take(254) }, busy)
                }
                if (step == NativeAuthStep.EMAIL) {
                    AuthField("Adres e-mail", "native-auth-email", email, { email = it.take(254) }, busy, KeyboardType.Email)
                }
                if (step == NativeAuthStep.REGISTER) {
                    AuthField("Nazwa użytkownika", "native-auth-username", username, { username = it.take(64) }, busy,
                        error = username.isNotEmpty() && !validUsername,
                        hint = "3–32 znaki. Zacznij od litery bez polskich znaków lub cyfry. Dozwolone też . _ -")
                }
                if (step == NativeAuthStep.REGISTER || step == NativeAuthStep.LOGIN) {
                    AuthField("Hasło", "native-auth-password", password, { password = it.take(1024) }, busy,
                        KeyboardType.Password, hint = if (step == NativeAuthStep.REGISTER) "Co najmniej 12 znaków." else null)
                }
                if (step == NativeAuthStep.REGISTER) {
                    AuthField("Powtórz hasło", "native-auth-confirm", confirmation, { confirmation = it.take(1024) }, busy,
                        KeyboardType.Password, error = !matches, hint = if (!matches) "Hasła muszą być takie same." else null)
                }
                if (step == NativeAuthStep.EMAIL_CODE || step == NativeAuthStep.TOTP) {
                    val emailCode = step == NativeAuthStep.EMAIL_CODE
                    Text(if (emailCode) "Wpisz ośmiocyfrowy kod przesłany na Twój adres e-mail."
                        else "Wpisz aktualny kod z aplikacji uwierzytelniającej.")
                    AuthField("Kod", "native-auth-code", code, { input ->
                        code = input.filter { it in '0'..'9' }.take(if (emailCode) 8 else 12)
                    }, busy, KeyboardType.Number)
                    if (emailCode && prompt.registrationEmail != null) {
                        TextButton(enabled = !busy, onClick = { submit(step, emptyMap()) }) { Text("Wyślij nowy kod") }
                    }
                }
            }
        },
        confirmButton = {
            Button(enabled = valid && !busy, modifier = Modifier.testTag("native-auth-submit"), onClick = {
                val values = when (step) {
                    NativeAuthStep.LOGIN -> mapOf("username" to identifier.trim(), "password" to password)
                    NativeAuthStep.EMAIL -> mapOf("email" to email.trim())
                    NativeAuthStep.EMAIL_CODE -> mapOf("code" to code)
                    NativeAuthStep.TOTP -> mapOf("otp" to code)
                    NativeAuthStep.REGISTER -> mapOf("username" to username.trim(),
                        "password" to password, "password-confirm" to confirmation)
                }
                password = ""
                confirmation = ""
                code = ""
                submit(step, values)
            }) { Text(action) }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("Anuluj") } },
    )
}

@Composable
private fun AuthField(
    label: String,
    tag: String,
    value: String,
    change: (String) -> Unit,
    busy: Boolean,
    type: KeyboardType = KeyboardType.Text,
    error: Boolean = false,
    hint: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = change,
        modifier = Modifier.fillMaxWidth().testTag(tag),
        label = { Text(label) },
        enabled = !busy,
        singleLine = true,
        isError = error,
        supportingText = hint?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
    )
}
