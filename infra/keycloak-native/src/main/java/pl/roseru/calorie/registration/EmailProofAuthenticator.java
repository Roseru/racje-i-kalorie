package pl.roseru.calorie.registration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.authentication.Authenticator;
import org.keycloak.authentication.AuthenticatorFactory;
import org.keycloak.authentication.AuthenticationFlowContext;
import org.keycloak.common.util.Time;
import org.keycloak.email.EmailException;
import org.keycloak.email.EmailSenderProvider;
import org.keycloak.models.AuthenticationExecutionModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.provider.ProviderConfigProperty;

/** Prove possession before profile validation or account lookup, including existing email addresses. */
public final class EmailProofAuthenticator implements Authenticator, AuthenticatorFactory {
    private static final String ID = "calorie-registration-email-proof";
    private static final Logger LOGGER = Logger.getLogger(EmailProofAuthenticator.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_GUESSES = 5;

    @Override public void authenticate(AuthenticationFlowContext context) {
        var auth = context.getAuthenticationSession();
        if (Proof.verified(auth) != null) {
            context.success();
        } else {
            show(context, auth.getAuthNote(Proof.PENDING_ID) == null
                    ? NativeLoginForms.EMAIL_FORM : NativeLoginForms.CODE_FORM, null);
        }
    }

    @Override public void action(AuthenticationFlowContext context) {
        var form = context.getHttpRequest().getDecodedFormParameters();
        if (form.containsKey("code")) {
            verify(context, form.getFirst("code"));
        } else {
            request(context, form.getFirst("email"));
        }
    }

    private void request(AuthenticationFlowContext context, String input) {
        final String email;
        try {
            email = Proof.email(input);
        } catch (IllegalArgumentException error) {
            show(context, NativeLoginForms.EMAIL_FORM, "invalidEmailMessage");
            return;
        }
        var auth = context.getAuthenticationSession();
        var realm = context.getRealm();
        var codes = context.getSession().singleUseObjects();
        var oldId = auth.getAuthNote(Proof.PENDING_ID);
        var pendingForm = oldId != null && codes.get(key(context, oldId)) != null
                ? NativeLoginForms.CODE_FORM : NativeLoginForms.EMAIL_FORM;
        var cooldown = Proof.PREFIX + "cooldown:" + Proof.digest(realm.getId() + "\n" + email);
        if (!codes.putIfAbsent(cooldown, 60)) {
            show(context, pendingForm, "calorieEmailCooldown");
            return;
        }

        String id = UUID.randomUUID().toString();
        String code = String.format(Locale.ROOT, "%08d", RANDOM.nextInt(100_000_000));
        try {
            context.getSession().getProvider(EmailSenderProvider.class).send(realm.getSmtpConfig(), email,
                    "Racje i Kalorie – potwierdź adres e-mail",
                    "Twój kod rejestracji: " + code + "\n\n"
                    + "Wpisz go w formularzu rejestracji Racje i Kalorie. Kod jest ważny 5 minut. "
                    + "Jeśli rejestracja nie była Twoja, pomiń tę wiadomość.", null);
        } catch (EmailException error) {
            LOGGER.warn("CALORIE_SMTP_REGISTRATION_SEND_FAILED");
            codes.remove(cooldown);
            show(context, pendingForm, "calorieEmailDeliveryFailed");
            return;
        }
        if (oldId != null) codes.remove(key(context, oldId));
        auth.removeAuthNote(Proof.VERIFIED_EMAIL);
        auth.removeAuthNote(Proof.VERIFIED_UNTIL);
        codes.put(key(context, id), Proof.LIFETIME, Map.of(
                "digest", Proof.digest(id + ":" + code),
                "email", email,
                "expires", Integer.toString(Time.currentTime() + Proof.LIFETIME)));
        auth.setAuthNote(Proof.PENDING_ID, id);
        show(context, NativeLoginForms.CODE_FORM, null);
    }

    private void verify(AuthenticationFlowContext context, String code) {
        var auth = context.getAuthenticationSession();
        var codes = context.getSession().singleUseObjects();
        var id = auth.getAuthNote(Proof.PENDING_ID);
        var pendingKey = id == null ? null : key(context, id);
        var pending = pendingKey == null ? null : codes.get(pendingKey);
        if (pending == null || !claimGuess(context, pendingKey) || Integer.parseInt(pending.get("expires")) <= Time.currentTime()) {
            auth.removeAuthNote(Proof.PENDING_ID);
            show(context, NativeLoginForms.EMAIL_FORM, "calorieEmailCodeExpired");
            return;
        }
        if (code == null || !code.matches("[0-9]{8}") || !MessageDigest.isEqual(
                pending.get("digest").getBytes(StandardCharsets.US_ASCII),
                Proof.digest(id + ":" + code).getBytes(StandardCharsets.US_ASCII))) {
            show(context, NativeLoginForms.CODE_FORM, "calorieEmailCodeInvalid");
            return;
        }
        // A code can advance this authentication session only once, including concurrent submissions.
        if (codes.remove(pendingKey) == null) {
            auth.removeAuthNote(Proof.PENDING_ID);
            show(context, NativeLoginForms.EMAIL_FORM, "calorieEmailCodeExpired");
            return;
        }
        auth.setAuthNote(Proof.VERIFIED_EMAIL, pending.get("email"));
        auth.setAuthNote(Proof.VERIFIED_UNTIL, pending.get("expires"));
        auth.removeAuthNote(Proof.PENDING_ID);
        context.success();
    }

    private boolean claimGuess(AuthenticationFlowContext context, String key) {
        var entries = context.getSession().singleUseObjects();
        for (int attempt = 0; attempt < MAX_GUESSES; attempt++) {
            if (entries.putIfAbsent(key + ":guess:" + attempt, Proof.LIFETIME)) return true;
        }
        return false;
    }

    private String key(AuthenticationFlowContext context, String id) {
        return Proof.PREFIX + context.getRealm().getId() + ":"
                + context.getAuthenticationSession().getParentSession().getId() + ":"
                + context.getAuthenticationSession().getTabId() + ":" + id;
    }

    private void show(AuthenticationFlowContext context, String template, String message) {
        var form = context.form();
        if (message != null) form.setError(message);
        context.challenge(form.createForm(template));
    }

    @Override public String getId() { return ID; }
    @Override public Authenticator create(KeycloakSession session) { return this; }
    @Override public String getDisplayType() { return "Racje i Kalorie: email possession"; }
    @Override public String getHelpText() { return "Prove email with a limited-use code before registration."; }
    @Override public String getReferenceCategory() { return null; }
    @Override public boolean isConfigurable() { return false; }
    @Override public boolean isUserSetupAllowed() { return false; }
    @Override public List<ProviderConfigProperty> getConfigProperties() { return List.of(); }
    @Override public AuthenticationExecutionModel.Requirement[] getRequirementChoices() {
        return new AuthenticationExecutionModel.Requirement[] { AuthenticationExecutionModel.Requirement.REQUIRED };
    }
    @Override public boolean requiresUser() { return false; }
    @Override public boolean configuredFor(KeycloakSession s, RealmModel r, UserModel u) { return true; }
    @Override public void setRequiredActions(KeycloakSession s, RealmModel r, UserModel u) {}
    @Override public void init(Config.Scope scope) {}
    @Override public void postInit(KeycloakSessionFactory factory) {}
    @Override public void close() {}
}
