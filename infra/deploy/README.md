# Wdrożenie Racji i Kalorii na serwerze ARM64

Jedna maszyna z Linuksem ARM64 obsługuje Caddy, API FastAPI, Keycloak i PostgreSQL 17. Caddy odnawia publiczny certyfikat i przyjmuje ruch na portach 80 oraz 443. API, baza i port zarządzania Keycloak działają w sieciach Dockera. Każda usługa otrzymuje własne poświadczenia bazy. Dane PostgreSQL, katalog, zdjęcia oraz certyfikaty trafiają na trwałe wolumeny.

## 1. Przygotuj host

1. Przygotuj Ubuntu ARM64 za pomocą stosu we Frankfurcie lub zatwierdzonego wariantu zapasowego. [OCI Frankfurt](../oci/README.md) · [Hetzner ARM64](hetzner.md)
2. W regułach chmury i hosta otwórz TCP 80 i 443 dla odbiorców oraz TCP 22 tylko dla adresu operatora. Tunel runnera potrzebuje UDP 51820 dla zmiennych adresów GitHub-hosted runnerów. Zapewnij wychodzący HTTPS i STARTTLS na TCP 587. Host potrzebuje Docker Engine z Compose co najmniej 2.24.4, Pythona 3, `curl`, `unzip`, `openssl`, `restic`, `cron` i `wireguard-tools`.
3. Ustaw rekord A nazwy w kontrolowanej przez właściciela strefie DNS. Sprawdź wskazanie IPv4 oraz usuń wpisy A i AAAA po poprzednim hoście. Wydania Androida, API, kopie i OIDC używają tej samej nazwy także przy zmianie dostawcy. Zmiana issuera oznacza nowe powiązanie kont po stronie API.

## 2. Zbuduj i pobierz jedno wydanie

Workflow `Verify Android and ARM64 backend` uruchamia Gradle na JDK 21, testy Pythona według `uv.lock` i buduje obrazy ARM64. Test Compose uruchamia PostgreSQL od pustego wolumenu, wykonuje migracje i dwukrotny import katalogu MRE rolą migratora, potwierdza 111 produktów i 24 racje oraz sprawdza health API, OIDC discovery, JWKS i odrzucenie żądania bez tokena. Prywatny CA w CI służy wyłącznie temu testowi.

1. Przed buildem APK dla tej instancji ustaw w zmiennych repozytorium GitHub Actions `CALORIE_API_BASE_URL=https://HOST/api/v1` i `CALORIE_OIDC_ISSUER=https://HOST/realms/kalorie`.
2. Wypchnij zatwierdzony commit na gałąź tego repozytorium lub uruchom workflow ręcznie. Po przejściu obu jobów zapisz numer uruchomienia, nazwę gałęzi i pełny SHA commita. APK testowe z osobnym identyfikatorem `.qa` znajduje się w artefakcie `android-qa-COMMIT` tego samego uruchomienia.
3. Na VM utwórz z prawami 600 plik `~/calorie/state/runtime.env` na podstawie [szablonu](.env.example) i uzupełnij go według sekcji poniżej. Poświadczenia serwera pozostają na VM.
4. Potwierdź fingerprint klucza hosta z konsoli OCI i wpisz odpowiadający mu klucz do pliku `known_hosts` operatora. Na komputerze operatora użyj Pythona 3.10+ i OpenSSH. Dla archiwum pobieranego z CI skrypt poprosi o token GitHub z prawem odczytu Actions, chyba że podasz go w `GITHUB_TOKEN`.

```powershell
python infra/deploy/promote.py --run $run --branch dev/publiczne-wdrozenie --sha $sha --ssh-target "ubuntu@$ip" --identity $key --known-hosts $knownHosts --public-host $publicHost
```

Polecenie weryfikuje pomyślne wykonanie właściwego workflow dla danego repozytorium, gałęzi oraz SHA. Pobiera wyłącznie wskazane wydanie ARM64, sprawdza jego SHA256 z GitHub, przesyła do nowego katalogu wydania i uruchamia migracje oraz wdrożenie po SSH. Sprawdza publiczny HTTPS z komputera operatora przy zamkniętej bramie, otwiera ruch dla tej kandydatury i potwierdza issuer. W razie błędu próbuje ponownie zamknąć ruch dla tej samej rewizji pod blokadą. Port SSH może pozostać ograniczony do komputera operatora.

Promocję z niezależnego runnera uruchom po przygotowaniu [tunelu WireGuard runnera](RUNNER.md).

GitHub dostarcza standardowe runnery ARM64. W prywatnym repozytorium sprawdź dostępny przydział minut i przestrzeni przed wykonaniem ręcznych buildów. [Rozliczanie GitHub Actions](https://docs.github.com/en/actions/concepts/billing-and-usage)

### Kandydat do Google Play i zachowany pakiet ARM64

Właściciel tworzy środowisko GitHub `google-play-release`, ustawia uprawnionych recenzentów i ogranicza gałęzie do zatwierdzonych gałęzi wydania. W tym środowisku ustawia publiczne `CALORIE_API_BASE_URL`, `CALORIE_OIDC_ISSUER` i fingerprint SHA-256 certyfikatu wysyłania `CALORIE_UPLOAD_CERT_SHA256` zgodny z Play Console. Właściciel dodaje jako sekrety `CALORIE_UPLOAD_STORE_BASE64`, `CALORIE_UPLOAD_STORE_PASSWORD`, `CALORIE_UPLOAD_KEY_ALIAS` i `CALORIE_UPLOAD_KEY_PASSWORD`. Pierwszy sekret to plik klucza wysyłania zakodowany w Base64. Klucz podpisujący aplikację pozostaje pod kontrolą Play App Signing. [Podpisywanie aplikacji Android](https://developer.android.com/studio/publish/app-signing)

Po przeglądzie commita i zielonym przebiegu CI uruchom ręcznie `Prepare signed Play release draft` dla tej gałęzi. Podaj pełne SHA, identyfikator przebiegu z adresem `/actions/runs/ID`, wersję w formacie `0.9.1` i wolny wyższy `versionCode` z Play Console. Po akceptacji środowiska workflow zweryfikuje certyfikat w AAB i powiąże go z zachowanym pakietem ARM64 z tego samego commita. Szkic GitHub Release zawiera AAB, ZIP, `RELEASE.json` i `SHA256SUMS`. Sprawdź manifest przed wdrożeniem i zachowaj dane wydania w kontrolowanym miejscu. Publikacja w Play oraz decyzja o publicznym udostępnieniu plików GitHub należą do właściciela.

GitHub udostępnia ręczne uruchamianie po dodaniu pliku `prepare-play-release.yml` do domyślnej gałęzi. Do tego czasu push gałęzi kandydata i PR uruchamiają zwykłą weryfikację CI. [Ręczne uruchamianie workflow](https://docs.github.com/en/actions/managing-workflow-runs/manually-running-a-workflow)

Dla zachowanego archiwum pobierz SHA ZIP z zatwierdzonego `SHA256SUMS` i użyj tej samej promocji po SSH. Ta ścieżka pozostaje dostępna po wygaśnięciu artefaktu CI.

```powershell
python infra/deploy/promote.py --bundle $archive --bundle-sha256 $archiveSha256 --sha $sha --ssh-target "ubuntu@$ip" --identity $key --known-hosts $knownHosts --public-host $publicHost
```

W nowych archiwach znajduje się też `infra/deploy/promote.py`. Pakiet zawiera obrazy ARM64 backendu, Keycloak, PostgreSQL i Caddy. Na przygotowanym hoście można wdrożyć go ręcznie bez GitHub Actions i bez pobierania obrazów z rejestru. Dostęp do DNS, HTTPS dla certyfikatu, SMTP oraz usług kopii zależy od konfiguracji hosta. Pakiety sprzed dołączenia obrazów bazowych zachowują poprzedni tryb pobierania PostgreSQL i Caddy.

Przed samodzielnymi poleceniami Compose z katalogu wydania wykonaj `source infra/deploy/state.sh` oraz `use_bundle "$revision"`. Te polecenia sprawdzają archiwum i ustawiają te same lokalne nazwy obrazów, których używają wdrożenie i odtworzenie.

## 3. Uruchom HTTPS, OIDC i bazę

Trzymaj `runtime.env` we wspólnym katalogu aplikacji poza katalogami wydań. Każde z pięciu haseł PostgreSQL oraz `CATALOG_PAGE_TOKEN_SECRET` wygeneruj osobnym `openssl rand -hex 32`. Ustaw `PUBLIC_OPERATOR_NAME` oraz działającą skrzynkę `PUBLIC_SUPPORT_EMAIL` dla stron prywatności i usuwania konta. Ustaw osobny bootstrap admin dla Keycloak. Po pierwszym starcie utwórz w Keycloak właściwe konto operatorskie, sprawdź dostęp i usuń konto bootstrap.

Przed wdrożeniem publicznym ustaw w `CALORIE_SMTP_*` aktywnego nadawcę, uwierzytelnianie i tryb szyfrowania dostawcy. Typowe konfiguracje używają STARTTLS na porcie 587 albo TLS na porcie 465. Dodaj do DNS wpisy wymagane przez dostawcę i sprawdź wychodzący ruch z hosta. Przy zamkniętej bramie `deploy.sh` stosuje tę konfigurację także w istniejącym realmie przez prywatny interfejs Keycloak. Osobną próbę dostarczenia kodu rejestracji i linku odzyskiwania przeprowadź na uprawnionych skrzynkach. [Start w kontenerze](https://www.keycloak.org/server/containers) · [Ograniczenia SMTP OCI](https://docs.oracle.com/en-us/iaas/Content/Network/Troubleshoot/vcn_troubleshooting.htm)

Po usunięciu konta bootstrap ustaw w `runtime.env` poświadczenia operatora Keycloak w `KEYCLOAK_MIGRATION_ADMIN_USERNAME` i `KEYCLOAK_MIGRATION_ADMIN_PASSWORD`. W trakcie wdrożenia jednorazowy kontener uruchamia dry-run, idempotentną migrację profilu i dokładnych callbacków klienta oraz ponowną kontrolę. Używa wyłącznie wewnętrznej sieci Dockera. Na świeżej VM może użyć konta bootstrap. Zamknięta brama Caddy przepuszcza jedynie health do kontroli TLS. W razie błędu podczas migracji lub weryfikacji brama pozostaje zamknięta, również po restarcie Caddy.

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

Skrypt porównuje sumy plików, SHA wydania oraz architekturę i etykiety obrazów. Przy aktualizacji zatrzymuje procesy zapisujące i tworzy kopię stanu poprzedniego wydania przed migracją. Po starcie czeka na odpowiedzi API i dokładny issuer przez HTTPS. Przy błędzie sprawdź stan i logi usług przez Compose z tym samym `--env-file`, `-f`, `--project-name calorie-public` oraz zmiennymi `PUBLIC_HOST` i `CALORIE_RELEASE`. Jeśli migracja lub test gotowości przerwą wdrożenie, można ponowić tę samą rewizję z zachowaniem kopii sprzed aktualizacji. Zmiana rewizji wymaga rozstrzygnięcia stanu przerwanego wdrożenia.

Zweryfikuj z innego urządzenia `https://HOST/health/ready` oraz `https://HOST/realms/kalorie/.well-known/openid-configuration`. W OIDC klient `calorie-android` używa Authorization Code z PKCE S256. Realm dopuszcza dwa dokładne callbacki, `pl.roseru.kalorie.play:/oauth2redirect` dla wydania Play i `pl.roseru.kalorie:/oauth2redirect` dla dotychczasowego demo. W istniejącym realmie zastosuj migrację konfiguracji klienta przed próbą wydania Play. Access token zawiera audience `calorie-api` oraz u zwykłego użytkownika rolę `calorie-api:user`. Konsola administracyjna działa pod `https://HOST/admin/`. Przed udostępnieniem zaloguj się zwykłym kontem z aplikacji, załóż drugie konto i sprawdź synchronizację oraz dostarczenie poczty na uprawnione skrzynki.

### Cofnięcie kodu po zakończonej aktualizacji

Zachowaj zweryfikowany pakiet poprzedniego wydania. Przećwicz cofnięcie w izolowanym projekcie na zachowanych wolumenach z syntetycznym wpisem utworzonym po aktualizacji. Poprzednik musi obsługiwać bieżącą rewizję PostgreSQL, dane zapisane przez nowy kod, katalog oraz bieżący stan realmu i ewidencji usunięć. Samo porównanie rewizji schematu nie ocenia zgodności danych i Keycloak. Jeżeli występuje niezgodność, wybierz poprawkę do przodu albo procedurę odtworzenia z rozliczeniem nowszych zapisów oraz usunięć. Na aktywnych danych nie uruchamiaj `alembic downgrade`.

Na hoście porównaj numer bieżącego schematu z wymaganiem obrazu poprzednika. Wykonaj polecenia z katalogu poprzedniego pakietu po weryfikacji jego pochodzenia i sum. Zmienna `previous_sha` to jego pełny SHA, a `public_host` to bieżąca, stała nazwa.

```bash
source infra/deploy/state.sh
configure_state "$HOME/calorie/state/runtime.env" "$public_host" calorie-public
test ! -e "$state/deploying-revision" && test ! -e "$state/recovery-pending"
use_bundle "$previous_sha"
load_images
actual="$("${compose[@]}" exec -T postgres psql -X -v ON_ERROR_STOP=1 -At -U postgres \
  -d calorie_app -c 'SELECT version_num FROM app.alembic_version')"
expected="$(docker run --rm --network none --entrypoint python "calorie-backend:$previous_sha" \
  -c 'from calorie_app.health import EXPECTED_REVISION; print(EXPECTED_REVISION)')"
test -n "$expected" && test "$actual" = "$expected"
```

Po potwierdzeniu zgodności wykonaj kopię aktywnego wydania. Użyj promocji zachowanego pakietu lub uruchom jego `deploy.sh` z dotychczasowym `runtime.env`, nazwą i `previous_sha`. Ten przebieg wykonuje zwykłe wdrożenie poprzedniego kodu na istniejącym PostgreSQL i wolumenach. Zachowuje wpisy utworzone po aktualizacji. Po ponownym otwarciu sprawdź readiness, issuer, odczyt konkretnego wpisu utworzonego w nowym wydaniu i synchronizację kolejnego zapisu. Niedokończona aktualizacja lub aktywny znacznik odzyskiwania wymagają rozliczenia przed użyciem tej procedury.

W próbie z 9 grudnia 2026 r. izolowany Compose uruchomił kolejno backend `da9052e`, `b8f0904` i ponownie `da9052e`. Po aktualizacji wstawiono testowy posiłek i jego pozycję do dziennika. Po cofnięciu gotowość API, rewizja `0028_nemesis_activation`, instancja PostgreSQL, epoka synchronizacji oraz identyfikator i treść posiłku zgadzały się z pomiarami sprzed cofnięcia. Próba dotyczyła backendu na tej samej bazie. Odtworzenie Keycloak i wolumenów obejmuje osobna próba kopii.

## 4. Kopia i odtworzenie

Z katalogu wdrożonego pakietu ARM64 uruchom kopię przy oknie serwisowym. Operacja na krótko zatrzyma zapis aplikacji i Keycloak. Użyj tej samej konfiguracji oraz SHA, które zapisano po udanym wdrożeniu.

```bash
bash infra/deploy/backup.sh "$HOME/calorie/state/runtime.env" "$public_host" "$revision" "$HOME/calorie/state/backups"
```

Katalog kopii zawiera dumpy `calorie_app` i `keycloak`, role PostgreSQL, archiwa katalogu i zdjęć, sumy kontrolne, SHA wydania, nazwę DNS i czas rozpoczęcia kopii w UTC. Zawiera prywatne dane i hashe haseł PostgreSQL. Użyj dedykowanego repozytorium Restic poza VM z osobnymi poświadczeniami, np. zasobnika S3 z wersjonowaniem i osobnym uprawnieniem do trwałego usuwania wersji obiektów. Z konta operatora zainicjuj nowe repozytorium raz poleceniem `restic init`. Host potrzebuje uprawnień do normalnego zapisu, odczytu, obsługi blokad i zamiany tagu ukończonej kopii. Zachowaj odpowiadający pakiet ARM64, hasło Restic i zabezpieczony `runtime.env` z dnia kopii w kontrolowanym miejscu dostępnym podczas awarii VM. [Przygotowanie repozytorium Restic](https://restic.readthedocs.io/en/stable/030_preparing_a_new_repo.html)

W oknie kopii wstrzymaj operacje usuwania kont prowadzone przez operatora. Jeżeli skonfigurowano odbiornik dziennika usunięć, kopia wymaga ACK obejmującego dokładny stan strumienia. Niedostarczone wpisy trzeba wysłać przed ponowieniem. Kopia zawiera oznaczenie `LEDGER_COVERAGE`. Stan `unconfigured` pozostaje dopuszczalny w próbie syntetycznej. Przed przyjęciem rzeczywistych kont potwierdź konfigurację odbiornika i pierwsze ACK poza VM.

```bash
release="$(cat "$HOME/calorie/state/current-release-directory")"
revision="$(cat "$release/REVISION")"
bash "$release/infra/deploy/backup.sh" "$HOME/calorie/state/runtime.env" "$public_host" "$revision" "$HOME/calorie/state/backups" --offsite
bash "$release/infra/deploy/offsite.sh" status "$public_host" 24
bash "$release/infra/deploy/offsite.sh" plan-retention "$public_host"
```

Po zapisaniu kopii lokalnej upload rozpoczyna się po wznowieniu usług. Zachowaj zwracany identyfikator snapshotu i SHA-256 manifestu. Znacznik czasu nowych snapshotów pochodzi z `BACKUP_AT`, więc ponowny upload starej kopii nie poprawia świeżości. Snapshoty oznaczone `calorie-upload-pending` wymagają rozliczenia nieukończonego uploadu i pozostają poza zwykłym sprawdzaniem świeżości oraz retencją. Osobno sprawdzaj je przez `restic snapshots --host "$public_host" --tag calorie-upload-pending`. Po udokumentowaniu udanego ponowienia operator może usunąć wskazany niepełny snapshot. Retencja utrzymuje 7 dziennych, 4 tygodniowe i 3 miesięczne snapshoty. Po sprawdzeniu planu i okresu odtwarzania kont uruchom `apply-retention` z chronionej stacji operatora. [Retencja Restic](https://restic.readthedocs.io/en/stable/060_forget.html)

### Harmonogram i alerty

1. Na niezależnym monitorze, np. Healthchecks, skonfiguruj dwa osobne URL-e z powiadomieniami do dyżurnego. Pierwszy używa tej samej reguły co cron hosta, `10 2,14 * * *` w UTC, z zapasem na rzeczywisty czas uploadu. Dla docelowego RPO 24 godziny zaplanowano dwa okna oddalone o 12 godzin. Monitor harmonogramu zgłasza już pominięcie jednego okna, a godzinowy test świeżości wykrywa ostatnią potwierdzoną kopię starszą niż 24 godziny. Drugi URL oczekuje testu o minucie 35 każdej godziny z zapasem na chwilowy błąd sieci lub blokadę magazynu. URL-e są prywatne. Sufiks `/fail` zgłasza błąd od razu. Brak wiadomości wykrywa także wyłączenie hosta lub crona. [Konfiguracja Healthchecks](https://healthchecks.io/docs/)
2. Jako użytkownik wdrożeniowy `ubuntu` uruchom poniższe polecenia z katalogu zweryfikowanego wydania. Użyj trybu UTC na gospodarzu i w monitorze. `backup.env` to prywatny plik Bash z poświadczeniami magazynu, publiczną nazwą hosta, ścieżką prywatnego hasła Restic i oboma URL-ami. Przed pierwszą próbą skonfiguruj odbiornik ewidencji i uzyskaj ACK, ponieważ zadanie harmonogramu go wymaga.

   ```bash
   install -d -m 700 "$HOME/calorie/ops"
   install -m 700 infra/deploy/backup-job.sh "$HOME/calorie/ops/"
   test -e "$HOME/calorie/state/backup.env" ||
     install -m 600 infra/deploy/backup.env.example "$HOME/calorie/state/backup.env"
   ```

3. Uzupełnij `backup.env` i wykonaj ręcznie oba zadania. Potwierdź komunikaty o sukcesie w monitorze. Sprawdź również powiadomienie o błędzie na testowym kanale i próbę pominiętego przebiegu. Następnie scal `backup.crontab.example` z crontabem użytkownika przez `crontab -e`, sprawdź `crontab -l` i dziennik po pierwszym zaplanowanym przebiegu.

   ```bash
   bash "$HOME/calorie/ops/backup-job.sh" backup "$HOME/calorie/state/backup.env"
   bash "$HOME/calorie/ops/backup-job.sh" check "$HOME/calorie/state/backup.env"
   journalctl -t calorie-backup -t calorie-backup-check
   ```

Zadanie odczytuje aktywne wydanie z `state/current-release-directory` i `state/current-revision`. Kontrola zwraca błąd przy braku kopii młodszej niż 24 godziny, utracie dostępu do magazynu lub małej ilości miejsca na dysku. Bieżące wydania sprawdzają także lokalne sygnały SMTP oraz kolejki AI. Opcjonalny `BREVO_MONITOR_KEY_FILE` wskazuje prywatny plik klucza do kontroli agregatów dostawcy. Wątpliwe wyniki porównaj z dziennikiem hosta. Po udanym uploadzie zadanie usuwa własną lokalną kopię. Kopie z przerwanych uploadów pozostają w `state/scheduled-backups`. Zachowaj je do ponownego uploadu, a zwolnione miejsce potwierdź po otrzymaniu pokwitowania. Kopie sprzed aktualizacji z `state/backups` obsługuj osobno. Po aktualizacji narzędzia harmonogramu zainstaluj ponownie `backup-job.sh` ze zweryfikowanego pakietu. [Konfiguracja monitoringu](monitoring.md)

Jeśli włączysz worker zdjęć, podłącz lokalny test kolejki także do osobnego, minutowego alertu. Godzinowy test kopii jest zbyt rzadki dla dwuminutowego progu oczekiwania zadania. [Progi kolejki i alerty](monitoring.md#alert)

Monitor z oddzielnego hosta podany jako `python3 infra/deploy/monitor.py --public-host HOST` sprawdza health, dokładny issuer i ważność certyfikatu. Zgłasza błąd na 14 dni przed upływem ważności. Lokalna kontrola dysku ma próg 5 GiB wolnego miejsca. Próby odbioru kodów rejestracji, resetu hasła i synchronizacji wykonuj po wdrożeniu i po zmianach SMTP. Uwzględnij publiczne endpointy `/api/v1/privacy` i `/api/v1/account-deletion` w odbiorze przed podaniem ich w Play Console.

Po uruchomieniu docelowego hosta ustaw repozytoryjną zmienną Actions `CALORIE_PUBLIC_HOST` na samą publiczną nazwę DNS. Workflow `Public service health` na domyślnej gałęzi wykonuje próbę z infrastruktury GitHub co godzinę i na żądanie. Błąd HTTPS, certyfikatu, readiness lub issuera kończy job błędem. Operator włącza powiadomienia o nieudanych przebiegach Actions w ustawieniach GitHub i sprawdza ich dostarczenie po wdrożeniu. Kontrolę miejsca i świeżości prywatnej kopii wykonuje oddzielnie na hoście mającym dostęp do magazynu.

Do próby wybierz oddzielny projekt `calorie-rehearsal-NAZWA`. Na nowym hoście do rzeczywistego odtworzenia wybierz pusty `calorie-public` i pozostaw ingress zamknięty. Użyj `runtime.env` z poświadczeniami zgodnymi z kopią, właściwego wydania i tej samej nazwy DNS. Skrypt odrzuci istniejące kontenery lub wolumeny docelowe.

```bash
bash infra/deploy/offsite.sh download "$public_host" "$revision" "$snapshot_id" "$backup"
bash infra/deploy/restore.sh "$HOME/calorie/state/runtime.env" "$public_host" "$revision" "$backup" calorie-rehearsal-proba
```

Odtworzenie zmienia epokę synchronizacji, usuwa poprzednie sesje synchronizacji i zamyka wykonanie AI oraz Nemesis. Próba CI uruchamia odtworzoną instancję z testowymi danymi i weryfikuje obie bazy, pliki, HTTPS oraz klucze OIDC. Publiczne odtworzenie tworzy znacznik `state/recovery-pending`, który blokuje start aplikacji i Keycloak przez `deploy.sh`.

### Ochrona usuniętych kont po odtworzeniu

Uruchom [odbiornik ewidencji usunięć](ledger-host.md) i utrzymuj go wraz z podpisanymi potwierdzeniami poza VM, przez co najmniej cały okres retencji kopii. Po awarii najpierw odetnij usługi i poświadczenia poprzedniej instancji. Przed przekierowaniem ruchu rozlicz pełny, podpisany odcinek dziennika od punktu kopii do potwierdzonego odcięcia, również jeśli nie zawiera usunięć. Procedura wznowienia z oczyszczonej kopii dokładnie w cutoffie używa `ledger_cutover` i osobnego odbiornika następcy. [Procedura przełączenia dziennika](../integration/ledger/README.md#wznowienie-z-oczyszczonej-kopii-dokładnie-w-cutoffie)

Dla starszej kopii odczytaj punkt kopii poleceniem `backup-point` z odtworzonej bazy. Polecenie `replay` weryfikuje ACK kopii, dowód odcięcia, zakres dziennika oraz powiązanie ze strumieniem. Uruchom je na roli migratora z prywatną konfiguracją `LEDGER_RESTORE_DATABASE_URL`. Ten wariant pozostawia odtworzenie zamknięte.

```bash
python -m calorie_app.modules.identity.ledger_restore backup-point \
  --trust "$trust" > "$backup_ack"
python -m calorie_app.modules.identity.ledger_restore replay \
  --trust "$trust" --backup-point "$backup_ack" --cutoff "$cutoff" \
  --fence-pin "$fence" --envelopes "$envelopes"
```

Wynik replay ma `source_frozen=true` i zapisuje potwierdzenie w `app.deletion_ledger_restore_receipts`. Zachowaj potwierdzenia zewnętrzne i wersję kopii w dowodach operatora. Przed otwarciem ruchu procedura z oczyszczonej kopii wymaga podpisanego przełączenia, odnowienia sesji i synchronizacji konta kontrolnego oraz potwierdzenia zachowania dokładnego issuera. Przy pierwszym wdrożeniu po przywróceniu pozostaw AI wyłączone do czasu rozliczenia kolejki i okien kosztowych.

## 5. Worker zdjęć OpenAI

W podstawowym bezpłatnym wdrożeniu `AI_OPENAI_LIVE_ENABLED=false`, a worker nie startuje. Wdrożenie z działającą analizą zdjęć OpenAI wymaga świadomej zgody na płatne wywołania, oddzielnego klucza OpenAI i konta workera. Po ich zatwierdzeniu ustaw w `runtime.env` `AI_PROJECT_ID`, `AI_ENVIRONMENT_ID`, `AI_OPENAI_LIVE_ENABLED=true`, `OPENAI_API_KEY` oraz losowe szesnastkowe `AI_WORKER_PASSWORD`. Domyślny model zdjęć to `gpt-5.4-mini-2026-03-17`. Ustaw `AI_PHOTO_OPENAI_MODEL=gpt-5.4-2026-03-05`, aby użyć pełnego GPT-5.4 dla zdjęć. W poniższych poleceniach użyj hosta i SHA wdrożonego wydania.

```bash
export PUBLIC_HOST="$public_host" CALORIE_RELEASE="$revision"
source infra/deploy/state.sh
use_bundle "$revision"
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
