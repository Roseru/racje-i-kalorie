# Racje i Kalorie — przekazanie projektu

## Stan wydania

Racje i Kalorie to aplikacja Android do prowadzenia dziennika posiłków i racji MRE. Wersja demonstracyjna to `0.9.0` z `versionCode 59`. Aktualna praca nad natywnymi kontami i wdrożeniem jest na gałęzi `dev/prezentacja-serwer-logowanie` w repozytorium `Roseru/racje-i-kalorie`. Jej stan można prześledzić w roboczym PR. [Pull request #1](https://github.com/Roseru/racje-i-kalorie/pull/1)

- Dziennik gościa, katalog MRE, zapisywanie porcji i podsumowania działają lokalnie. Dane konta można prowadzić offline i synchronizować po powrocie połączenia.
- Na lokalnym środowisku testowym sprawdzono Android Studio **Run**, logowanie zwykłym kontem, wylogowanie, założenie konta ośmiocyfrowym kodem z Mailpit, powiązanie konta z API, zapis i synchronizację posiłku oraz odtworzenie sesji i wpisu po ponownym uruchomieniu aplikacji.
- Dla zdjęć lokalnie potwierdzono poprawne uruchomienie workera OpenAI i odpowiedź `GET /api/v1/ai/capabilities` z `available=true`. Próba skrótu startowego nie przesyłała zdjęcia do dostawcy. Wynik modelu pozostaje propozycją do sprawdzenia przez użytkownika. Próba nie obejmowała pełnego przebiegu rankingu ani Nemesis.
- CI buduje APK debug i pakiet backendu ARM64. Wdrożenie publiczne na Oracle we Frankfurcie pozostaje odłożone. Skrypt promocji jest przygotowany, a sprawdzenie CD na docelowym serwerze pozostaje otwarte.
- Publiczne APK ze standardowego builda ma puste adresy backendu i wystawcy. Działa w trybie gościa. Aby używać logowania, synchronizacji i analizy zdjęć, zbuduj APK dla własnego uruchomionego środowiska. Wersja jest podpisana kluczem debug użytym do danego builda. Sprawdź podpis przed aktualizacją urządzenia z istniejącymi danymi.

## Mapa kodu

| Obszar | Gdzie zacząć |
| --- | --- |
| Uruchomienie Androida | `android/app`, `CalorieApplication.kt`, `MainActivity.kt` |
| Interfejs i dziennik | `ui/`, `data/DiaryRepository.kt`, `data/Database.kt`, `data/CanonicalMeals.kt` |
| Sesja i rejestracja | `session/SessionController.kt`, `session/NativeAuthDialog.kt`, `infra/keycloak-native/` |
| Kolejka, ponowienie i odczyt | Android `sync/SyncWork.kt`, `core/sync/`, `data/MealPushStore.kt`, `data/ServerDiaryStore.kt` oraz backend `modules/sync/` |
| Katalog offline | `android/app/src/main/assets/catalog/mre2026/`, Android `core/catalog/`, backend `modules/catalog/` |
| Analiza zdjęć | Android `photo/`, backend `modules/ai/`, `modules/jobs/` i `worker.py` |
| API, tożsamość i schemat bazy | `backend/openapi.json`, `backend/src/calorie_app/main.py`, `modules/identity/`, `backend/migrations/` |
| Budowa, CI i serwer | `android/gradle/`, `backend/uv.lock`, `.github/workflows/verify-release.yml`, `infra/deploy/`, `infra/oci/` |

Ścieżki Kotlin w tabeli są względne wobec `android/app/src/main/java/pl/roseru/kalorie/`. Ścieżki modułów Pythona są względne wobec `backend/src/calorie_app/`. Backend korzysta z FastAPI, SQLAlchemy, PostgreSQL 17 i Alembic. Android korzysta z Kotlin, Compose, coroutines, Room, WorkManager oraz Retrofit i OkHttp.

## Jak przechodzą dane

1. **Zapis posiłku.** Formularz Compose przekazuje dane do modelu widoku i repozytorium. Room przechowuje lokalny dziennik. Dla zapisu kwalifikującego się do synchronizacji w tej samej transakcji utrwalana jest operacja w kolejce konta. Gość ma odrębny dziennik.
2. **Tożsamość.** Klient publiczny `calorie-android` używa Authorization Code z PKCE S256. Formularze podstawowego logowania i rejestracji są renderowane w Androidzie, a wyzwania i konta obsługuje Keycloak. Rejestracja weryfikuje kod e-mail przed utworzeniem konta. Obsługa niektórych wymaganych akcji konta może użyć przeglądarki. Backend sprawdza podpis JWT, dokładnego wystawcę, `aud=calorie-api` i rolę `calorie-api:user`. Powiązanie tożsamości zależy od pary `(issuer, sub)`.
3. **Synchronizacja.** Po powiązaniu konta klient pobiera stan i checkpoint. `POST /api/v1/sync/push` przetwarza operacje z identyfikatorami, epoką i rewizją. Serwer potwierdza operację po zapisie. Ponowienie tej samej operacji zachowuje identyfikator i może zwrócić `already_applied`. `GET /api/v1/sync/pull` jest osobnym odczytem. Zmiana `sync_epoch` wymaga uzgodnienia z zachowaniem niewysłanych danych. Linkując nowe środowisko, stosuj odrębny profil emulatora lub konto testowe.
4. **Zdjęcie.** Android wysyła zdjęcie dopiero po zgodzie. API umieszcza zadanie w kolejce. Worker z wydzieloną rolą bazy wywołuje dostawcę i zapisuje propozycję do edycji. Dziennik aktualizuje się po zatwierdzeniu jej przez użytkownika. Przy braku makr wartość może pozostać nieznana. Testy jednostkowe używają atrap HTTP.
5. **Gotowość.** `/health/live` odpowiada za proces, `/health/ready` potwierdza połączenie z właściwą bazą i rewizją `0027_openai_photo`, a OIDC discovery pozwala sprawdzić wystawcę i klucze JWKS. Osobno sprawdź chronione połączenie konta z API oraz `GET /api/v1/ai/capabilities`.

## Uruchomienie i weryfikacja

1. **Android.** Zainstaluj JDK 21, Android SDK Platform 35 i Build Tools 35.0.0. Otwórz `android` w Android Studio, wybierz `app` i emulator lub testowy telefon. W Windowsie użyj ścieżki checkoutu bez polskich znaków, jeśli AGP odrzuca długą albo unicode'ową ścieżkę. Kompilację uruchamia `./gradlew :app:assembleDebug` albo `.\gradlew.bat :app:assembleDebug`. Wynik znajduje się pod `android/app/build/outputs/apk/debug/app-debug.apk`.
2. **Konfiguracja klienta.** Do ignorowanego `android/local.properties` wpisz `CALORIE_API_BASE_URL=https://HOST/api/v1` i `CALORIE_OIDC_ISSUER=https://HOST/realms/kalorie`. Możesz je także przekazać jako właściwości `-P` podczas kompilacji. Dla izolowanego lokalnego środowiska `android/dev-ca.pem` może zawierać jeden publiczny certyfikat CA ufany przez build debug. Adres hosta Windowsa z Android Emulator to zwykle `10.0.2.2`. Fizyczny telefon wymaga osiągalnego adresu HTTPS lub przygotowanego przekierowania USB. Certyfikat i dokładny issuer muszą pasować do wybranej konfiguracji.
3. **Backend.** Przygotuj PostgreSQL 17 z `infra/local/compose.yaml`, lokalną konfigurację z plików `.env.example` i Pythona 3.13 z `uv sync --locked` w katalogu `backend`. Wykonaj `uv run --locked alembic upgrade head` rolą migratora. Proces FastAPI uruchom rolą API. Skonfiguruj dokładny issuer i zaufany endpoint JWKS. Rozbudowaną konfigurację z Keycloak i Caddy opisuje `infra/deploy/README.md`. Lokalny test rejestracji może używać Mailpit. [Uruchomienie backendu](README.md#backend) · [Keycloak](infra/keycloak-native/README.md)
4. **Sprawdzenie regresji.** Z `backend` wykonaj `uv run --locked python -m pytest`. Z `android` uruchom `:app:lintDebug` i `:app:assembleDebug`. Użyj `infra/keycloak-native/check_native_auth.py` wyłącznie na izolowanym realmie z testowym Mailpit. Próbę rozpocznij na syntetycznym koncie, utwórz drugie, powiąż je z serwerem, zapisz posiłek, potwierdź synchronizację i sprawdź stan po ponownym otwarciu aplikacji. Badając zdjęcia, najpierw sprawdź gotowość API i workera. Płatne wywołanie testowe uzgodnij osobno.
5. **CI/CD.** Workflow `Verify Android and ARM64 backend` uruchamia lint, buduje APK, testuje backend i sprawdza obrazy ARM64 na PostgreSQL i Keycloak. Wydanie serwerowe jest skojarzone z konkretnym SHA. `infra/deploy/promote.py` sprawdza wynik workflow, SHA artefaktu i klucz SSH hosta. Na docelowym serwerze stosuj `infra/deploy/deploy.sh`, trwałe wolumeny i konfigurację w `runtime.env`. Po uruchomieniu sprawdź publiczne HTTPS i rzeczywiste logowanie z urządzenia. [Wdrożenie](infra/deploy/README.md) · [Konfiguracja Oracle](infra/oci/README.md)

## Kolejne prace

- Przed optymalizacją zmierz pierwszy start dziennika, import katalogu MRE i czas kompilacji. Porównuj z tą samą konfiguracją i danymi. Po zmianach powtórz próbę konta, synchronizacji i ponownego otwarcia aplikacji.
- Jeśli Android Studio pokazuje `[untrusted]`, właściciel potwierdza zaufanie otwartemu checkoutowi. Po Gradle Sync sprawdź, czy Studio importuje moduł `app`, a wybrany emulator jest widoczny w **Running Devices**. Gdy emulator został uruchomiony bez okna, samo `adb shell am start` uruchamia aplikację, a widoczny podgląd wymaga osobnego otwarcia okna urządzenia.
- Jeśli analiza zdjęć jest niedostępna, sprawdź najpierw powiązanie konta z API, konfigurację puli dla wybranego modelu oraz gotowość workera i jego katalogu zdjęć. Dla architektury ARM64 używaj obrazów ze sprawdzonego wydania. Na lokalnym środowisku testowym zachowaj oddzielną bazę i profil emulatora.

## Zasady przy przekazywaniu wersji

- Zacznij od `git status --short --branch` oraz porównania gałęzi z remotes. Szanuj lokalne zmiany i ustawienia użytkownika. Powiąż przekazywane APK z konkretnym commitem i sumą SHA-256.
- `OPENAI_API_KEY` ustawiaj w środowisku backendu. Używaj wersjonowanych plików `.env.example` jako wzorów. Dane kont, tokeny, prywatne certyfikaty, bazy i materiały grupy do obrony przechowuj poza publicznym repozytorium. Przed wysłaniem APK sprawdź jego zasoby i adresy usług.
- Przy poprawkach logowania lub synchronizacji zachowaj rozdzielenie dziennika gościa i konta. Aktualizację Androida testuj bez odinstalowywania poprzedniej aplikacji, z tym samym podpisem i na danych testowych. W czasie diagnostyki odróżniaj brak sesji od braku sieci, błędnego issuera i odmowy operacji przez backend.
