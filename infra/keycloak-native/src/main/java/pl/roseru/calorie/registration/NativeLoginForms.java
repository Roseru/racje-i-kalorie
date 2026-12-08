package pl.roseru.calorie.registration;

import java.util.LinkedHashMap;
import jakarta.ws.rs.core.Response;
import org.keycloak.forms.login.LoginFormsPages;
import org.keycloak.forms.login.freemarker.FreeMarkerLoginFormsProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.util.JsonSerialization;

/** Renders Keycloak's challenges for the first-party client. The authenticators still process each step. */
final class NativeLoginForms extends FreeMarkerLoginFormsProvider {
    static final String EMAIL_FORM = "calorie-email-proof.ftl";
    static final String CODE_FORM = "calorie-email-proof-code.ftl";
    static final String TYPE = "application/vnd.calorie.auth+json";

    NativeLoginForms(KeycloakSession session) { super(session); }

    private boolean nativeRequest() {
        var client = authenticationSession == null ? this.client : authenticationSession.getClient();
        return client != null && "calorie-android".equals(client.getClientId())
                && "1".equals(session.getContext().getRequestHeaders().getHeaderString("X-Calorie-Native-Auth"));
    }

    @Override protected Response createResponse(LoginFormsPages page) {
        if (!nativeRequest()) return super.createResponse(page);
        return switch (page) {
            case LOGIN -> challenge("login", null);
            case LOGIN_TOTP -> challenge("totp", null);
            case REGISTER -> challenge("register", Proof.verified(authenticationSession));
            default -> challenge("browser_required", null);
        };
    }

    @Override public Response createForm(String form) {
        if (!nativeRequest()) return super.createForm(form);
        return switch (form) {
            case EMAIL_FORM -> challenge("email", null);
            case CODE_FORM -> challenge("email_code", null);
            default -> challenge("browser_required", null);
        };
    }

    private Response challenge(String step, String email) {
        var response = new LinkedHashMap<String, Object>();
        response.put("step", step);
        if (!"browser_required".equals(step) && actionUri != null) response.put("action", actionUri.toString());
        if (email != null) response.put("email", email);
        // The API never echoes password input or Keycloak's potentially identifying error text.
        var message = getFirstMessageUnformatted();
        if (message != null) {
            response.put("error", switch (message) {
                case "calorieEmailCodeInvalid" -> "code_invalid";
                case "calorieEmailCodeExpired" -> "code_expired";
                case "calorieEmailDeliveryFailed" -> "mail_unavailable";
                case "calorieEmailCooldown" -> "mail_wait";
                case "invalidEmailMessage" -> "email_invalid";
                case "emailExistsMessage" -> "already_registered";
                case "usernameExistsMessage" -> realm.isRegistrationEmailAsUsername() ? "already_registered" : "username_taken";
                case ProvenEmailUserCreation.INVALID_USERNAME -> "username_invalid";
                default -> "register".equals(step) && messages.stream().anyMatch(error ->
                        "password".equals(error.getField()) || "password-confirm".equals(error.getField()))
                        ? "password_invalid" : "retry";
            });
        }
        try {
            var builder = Response.status(status == null ? Response.Status.OK : status)
                    .type(TYPE).header("Cache-Control", "no-store")
                    .header("Vary", "X-Calorie-Native-Auth")
                    .header("X-Content-Type-Options", "nosniff")
                    .entity(JsonSerialization.writeValueAsString(response));
            for (var entry : httpResponseHeaders.entrySet()) {
                if (!"Cache-Control".equalsIgnoreCase(entry.getKey())) builder.header(entry.getKey(), entry.getValue());
            }
            return builder.build();
        } catch (java.io.IOException error) {
            return Response.serverError().build();
        }
    }
}
