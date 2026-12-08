# Wdrożenie Racji i Kalorii na OCI Ampere A1

Jedna maszyna z Linuksem ARM64 obsługuje Caddy, API FastAPI, Keycloak i PostgreSQL 17. Caddy odnawia publiczny certyfikat i przyjmuje ruch na portach 80 oraz 443. API, baza i port zarządzania Keycloak działają w sieciach Dockera. Każda usługa otrzymuje własne poświadczenia bazy. Dane PostgreSQL, katalog, zdjęcia oraz certyfikaty trafiają na trwałe wolumeny.

## 1. Przygotuj host

1. W OCI wybierz maszynę Ampere A1 i obraz Ubuntu ARM64 oznaczone jako Always Free. Użyj publicznego IPv4, którego możesz zachować przy restartach. Sprawdź bieżący przydział w konsoli OCI. [Limity Always Free](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm)
2. W regułach OCI i zaporze hosta otwórz TCP 80 i 443 dla odbiorców oraz TCP 22 tylko dla adresu operatora. Zapewnij wychodzący ruch HTTPS i dostęp do zaufanego SMTP na porcie 587, jeżeli włączasz kody e-mail. Zainstaluj Docker Engine z Compose v2, Python 3, `curl`, `unzip` i `openssl`.
3. Ustaw własną nazwę DNS wskazującą na IPv4 lub użyj nazwy w rodzaju `203-0-113-20.sslip.io` dla adresu 203.0.113.20. Adres w przykładzie jest dokumentacyjny. Używaj tej samej nazwy przy kolejnych wydaniach. Zmiana issuera oznacza nowe powiązanie kont po stronie API. Uzyskanie certyfikatu dla współdzielonego `sslip.io` zależy od limitów ACME. [Limity Let's Encrypt](https://letsencrypt.org/docs/rate-limits/)

## 2. Zbuduj i pobierz jedno wydanie

Workflow `Verify Android and ARM64 backend` uruchamia Gradle na JDK 21, testy Pythona według `uv.lock` i buduje obrazy ARM64. Test Compose uruchamia PostgreSQL od pustego wolumenu, wykonuje migracje i dwukrotny import katalogu MRE rolą migratora, potwierdza 111 produktów i 24 racje oraz sprawdza health API, OIDC discovery, JWKS i odrzucenie żądania bez tokena. Prywatny CA w CI służy wyłącznie temu testowi.

1. Przed buildem APK dla tej instancji ustaw w zmiennych repozytorium GitHub Actions `CALORIE_API_BASE_URL=https://HOST/api/v1` i `CALORIE_OIDC_ISSUER=https://HOST/realms/kalorie`.
2. Wypchnij zatwierdzony commit na gałąź tego repozytorium lub uruchom workflow ręcznie. Po przejściu obu jobów zapisz numer uruchomienia, nazwę gałęzi i pełny SHA commita. APK debug dla testów i demonstracji znajduje się w artefakcie `android-debug-COMMIT` tego samego uruchomienia.
3. Na VM utwórz z prawami 600 plik `~/calorie/state/runtime.env` na podstawie [szablonu](.env.example) i uzupełnij go według sekcji poniżej. Poświadczenia serwera pozostają na VM.
4. Potwierdź fingerprint klucza hosta z konsoli OCI i wpisz odpowiadający mu klucz do pliku `known_hosts` operatora. Na komputerze operatora użyj Pythona 3.10+ i OpenSSH. Skrypt poprosi o token GitHub z prawem odczytu Actions dla repozytorium, chyba że podasz go w `GITHUB_TOKEN`.

```powershell
python infra/deploy/promote.py --run $run --branch dev/prezentacja-serwer-logowanie --sha $sha --ssh-target "ubuntu@$ip" --identity $key --known-hosts $knownHosts --public-host $publicHost
```

Polecenie weryfikuje pomyślne wykonanie właściwego workflow dla danego repozytorium, gałęzi oraz SHA. Pobiera wyłącznie wskazane wydanie ARM64, sprawdza jego SHA256 z GitHub, przesyła do nowego katalogu wydania i uruchamia migracje oraz wdrożenie po SSH. Na koniec weryfikuje publiczny HTTPS z komputera operatora. Port SSH może pozostać ograniczony do tego komputera.

GitHub dostarcza standardowe runnery ARM64. W prywatnym repozytorium sprawdź dostępny przydział minut i przestrzeni przed wykonaniem ręcznych buildów. [Rozliczanie GitHub Actions](https://docs.github.com/en/actions/concepts/billing-and-usage)

## 3. Uruchom HTTPS, OIDC i bazę

Trzymaj `runtime.env` we wspólnym katalogu aplikacji poza katalogami wydań. Każde z pięciu haseł PostgreSQL oraz `CATALOG_PAGE_TOKEN_SECRET` wygeneruj osobnym `openssl rand -hex 32`. Ustaw osobny bootstrap admin dla Keycloak. Po pierwszym starcie utwórz w Keycloak właściwe konto operatorskie, sprawdź dostęp i usuń konto bootstrap. Import realmu wymaga składniowo poprawnego adresu w `CALORIE_SMTP_FROM`. Dla natywnej rejestracji, zmiany hasła i kodów e-mail ustaw `CALORIE_SMTP_*` według parametrów aktywnego nadawcy, zwykle uwierzytelniony SMTP 587 z STARTTLS. Keycloak wczyta wartości SMTP przy pierwszym imporcie realmu. Na kolejnych wdrożeniach zmiany SMTP wprowadź w konfiguracji istniejącego realmu w konsoli. [Start w kontenerze](https://www.keycloak.org/server/containers), [Ograniczenia SMTP OCI](https://docs.oracle.com/en-us/iaas/Content/Network/Troubleshoot/vcn_troubleshooting.htm)

Jeśli artefakt został wcześniej pobrany i bezpiecznie przesłany na VM, możesz uruchomić ten sam deploy z terminala hosta. Wykonaj polecenia z katalogu z ZIP.

```bash
mkdir -p "$HOME/calorie/releases" "$HOME/calorie/state"
chmod 700 "$HOME/calorie/state"
read -rp 'Pełny SHA commita z GitHub Actions: ' revision
read -rp 'Publiczna nazwa hosta bez https://: ' public_host
release="$HOME/calorie/releases/$revision"
unzip "calorie-arm64-$revision.zip" -d "$release"
cd "$release"
sha256sum --check SHA256SUMS
test -f "$HOME/calorie/state/runtime.env" ||
  install -m 600 infra/deploy/.env.example "$HOME/calorie/state/runtime.env"
```

Po uzupełnieniu pliku konfiguracji uruchom skrypt hosta.

```bash
bash infra/deploy/deploy.sh "$HOME/calorie/state/runtime.env" "$public_host" "$revision"
```

Skrypt porównuje sumy plików, SHA wydania z uruchomieniem CI oraz architekturę i etykiety obrazów. Przy aktualizacji zatrzymuje procesy aplikacji przed kopią logiczną PostgreSQL i migracją. Po starcie czeka na odpowiedzi API i dokładny issuer przez HTTPS. Przy błędzie sprawdź stan i logi usług przez Compose z tym samym `--env-file`, `-f`, `--project-name calorie-public` oraz zmiennymi `PUBLIC_HOST` i `CALORIE_RELEASE`. Zachowaj kopie PostgreSQL oraz kopie stanów `catalog_data` i `photo_data` poza VM. Przy przywracaniu po zmianie schematu odtwórz zgodny stan danych według planu odtwarzania i uruchom odpowiadający mu sprawdzony artefakt.

Zweryfikuj z innego urządzenia `https://HOST/health/ready` oraz `https://HOST/realms/kalorie/.well-known/openid-configuration`. W OIDC klient `calorie-android` używa Authorization Code z PKCE S256 i redirectu `pl.roseru.kalorie:/oauth2redirect`. Access token zawiera audience `calorie-api` oraz u zwykłego użytkownika rolę `calorie-api:user`. Konsola administracyjna działa pod `https://HOST/admin/`. Przed udostępnieniem zaloguj się zwykłym kontem z APK, załóż drugie konto i sprawdź synchronizację oraz dostarczenie poczty na uprawnione skrzynki.

## 4. Worker zdjęć OpenAI

W podstawowym bezpłatnym wdrożeniu `AI_OPENAI_LIVE_ENABLED=false`, a worker nie startuje. Wdrożenie z działającą analizą zdjęć OpenAI wymaga świadomej zgody na płatne wywołania, oddzielnego klucza OpenAI i konta workera. Po ich zatwierdzeniu ustaw w `runtime.env` `AI_PROJECT_ID`, `AI_ENVIRONMENT_ID`, `AI_OPENAI_LIVE_ENABLED=true`, `OPENAI_API_KEY` oraz losowe szesnastkowe `AI_WORKER_PASSWORD`. Domyślny model zdjęć to `gpt-5.4-mini-2026-03-17`. Ustaw `AI_PHOTO_OPENAI_MODEL=gpt-5.4-2026-03-05`, aby użyć pełnego GPT-5.4 dla zdjęć. W poniższych poleceniach użyj hosta i SHA wdrożonego wydania.

```bash
export PUBLIC_HOST="$public_host" CALORIE_RELEASE="$revision"
compose=(docker compose --env-file "$HOME/calorie/state/runtime.env"
  --project-name calorie-public -f infra/deploy/compose.yaml)
"${compose[@]}" run --rm provision-ai-worker
epoch="$("${compose[@]}" exec -T postgres psql -U postgres -d calorie_app -Atqc \
  'SELECT sync_epoch FROM app.installation_state WHERE id = 1')"
"${compose[@]}" run --rm migrate python -m calorie_app.modules.ai.cli configure-pool --epoch "$epoch"
```

Jeżeli używasz pełnego GPT-5.4 dla zdjęć i chcesz również generować objaśnienia energii, skonfiguruj dodatkową pulę dla modelu mini.

```bash
"${compose[@]}" run --rm -e AI_PHOTO_OPENAI_MODEL=gpt-5.4-mini-2026-03-17 migrate \
  python -m calorie_app.modules.ai.cli configure-pool --epoch "$epoch"
```

```bash
bash infra/deploy/deploy.sh "$HOME/calorie/state/runtime.env" "$public_host" "$revision"
```

API i worker współdzielą prywatny wolumen zdjęć. Kolejne wdrożenia przeczytają `AI_OPENAI_LIVE_ENABLED` z pliku środowiska i uruchomią workera po migracji, jeśli ta opcja ma wartość `true`.
