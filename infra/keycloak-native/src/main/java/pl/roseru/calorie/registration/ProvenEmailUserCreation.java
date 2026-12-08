package pl.roseru.calorie.registration;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.keycloak.authentication.AuthenticationFlowError;
import org.keycloak.authentication.AuthenticationFlowException;
import org.keycloak.authentication.FormContext;
import org.keycloak.authentication.ValidationContext;
import org.keycloak.authentication.forms.RegistrationUserCreation;
import org.keycloak.forms.login.LoginFormsProvider;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.FormMessage;

/** Replaces stock user creation; preserves its profile validation, uniqueness and default roles. */
public final class ProvenEmailUserCreation extends RegistrationUserCreation {
    public static final String ID = "calorie-proven-email-user-creation";
    static final String INVALID_USERNAME = "calorieUsernameInvalid";
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{2,31}");

    @Override public String getId() { return ID; }
    @Override public String getDisplayType() { return "Calorie: create only for the proven email"; }
    @Override public void validate(ValidationContext context) {
        if (!matches(context)) {
            // No call to stock validation: its EMAIL_EXISTS check is itself the public oracle.
            context.validationError(context.getHttpRequest().getDecodedFormParameters(),
                    List.of(new FormMessage(UserModel.EMAIL, "calorieEmailProofRequired")));
            return;
        }
        var data = context.getHttpRequest().getDecodedFormParameters();
        String username = username(context, data.get(UserModel.USERNAME));
        if (username == null) {
            context.validationError(data, List.of(new FormMessage(UserModel.USERNAME, INVALID_USERNAME)));
            return;
        }
        bindFields(context, username);
        super.validate(context);
    }
    @Override public void buildPage(FormContext context, LoginFormsProvider form) {
        String email = Proof.verified(context.getAuthenticationSession());
        if (email == null) throw new AuthenticationFlowException(AuthenticationFlowError.EXPIRED_CODE);
        MultivaluedMap<String, String> data = new MultivaluedHashMap<>(context.getHttpRequest().getDecodedFormParameters());
        data.putSingle(UserModel.EMAIL, email);
        if (context.getRealm().isRegistrationEmailAsUsername()) data.putSingle(UserModel.USERNAME, email);
        form.setFormData(data);
        super.buildPage(context, form);
    }
    @Override public void success(FormContext context) {
        String username = username(context, context.getHttpRequest().getDecodedFormParameters().get(UserModel.USERNAME));
        if (!matches(context) || username == null) throw new AuthenticationFlowException(AuthenticationFlowError.EXPIRED_CODE);
        bindFields(context, username);
        super.success(context);
        // Set only after the stock provider created the exact proven address.
        context.getUser().setEmailVerified(true);
        context.getAuthenticationSession().removeAuthNote(Proof.VERIFIED_EMAIL);
        context.getAuthenticationSession().removeAuthNote(Proof.VERIFIED_UNTIL);
    }
    private boolean matches(FormContext context) {
        String email = Proof.verified(context.getAuthenticationSession());
        if (email == null || !context.getRealm().isLoginWithEmailAllowed()
                || context.getRealm().isDuplicateEmailsAllowed()) return false;
        try {
            MultivaluedMap<String, String> data = context.getHttpRequest().getDecodedFormParameters();
            List<String> emails = data.get(UserModel.EMAIL);
            return emails != null && emails.size() == 1 && email.equals(Proof.email(emails.get(0)));
        } catch (IllegalArgumentException ignored) { return false; }
    }
    private String username(FormContext context, List<String> values) {
        // The existing realm can keep serving its original registration while its settings are migrated.
        if (context.getRealm().isRegistrationEmailAsUsername()) return Proof.verified(context.getAuthenticationSession());
        if (values == null || values.size() != 1 || values.get(0) == null) return null;
        String value = values.get(0).strip();
        return USERNAME.matcher(value).matches() ? value.toLowerCase(Locale.ROOT) : null;
    }

    private void bindFields(FormContext context, String username) {
        String email = Proof.verified(context.getAuthenticationSession());
        MultivaluedMap<String, String> data = context.getHttpRequest().getDecodedFormParameters();
        data.putSingle(UserModel.EMAIL, email);
        data.putSingle(UserModel.USERNAME, username);
    }
}
