# Logowanie i rejestracja Racje i Kalorie

Obraz zawiera provider Keycloak 26.8.2 i realm `kalorie`. Uruchomienie z `start --optimized --import-realm` importuje realm do pustej bazy Keycloak. Dla wdrożenia ustaw publiczny adres HTTPS Keycloak i SMTP w [konfiguracji wdrożenia](../deploy/README.md). Dane dostępowe SMTP należą do konfiguracji serwera.

Android używa klienta publicznego `calorie-android`, PKCE S256 i identyfikatora odbiorcy API `calorie-api`. Keycloak przyjmuje dokładne callbacki `pl.roseru.kalorie:/oauth2redirect` dla dotychczasowych APK i `pl.roseru.kalorie.play:/oauth2redirect` dla wydania Google Play. Ten sam issuer wprowadź w `CALORIE_OIDC_ISSUER` aplikacji i `OIDC_ISSUER` API. Zmiana adresu issuer tworzy w aplikacji osobną tożsamość dla tego samego identyfikatora użytkownika.

Provider udostępnia formularze logowania, TOTP i rejestracji jako wyzwania JSON dla aplikacji. Realizują je standardowe sesje uwierzytelniania Keycloak. Wybranie logowania w przeglądarce otwiera standardowy formularz. Przeglądarka obsługuje także dodatkowe wymagane czynności, jak konfiguracja TOTP lub zmiana tymczasowego hasła.

Rejestracja najpierw wysyła ośmiocyfrowy kod ważny przez pięć minut. Po pięciu nieudanych próbach należy poprosić o nowy kod. Kolejną wiadomość można wysłać po minucie. Udana wysyłka unieważnia poprzedni kod. Po potwierdzeniu adresu użytkownik podaje osobną nazwę i hasło. Imię i nazwisko są opcjonalne. Nazwa ma od 3 do 32 znaków ASCII. Zaczyna się od litery lub cyfry i może zawierać także kropki, podkreślenia i łączniki. Keycloak zapisuje nazwę małymi literami i tworzy konto ze zweryfikowanym adresem oraz uprawnieniem `calorie-api:user`. Do tego samego konta można zalogować się nazwą lub adresem e-mail.

## Aktualizacja istniejącego realmu

Import podczas startu pomija już istniejący realm. Przed aktualizacją wykonaj kopię PostgreSQL i przećwicz poniższe kroki na odtworzonej kopii z osobną instancją Keycloak oraz testowym SMTP. Wdróż nowy obraz Keycloak. Użyj krótkotrwałego tokena administratora z dostępem do konfiguracji realmu i profilu użytkownika. Skrypt odczytuje token bez wyświetlania. W pierwszym wywołaniu sprawdza aktualny stan, a w drugim zapisuje i weryfikuje zmiany.

```powershell
python infra/keycloak-native/migrate_username.py --origin https://HOST
python infra/keycloak-native/migrate_username.py --origin https://HOST --apply
```

Dla testowego CA przekaż `--ca-file`. Po udanej migracji ponowne wywołanie potwierdza gotowy stan. Skrypt przełącza `registrationEmailAsUsername` i usuwa wymagalność imienia oraz nazwiska w bieżącym profilu. Konfiguruje krok hasła bezpośrednio w rejestracji i dopisuje brakujące callbacki Androida, zachowując istniejące adresy klienta. Zachowuje rekordy kont, ich identyfikatory, sesje i istniejącą konfigurację logowania e-mailem. Dotychczasowi użytkownicy nadal logują się swoimi adresami. Udostępnij klienta obsługującego pole nazwy przed udostępnieniem rejestracji, ponieważ starszy klient wysyła formularz bez nowego wymaganego pola. Na kopii potwierdź zachowanie identyfikatora istniejącego konta i wykonaj pełną próbę rejestracji.

Po migracji można nadać osobną nazwę pojedynczemu, zweryfikowanemu kontu wybranemu po identyfikatorze Keycloak. Wykonaj tę operację przy zamkniętym publicznym dostępie do Keycloak, gdyż REST API wymaga czasowego włączenia ustawienia `Edit username` w realmie. Użyj tokena z prawem do zarządzania realmem i tym użytkownikiem. Skrypt przywraca ustawienie po operacji. Po przerwaniu procesu sprawdź jego stan przed wznowieniem publicznego dostępu. Keycloak sprawdza unikalność nazwy i zachowuje identyfikator konta oraz jego dane logowania. Ponowienie dla tej samej nazwy potwierdza stan.

```powershell
python infra/keycloak-native/migrate_username.py --origin https://HOST --user-id ID --username NAZWA --apply
```

W prywatnej sieci wdrożeniowej można użyć `--private-keycloak` zamiast `--origin`. Ten tryb łączy się z wewnętrzną usługą Keycloak i pobiera token z danych administratora przekazanych w `KEYCLOAK_MIGRATION_ADMIN_USERNAME` oraz `KEYCLOAK_MIGRATION_ADMIN_PASSWORD`.

## Sprawdzenie na izolowanej instancji

Przy działającym Keycloak i Mailpit uruchom skrypt z katalogu repozytorium. Skrypt tworzy losowe konto testowe w podanym realm.

```powershell
python infra/keycloak-native/check_native_auth.py --issuer https://10.0.2.2:39443/realms/kalorie --ca-file <certyfikat-CA> --local-route
```

Port Mailpit domyślnie wynosi 39080 i można go zmienić przez `--mailpit`. Sprawdzenie obejmuje odrzucenie błędnego kodu e-mail, hasła i formularza rejestracji starszego APK bez nazwy. Sprawdza też powiązanie zweryfikowanego adresu z kontem, unikalność nazwy, uprawnienie użytkownika, logowanie nazwą i adresem do tego samego konta, PKCE dla obu callbacków, jednokrotne użycie kodu autoryzacji oraz formularz logowania w przeglądarce. Opcja `--wait-for-resend` dodatkowo sprawdza unieważnienie kodu po ponownej wysyłce oraz unikalność zweryfikowanego adresu. Opcja `--wait-for-expiration` sprawdza pięciominutowy limit na wpisanie kodu.
