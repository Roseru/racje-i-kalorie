# Racje i Kalorie

Dziennik posiłków i racji na Androida. Użytkownik może prowadzić dziennik offline, wybierać produkty i racje MRE, zapisywać porcje oraz przeglądać podsumowania. Dane dziennika przechowuje Room. Dla kont użytkowników aplikacja obsługuje synchronizację z backendem FastAPI i PostgreSQL.

## Android

Otwórz folder `android` w Android Studio z JDK 21, Android SDK Platform 35 i Build Tools 35.0.0. Wybierz moduł `app` i emulator z Androidem 8.0 lub nowszym. Wersję debug możesz też zbudować z katalogu `android`:

```powershell
.\gradlew.bat :app:assembleDebug
adb devices
adb -s NUMER_EMULATORA install app/build/outputs/apk/debug/app-debug.apk
```

Dziennik gościa działa od razu. Do logowania i synchronizacji ustaw w lokalnych właściwościach Gradle publiczny adres HTTPS `CALORIE_API_BASE_URL` z końcówką `/api/v1` i issuer `CALORIE_OIDC_ISSUER`. Serwer tożsamości musi obsługiwać skonfigurowanego klienta OIDC i callback aplikacji.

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

## OpenAI

OpenAI obsługuje propozycję posiłku ze zdjęcia i tekstowe objaśnienie wyliczonej korekty energii. Wysyłka do dostawcy jest domyślnie wyłączona. Klucz `OPENAI_API_KEY` wprowadza operator wyłącznie w środowisku backendu. Do uruchomienia integracji potrzebne są:

1. Ustawienia `AI_OPENAI_LIVE_ENABLED=true`, `AI_PROJECT_ID`, `AI_ENVIRONMENT_ID` i prywatny katalog `AI_PHOTO_ROOT`, wspólne dla API i workera. Skonfigurowany model to `gpt-5.4-mini-2026-03-17`.
2. Pula skonfigurowana z roli migratora przez `uv run python -m calorie_app.modules.ai.cli configure-pool --epoch <sync_epoch>` dla bieżącej epoki bazy.
3. Osobny login workera z rolą `calorie_app_ai_worker`. [Skrypt przygotowania roli](infra/local/provision_ai_worker.py) używa administracyjnego połączenia PostgreSQL i zmiennych `AI_WORKER_LOGIN` oraz `AI_WORKER_PASSWORD`. Z połączeniem workera uruchom `uv run python -m calorie_app.worker`.

API wymaga zgody użytkownika na operację. Transport ogranicza czas wysyłki do 30 sekund i nie powtarza automatycznie płatnego żądania. Testy adaptera podstawiają odpowiedzi HTTP i działają bez klucza: `uv run python -m pytest tests/unit` z katalogu `backend`.
