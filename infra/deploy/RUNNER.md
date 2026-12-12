# Wdrożenie z GitHub Actions po wyłączeniu laptopa

Workflow `Deploy verified public backend` działa na runnerze GitHub. Serwer przyjmuje połączenie WireGuard na UDP 51820 pod stałą domeną. W tunelu runner łączy się przez SSH z użytkownikiem `ubuntu` pod adresem `10.77.0.1`. Zwykła aplikacja korzysta z publicznego HTTPS na 443. Tunnel służy wyłącznie do obsługi wdrożeń.

## Podłączenie w sesji właściciela

1. Przygotuj VM Linux ARM64, Docker Engine i plugin Docker Compose według [instrukcji serwera](README.md). Ustaw rekord A stabilnej domeny bezpośrednio na publiczny adres hosta. Dopuść UDP 51820 w regułach dostawcy. Zachowaj administracyjny SSH z uzgodnionego adresu operatora. Sprawdź, czy prywatna podsieć `10.77.0.0/30` jest wolna na VM. Użytkownik `ubuntu` musi mieć działający dostęp do Docker Engine oraz własny, niepusty plik `~/calorie/state/runtime.env` z prawami 600.
2. Na zaufanym stanowisku Linux z `wg`, OpenSSH i GitHub CLI wygeneruj **dwie odrębne pary kluczy** w prywatnym katalogu. Zastąp `$repository` nazwą docelowego repozytorium i uwierzytelnij CLI na koncie uprawnionym do ustawiania sekretów środowiska. Pusty passphrase umożliwia nieinteraktywny SSH. Pliki prywatne trafią do chronionego magazynu.

   ```bash
   umask 077
   keydir="$(mktemp -d)"
   wg genkey > "$keydir/runner.key"
   wg pubkey < "$keydir/runner.key" > "$keydir/runner.pub"
   ssh-keygen -q -t ed25519 -N '' -C calorie-deploy -f "$keydir/deploy"
   ```

3. Na VM przekaż wyłącznie oba pliki publiczne i skrypt `runner-tunnel.sh` z wybranego SHA. Pracując z konsoli zaufanej przez właściciela, jako `ubuntu`, ustaw uprawnienia. Skrypt wypisze klucz publiczny serwera WireGuard i przypięty klucz hosta SSH. Ponowne wywołanie z tym samym peerem zachowuje tożsamość serwera. Opcja SSH `restrict` wyłącza przekierowania i PTY, a adres źródłowy wiąże ten klucz z runnerem.

   ```bash
   sudo apt-get install -y wireguard-tools
   install -d -m 700 ~/.ssh
   touch ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys
   entry="from=\"10.77.0.2\",restrict $(cat deploy.pub)"
   grep -Fqx -- "$entry" ~/.ssh/authorized_keys || printf '%s\n' "$entry" >> ~/.ssh/authorized_keys
   sudo bash runner-tunnel.sh "$(cat runner.pub)"
   ```

4. W GitHub skonfiguruj środowisko `production-backend`. Ogranicz deployment do chronionej gałęzi domyślnej i prawo uruchamiania do zaufanych operatorów. Ustaw repozytoryjną zmienną `CALORIE_PUBLIC_HOST` (sama domena), używaną też przez zewnętrzny workflow kontroli zdrowia. W środowisku ustaw `CALORIE_SERVER_WG_PUBKEY` i `CALORIE_DEPLOY_KNOWN_HOSTS` (wartości z konsoli VM). Na zaufanym stanowisku wprowadź klucze poniższymi poleceniami.

   ```bash
   gh secret set CALORIE_RUNNER_WG_KEY --repo "$repository" --env production-backend < "$keydir/runner.key"
   gh secret set CALORIE_DEPLOY_SSH_KEY --repo "$repository" --env production-backend < "$keydir/deploy"
   ```

   Zabezpiecz kopie zgodnie z uzgodnioną procedurą i usuń robocze pliki prywatne po sprawdzeniu dostępu. Runner z dostępem do Docker Engine ma kontrolę administracyjną nad VM. Jeżeli konto GitHub nie zapewnia kontroli dostępu wymaganej dla sekretów, użyj zaufanego drugiego stanowiska i `promote.py` według instrukcji serwera. Sprawdź ten dostęp jeszcze podczas sesji właściciela.

## Odbiór i kolejne wydania

1. Po wprowadzeniu zrecenzowanego workflow na gałąź domyślną uruchom go z tej gałęzi w trybie `probe`. Sprawdza tunel, przypięty klucz SSH, system serwera, Docker Compose i plik konfiguracji. Operator zachowuje identyfikator przebiegu.
2. Poczekaj na udany `Verify Android and ARM64 backend` uruchomiony przez push lub workflow_dispatch na tym samym SHA z tej samej gałęzi. Uruchom `deploy`, podając numeryczne ID tego przebiegu. Zmiana SHA gałęzi wymaga nowej weryfikacji. Promocja pobierze archiwum, sprawdzi sumy oraz otworzy bramę po kontroli publicznego HTTPS. Zapisz SHA, identyfikatory obu przebiegów, wynik health i issuer.
3. Przeprowadź próbę na Motoroli przez LTE i niezależnym stanowisku zgodnie z protokołem odbioru. Sam zielony job wdrożeniowy potwierdza tylko zakres sprawdzeń tego joba.
4. Przy rotacji zarejestruj nowy klucz SSH, podmień uprawnienia w Actions i powtórz `probe` przed usunięciem starego wpisu z `authorized_keys`. Dla WireGuard uruchom instalator z nowym publicznym peerem i podmień sekret runnera. Przy wycofaniu dostępu usuń wpis SSH, sekrety i peer. Zachowaj osobne działające wejście właściciela.
