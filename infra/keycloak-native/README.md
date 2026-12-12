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

## Odbiór poczty z publicznego wydania

Przygotuj zweryfikowaną domenę nadawczą i poświadczenia do transakcyjnego SMTP obsługującego AUTH z nazwą i hasłem lub kluczem SMTP. Ustaw SPF, DKIM i DMARC według instrukcji dostawcy. Z hosta wdrożenia musi działać połączenie do serwera dostawcy i musi być zaufany jego certyfikat. Użyj portu i trybu podanego przez dostawcę, zwykle 587 z STARTTLS lub 465 z niejawnym TLS. W Keycloak 26.8.2 włączony STARTTLS wymaga skutecznej negocjacji TLS. [Konfiguracja poczty w Keycloak](https://www.keycloak.org/docs/26.8.2/server_admin/index.html#configuring-email-for-a-realm) · [Wymagany STARTTLS](https://www.keycloak.org/docs/26.8.2/upgrading/)

| Stan bazy Keycloak | Ustawienia SMTP |
| --- | --- |
| Nowy realm | Ustaw `CALORIE_SMTP_HOST`, `CALORIE_SMTP_PORT`, `CALORIE_SMTP_FROM`, `CALORIE_SMTP_USER` i `CALORIE_SMTP_PASSWORD` w prywatnym `runtime.env`. Ustaw `CALORIE_SMTP_AUTH=true` i dokładnie jeden z przełączników `CALORIE_SMTP_STARTTLS` oraz `CALORIE_SMTP_SSL` na `true`, drugi na `false`. Przy pierwszym imporcie Keycloak zapisuje wartości w realmie. |
| Istniejący realm | Publiczne wdrożenie stosuje `CALORIE_SMTP_*` przez prywatny Admin API. Przy ręcznej zmianie wybierz `kalorie` i **Realm settings → Email** oraz wpisz te same ustawienia do prywatnego `runtime.env`. Restart z `--import-realm` pomija istniejący realm. Przy odtworzeniu bazy Keycloak początkowo korzysta z SMTP zapisanego w kopii. |

[Import realmu podczas startu](https://www.keycloak.org/server/importExport) opisuje podstawianie zmiennych i zachowanie istniejących realmów.

Z kontenera migracji w prywatnej sieci Compose można wykonać `python /maintenance/configure_smtp.py --private-keycloak --apply`. Skrypt korzysta z poświadczeń operatora `KEYCLOAK_MIGRATION_ADMIN_USERNAME` i `KEYCLOAK_MIGRATION_ADMIN_PASSWORD` oraz tych samych zmiennych SMTP co Keycloak. Po zapisie odczytuje konfigurację zapisaną w realmie. Przy każdym zastosowaniu przekazuje hasło z `runtime.env`, ponieważ Admin API zwraca wartość zamaskowaną i porównanie pól jawnych mogłoby pominąć zmianę hasła. Wywołanie bez `--apply` porównuje dostępne pola bez zapisu. Obie operacje działają bez wysyłania wiadomości.

Na VM sprawdzaj konfigurację realmu z kontenera migracji przez prywatny interfejs. Przykład poniżej zakłada skonfigurowane polecenie Compose wdrożenia w tablicy `compose`.

```bash
"${compose[@]}" run --rm --no-deps -T realm-migrate \
  python /maintenance/configure_smtp.py --private-keycloak
```

Jeżeli masz zaufany administracyjny origin HTTPS z dostępnym Admin API, możesz też użyć kontroli z komputera operatora. Przygotuj krótkotrwały token z prawem odczytu realmu i wklej go w ukrytym polu terminala. Kontrola sprawdza wymagane ustawienia SMTP, rejestrację i reset hasła. Keycloak zwraca zamaskowane hasło. Dostarczenie potwierdź osobną próbą z publicznego stanowiska.

```powershell
python infra/keycloak-native/check_public_mail.py --issuer https://ADMIN-HOST/realms/kalorie --inspect-smtp
```

### Próba z wydanym Keycloak

Przygotuj odrębną testową skrzynkę lub nowy alias prowadzący wyłącznie do skrzynki testowej. Użyj adresu, dla którego jeszcze nie istnieje konto w realmie. Otwórz skrzynkę w aplikacji pocztowej dostawcy albo przez jego webmail na Motoroli. Zaloguj się do dostawcy w jego aplikacji lub witrynie. Skrypt nie potrzebuje poświadczeń skrzynki ani IMAP. Uruchom go z terminala mającego dostęp do publicznego HTTPS.

```powershell
python infra/keycloak-native/check_public_mail.py --issuer https://HOST/realms/kalorie --send-test-mail
```

1. Wpisz adres w ukrytym polu i potwierdź `SEND`. Odbierz pierwszą wiadomość rejestracyjną, sprawdź nadawcę i wpisz ośmiocyfrowy kod. Skrypt sprawdza blokadę natychmiastowego ponowienia.
2. Po minucie odbierz drugą wiadomość w tym samym wątku lub na liście wiadomości. Wpisz najnowszy kod. Skrypt sprawdza odrzucenie starego kodu i tworzy jedno konto z potwierdzonym adresem. Kod jest ważny pięć minut.
3. Odbierz wiadomość resetowania hasła. Skopiuj oryginalny adres linku Keycloak bez otwierania go i wklej w ukrytym polu. Skrypt sprawdza zgodność z dokładnym issuerem, zmienia hasło i potwierdza logowanie do tego samego konta, odrzucenie starego hasła oraz jednokrotność linku.
4. Zapisz czas UTC, wydanie, issuer, wyniki obu prób i informację, czy wiadomości dotarły do skrzynki odbiorczej lub spamu. Zachowaj statusy `PASS` i ewentualny kod błędu bez treści poczty, kodów, linków i poświadczeń. Do kolejnej próby wybierz nowy adres testowy.

Próbę samym telefonem wykonaj na LTE w publicznej wersji aplikacji. Rozpocznij rejestrację, sprawdź blokadę ponowienia przez pierwszą minutę i po jej upływie ponów wysyłkę. Przekonaj się, że formularz odrzuca pierwszy kod i przyjmuje drugi. Po utworzeniu konta rozpocznij reset z formularza logowania w przeglądarce Keycloak, otwórz link otrzymany na skrzynkę testową, zmień hasło i zaloguj się ponownie w aplikacji. Potwierdź odrzucenie starego hasła.

### Diagnoza wyniku

| Wynik | Co sprawdzić |
| --- | --- |
| Brak połączenia, błąd TLS lub status 503 | Publiczny DNS, certyfikat i dokładny issuer, gotowość Keycloak oraz stan bramy wydania. |
| Admin API zwraca 401 lub 403 | Ważność tokena i uprawnienie odczytu realmu `kalorie`. |
| `mail_unavailable` | Zapisane ustawienia realmu, dostęp sieciowy do serwera SMTP, tryb TLS, poświadczenia i uprawnienie do nadawania z adresu `From`. Użyj przefiltrowanych logów serwera i zdarzeń dostawcy. |
| Formularz potwierdza wysłanie, wiadomość nie dociera | Sprawdź spam, kwarantannę, listę blokad dostawcy, zdarzenia doręczenia i odbicia oraz poprawność aliasu. Formularz resetu może potwierdzić żądanie także dla adresu bez konta. |
| Link ma niewłaściwy adres lub jest odrzucony | Sprawdź konfigurację publicznego hosta Keycloak, czas ważności akcji, czy link był już otwarty i czy dostawca zastąpił go adresem śledzącym. |

Testy lokalne konfiguracji i walidacji linku uruchom poleceniem `python -m unittest discover -s infra/keycloak-native -v`.
