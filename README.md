# Racje i Kalorie

Dziennik posiłków i racji na Androida. Użytkownik może prowadzić dziennik offline, wybierać produkty i racje MRE, zapisywać porcje oraz przeglądać podsumowania. Dane dziennika przechowuje Room. Dla kont użytkowników aplikacja obsługuje synchronizację z backendem FastAPI i PostgreSQL.

[Architektura i weryfikacja](AGENTS.md) · [Materiały do Google Play](store/pl-PL/karta.md) · [Podpisane wydanie APK i AAB](store/WYDANIE.md)

## Android

Otwórz folder `android` w Android Studio z JDK 21, Android SDK Platform 36 i Build Tools 35.0.0. Wybierz moduł `app` i emulator z Androidem 8.0 lub nowszym. Ustaw w ignorowanym `android/local.properties` publiczne adresy HTTPS w polach `CALORIE_API_BASE_URL` (ścieżka `/api/v1`) i `CALORIE_OIDC_ISSUER` (ścieżka `/realms/kalorie`) na tej samej stałej domenie. W Android Studio wybierz wariant `debug` i naciśnij Run. Z katalogu `android` dostępne są też polecenia:

```powershell
.\gradlew.bat :app:assembleDebug
adb devices
adb -s NUMER_EMULATORA install app/build/outputs/apk/debug/app-debug.apk
```

Aplikacja przechowuje dziennik gościa na urządzeniu. Konto w domenie wdrożenia umożliwia synchronizację. Do pracy nad kodem bez publicznych usług CI używa osobnego wariantu `qa`. Laboratorium z lokalnym certyfikatem i pocztą testową uruchamia się jawnie przez `:app:assembleLocal` z parametrami `CALORIE_LOCAL_API_BASE_URL` i `CALORIE_LOCAL_OIDC_ISSUER`. Wariant publiczny wymaga prawidłowych adresów już podczas kompilacji.

### Wydanie Android App Bundle

Pierwsze wydanie do Play ma identyfikator `pl.roseru.kalorie.play`. Można zainstalować je obok dotychczasowego APK o identyfikatorze `pl.roseru.kalorie`. Każda instalacja ma własną bazę lokalną. Aby odczytać dziennik z serwera, zsynchronizuj wpisy w starej aplikacji i połącz nowe wydanie z tym samym kontem i wystawcą. Wpisy gościa i niewysłane dane pozostają w pierwotnej aplikacji. Play Console przyjmuje AAB podpisany kluczem przesyłania. Sklep podpisuje aktualizacje dla użytkowników kluczem Play App Signing. Kolejne wydania Play muszą zachować identyfikator i ciągłość podpisu.

W środowisku zadania budującego ustaw `CALORIE_UPLOAD_STORE_FILE` na ścieżkę do magazynu klucza przesyłania. Z menedżera sekretów przekaż również `CALORIE_UPLOAD_STORE_PASSWORD`, `CALORIE_UPLOAD_KEY_ALIAS` i `CALORIE_UPLOAD_KEY_PASSWORD`. Z katalogu `android` uruchom poniższe polecenie w PowerShellu po ustawieniu własnej domeny, wersji i numeru kompilacji.

```powershell
.\gradlew.bat :app:bundleRelease "-PCALORIE_API_BASE_URL=https://$publicHost/api/v1" "-PCALORIE_OIDC_ISSUER=https://$publicHost/realms/kalorie" "-PCALORIE_VERSION_CODE=$versionCode" "-PCALORIE_VERSION_NAME=$versionName"
```

Wynikiem jest `app/build/outputs/bundle/release/app-release.aab`. Za każdym razem zwiększaj numer względem ostatniej wersji wysłanej do sklepu. W kanale wewnętrznym sprawdź instalację, logowanie i aktualizację z zachowaniem wpisu. Wydanie do produkcji przechodzi procedurę Play Console właściwą dla konta wydawcy. [Play App Signing](https://developer.android.com/studio/publish/app-signing)

## Konta demonstracyjne

Na publicznym serwerze uczestnik rejestruje w aplikacji swój e-mail, nazwę i hasło, potwierdza kod z własnej skrzynki i loguje się nazwą lub e-mailem.

Do izolowanej próby operator może utworzyć zwykłe konto w realmie demonstracyjnym poleceniem `uv run --python 3.13 python tools/create_demo_account.py --issuer https://HOST/realms/kalorie --verified-demo-email`. Skrypt pyta w terminalu o dane konta i poświadczenia operatora Keycloak. Flaga `--verified-demo-email` wymaga fikcyjnego adresu w domenie `.invalid` i oznacza go jako zweryfikowany dla próby logowania. Jedyna rola tych kont w API to `calorie-api:user`. Podaj uczestnikom ich własne adresy i hasła poza Git. Opcje `--admin-url` i `--ca-file` pomagają podłączyć skrypt do lokalnego Keycloak przez zweryfikowane HTTPS.

## Backend

Backend wymaga Pythona 3.13, uv i PostgreSQL 17. Lokalną bazę możesz przygotować przez `infra/local/compose.yaml`. Skopiuj `infra/local/.env.example` do `infra/local/.env`, ustaw własne hasła i uruchom w katalogu repozytorium:

```sh
docker compose --env-file infra/local/.env -f infra/local/compose.yaml up -d --wait
```

Przejdź do `backend`, wykonaj `uv sync --locked` i skonfiguruj środowisko procesu według `.env.example`. `DATABASE_URL` ma postać `postgresql+psycopg://LOGIN:HASLO@127.0.0.1:5432/calorie_app`. Ustaw trwały `CATALOG_PAGE_TOKEN_SECRET` z 32 losowych bajtów w postaci 64 małych cyfr szesnastkowych. Wykonaj `uv run alembic upgrade head` z rolą `calorie_app_migrator`, a następnie ustaw `DATABASE_URL` dla roli `calorie_app_api` i uruchom:

```sh
uv run uvicorn calorie_app.main:create_app --factory --host 127.0.0.1 --port 8000 --no-access-log
```

Stan usługi sprawdzisz przez `/health/live` i `/health/ready`. Dla chronionych operacji skonfiguruj po stronie API zaufane `OIDC_ISSUER` i `OIDC_JWKS_URL`. [Kontrakt API](backend/openapi.json).

Publiczny host z HTTPS, Keycloak i bazą PostgreSQL możesz uruchomić z przetestowanego artefaktu ARM64. [Instrukcja wdrożenia](infra/deploy/README.md) · [Wdrożenie przez GitHub Actions i dostęp operatora](infra/deploy/RUNNER.md).

## OpenAI

OpenAI obsługuje propozycję posiłku ze zdjęcia i tekstowe objaśnienie wyliczonej korekty energii. Wysyłka do dostawcy jest domyślnie wyłączona. Klucz `OPENAI_API_KEY` wprowadza operator wyłącznie w środowisku backendu. Do uruchomienia integracji potrzebne są:

1. Ustawienia `AI_OPENAI_LIVE_ENABLED=true`, `AI_PROJECT_ID`, `AI_ENVIRONMENT_ID` i prywatny katalog `AI_PHOTO_ROOT`, wspólne dla API i workera. Dla zdjęć w demonstracji ustaw `AI_PHOTO_OPENAI_MODEL=gpt-5.4-2026-03-05`. Objaśnienie korekty energii domyślnie korzysta z `gpt-5.4-mini-2026-03-17`.
2. Pula skonfigurowana z roli migratora przez `uv run python -m calorie_app.modules.ai.cli configure-pool --epoch <sync_epoch>` dla bieżącej epoki bazy.
3. Osobny login workera z rolą `calorie_app_ai_worker`. [Skrypt przygotowania roli](infra/local/provision_ai_worker.py) używa administracyjnego połączenia PostgreSQL i zmiennych `AI_WORKER_LOGIN` oraz `AI_WORKER_PASSWORD`. Z połączeniem workera uruchom `uv run python -m calorie_app.worker`.

API wymaga zgody użytkownika na operację. Transport ogranicza czas wysyłki do 30 sekund i nie powtarza automatycznie płatnego żądania. Testy adaptera podstawiają odpowiedzi HTTP i działają bez klucza: `uv run python -m pytest tests/unit` z katalogu `backend`.
