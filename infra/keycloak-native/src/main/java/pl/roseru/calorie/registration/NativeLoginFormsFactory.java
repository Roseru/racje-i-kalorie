package pl.roseru.calorie.registration;

import org.keycloak.forms.login.LoginFormsProvider;
import org.keycloak.forms.login.freemarker.FreeMarkerLoginFormsProviderFactory;
import org.keycloak.models.KeycloakSession;

public final class NativeLoginFormsFactory extends FreeMarkerLoginFormsProviderFactory {
    @Override public String getId() { return "calorie-native"; }

    @Override public LoginFormsProvider create(KeycloakSession session) {
        return new NativeLoginForms(session);
    }
}
