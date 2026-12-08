# Logowanie i rejestracja Racje i Kalorie

Obraz zawiera provider Keycloak 26.8.2 i realm `kalorie`. Uruchomienie z `start --optimized --import-realm` importuje realm do pustej bazy Keycloak. Dla wdrożenia ustaw publiczny adres HTTPS Keycloak i SMTP w [konfiguracji wdrożenia](../deploy/README.md). Dane dostępowe SMTP należą do konfiguracji serwera.

Android używa klienta publicznego `calorie-android`, dokładnego callbacku `pl.roseru.kalorie:/oauth2redirect`, PKCE S256 i identyfikatora odbiorcy API `calorie-api`. Ten sam issuer wprowadź w `CALORIE_OIDC_ISSUER` aplikacji i `OIDC_ISSUER` API. Zmiana adresu issuer tworzy w aplikacji osobną tożsamość dla tego samego identyfikatora użytkownika.

Provider udostępnia formularze logowania, TOTP i rejestracji jako wyzwania JSON dla aplikacji. Realizują je standardowe sesje uwierzytelniania Keycloak. Wybranie logowania w przeglądarce otwiera standardowy formularz. Przeglądarka obsługuje także dodatkowe wymagane czynności, jak konfiguracja TOTP lub zmiana tymczasowego hasła.

Rejestracja najpierw wysyła ośmiocyfrowy kod ważny przez pięć minut. Po pięciu nieudanych próbach należy poprosić o nowy kod. Udowodnienie dostępu do skrzynki pozwala podać imię, nazwisko i hasło. Keycloak tworzy konto z adresem zweryfikowanym i uprawnieniem `calorie-api:user`.

## Sprawdzenie na izolowanej instancji

Przy działającym Keycloak i Mailpit uruchom skrypt z katalogu repozytorium. Skrypt tworzy losowe konto testowe w podanym realm.

```powershell
python infra/keycloak-native/check_native_auth.py --issuer https://10.0.2.2:39443/realms/kalorie --ca-file <certyfikat-CA> --local-route
```

Port Mailpit domyślnie wynosi 39080 i można go zmienić przez `--mailpit`. Sprawdzenie obejmuje odrzucenie błędnego kodu e-mail i hasła, status zweryfikowanego adresu, uprawnienie użytkownika, poprawne logowanie, weryfikację PKCE, jednokrotne użycie kodu autoryzacji oraz logowanie w przeglądarce.
