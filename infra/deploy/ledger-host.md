# Niezależny odbiornik ewidencji usunięć

Wybierz osobny host z Dockerem, odrębnymi poświadczeniami i trwałym dyskiem. Zachowaj ten sam host i strumień przy zmianie serwera aplikacji z OCI na Hetzner. Preferuj odrębnego dostawcę lub domenę dostępności. Wariant w jednej dzierżawie OCI nadal dzieli z aplikacją ryzyko regionalne i ryzyko utraty dostępu do konta.

## Utworzenie małego hosta

- **OCI Always Free.** W regionie domowym wybierz **Compute → Instances → Create instance**, `VM.Standard.E2.1.Micro`, Ubuntu 24.04 AMD64 z oznaczeniem Always Free, 50 GB dysku i odrębny klucz operatora. Ten kształt zapewnia 1 GB RAM i bazowo 1/8 OCPU AMD. Korzysta z osobnego przydziału względem A1 aplikacji. Sprawdź dostępność kształtu w jego AD, wolny slot E2 i wspólną pulę dysku. Użyj dedykowanej podsieci lub dedykowanej NSG ze sprawdzonymi regułami Security List. Podsieć z publicznym IPv4 wymaga trasy do Internet Gateway. [Pula OCI Always Free](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm)
- **OCI ARM64.** Jeżeli E2 jest niedostępne, a obie maszyny mają zmieścić się w jednej puli A1, wybierz przed provisioningiem aplikacji `app_ocpus=1`. Dla odbiornika wybierz `VM.Standard.A1.Flex`, Ubuntu 24.04 ARM64, 1 OCPU, 2 GB RAM i 50 GB dysku. Razem z aplikacją 1 OCPU / 8 GB daje to 2 OCPU / 10 GB. Jeżeli aplikacja potrzebuje obu rdzeni A1, odbiornik wymaga innego hosta lub zatwierdzonego wydatku.
- **Hetzner.** W odrębnym projekcie utwórz serwer `racje-ledger` na `CAX11` (2 vCPU ARM64, 4 GB RAM, 40 GB dysku) z Ubuntu 24.04 i kluczem publicznym operatora. Dodaj Primary IPv4, jeśli korzystasz z połączenia publicznego między dostawcami. Przypnij Firewall przy tworzeniu. Sprawdź cenę instancji, IPv4, ewentualnej kopii dysku i podatku w konsoli przed zatwierdzeniem. [Serwery Hetzner Cloud](https://docs.hetzner.com/cloud/servers/overview/)

W zaporze dostawcy dopuść przychodzące TCP 22 z IPv4 operatora `/32` i TCP 18445 z faktycznego adresu wyjściowego eksportera `/32`. Przy połączeniu prywatnym użyj prywatnych adresów i zapewnij trasę w obu kierunkach. Przy failoverze najpierw potwierdź i dopuść adres eksportera następcy, następnie usuń dostęp starego źródła zgodnie z procedurą odcięcia. Odbiornik używa odrębnej nazwy TLS z kontrolowanej strefy. Wygeneruj certyfikat w zaufanym CA operatora lub użyj publicznego certyfikatu z walidacją DNS. Do TLS wystarczy TCP 18445. Zweryfikuj klucz SSH hosta w konsoli i zainstaluj tylko Docker oraz narzędzia odbiornika.

```bash
sudo apt-get update
sudo apt-get install -y docker.io unzip sqlite3
sudo systemctl enable --now docker
uname -m
sudo docker info --format '{{.OSType}}/{{.Architecture}}'
```

W OCI pracuje konto `ubuntu`, a w Hetzner użyj własnego konta operatora z dostępem `sudo`. Poniższe polecenia Docker wykonaj w sesji administratora Dockera. Na źródle przygotuj role operatora i eksportera, skonfiguruj tożsamość z dokładnym issuerem oraz odbiornikiem UUID i zachowaj pin według [instrukcji inicjalizacji](../integration/ledger/README.md#inicjalizacja-środowiska).

## Uruchomienie odbiornika

Zbuduj dedykowaną paczkę na stanowisku z Dockerem i Git, z dokładnie tego samego pełnego SHA co wydanie aplikacji. Do E2 użyj `linux/amd64`, do A1 lub CAX użyj `linux/arm64`. Builder musi korzystać z lokalnego magazynu obrazów Docker. Możesz użyć stanowiska z natywną architekturą celu lub skonfigurowanym wsparciem drugiej architektury. Przekaż operatorowi SHA-256 manifestu z zaufanego kanału wraz z pełnym SHA wydania aplikacji.

```bash
# Z checkoutu Git, na stanowisku budującym, dla OCI E2.
bash infra/deploy/build-ledger-image.sh linux/amd64 "$revision" "$new_output_directory"
sha256sum "$new_output_directory/SHA256SUMS"
```

W katalogu przekazanej paczki na hoście odbiornika wykonaj poniższe polecenia w powłoce Bash z `set -e`, po ustawieniu `revision` i zaufanej sumy `manifest_sha256`. Plik `IMAGE_ID` zawiera digest konfiguracji obrazu Dockera, a etykieta OCI w tej konfiguracji wiąże obraz z rewizją Git.

```bash
set -e
printf '%s  SHA256SUMS\n' "$manifest_sha256" | sha256sum --check
sha256sum --check SHA256SUMS
test "$(cat REVISION)" = "$revision"
case "$(uname -m)" in
  x86_64) platform=linux/amd64 ;;
  aarch64) platform=linux/arm64 ;;
  *) exit 1 ;;
esac
test "$(cat PLATFORM)" = "$platform"
receiver="calorie-ledger:$revision-${platform##*/}"
docker load --input ledger.tar.gz
test "$(docker image inspect -f '{{.Id}}' "$receiver")" = "$(cat IMAGE_ID)"
test "$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "$receiver")" = "$platform"
test "$(docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$receiver")" = "$revision"
sudo install -d -o 10001 -g 10001 -m 700 /srv/calorie-ledger/data /srv/calorie-ledger/settings
```

W `/srv/calorie-ledger/settings/settings.json` zapisz pełny obiekt `identity` zwrócony przez `configure_deletion_ledger.py`, łącznie z dokładnym `issuer`. Ustaw `bind` (`0.0.0.0` wewnątrz kontenera), `port` (`18445`), `database` (`/var/lib/ledger/ledger.sqlite`), `source_key_file`, `ack_key_file`, `bearer_file`, `tls_cert` oraz `tls_key`. Wskaż ścieżki tych pięciu plików pod `/run/ledger/` i umieść je w katalogu settings. Pliki settings i kluczy mają właściciela 10001 oraz tryb 600. Certyfikat musi pasować do nazwy odbiornika. Przypnij jego CA po stronie eksportera.

```bash
mounts=(--mount type=bind,src=/srv/calorie-ledger/settings,dst=/run/ledger,readonly
        --mount type=bind,src=/srv/calorie-ledger/data,dst=/var/lib/ledger)
# Inicjalizacja wykonywana jeden raz przy świadomym uruchomieniu nowego strumienia.
docker run --rm "${mounts[@]}" "$receiver" /app/.venv/bin/python -I \
  /opt/ledger/ledger_receiver.py init --settings /run/ledger/settings.json
read -rp 'Lokalny IPv4 interfejsu odbiornika: ' receiver_ipv4
docker run -d --name calorie-ledger --restart unless-stopped --memory 512m --memory-swap 512m "${mounts[@]}" \
  --publish "$receiver_ipv4:18445:18445" "$receiver"
```

W OCI lokalny IPv4 to adres VNIC widziany przez system, także gdy DNS odbiornika wskazuje publiczny adres mapowany przez OCI. Uruchom wyłącznie kontener odbiornika. Ustaw na źródle `LEDGER_RECEIVER_URL=https://NAZWA:18445/v1/batches` i zakończ inicjalizację eksportera według instrukcji. Potwierdź uwierzytelniony ACK od odbiornika i `acknowledged` w `LEDGER_COVERAGE` pierwszej kopii. W próbie syntetycznej wykonaj zweryfikowane usunięcie aż do `ledger_complete=true` i upewnij się, że odbiornik na osobnym hoście przyjął końcowe potwierdzenie.

Używaj SQLite backup API (np. polecenia `.backup` klienta SQLite) do spójnej kopii magazynu razem z aktywnym WAL. Zdeponuj kopię, tożsamość strumienia, potwierdzenia i chronione klucze w magazynie odzyskiwanym niezależnie od kopii aplikacji. Zweryfikuj okresowo otwarcie SQLite w odseparowanym celu i podpisy wyeksportowanych kopert. Jeśli magazynu brakuje po restarcie, użyj odzyskania wcześniej utrwalonego magazynu i potwierdź jego pozycję z eksporterem przed wznowieniem usuwania.

Przed dopuszczeniem źródła sprawdź na E2 wolną pamięć systemu, `docker stats --no-stream calorie-ledger`, brak restartów i OOM oraz czas potwierdzenia przy przewidywanym rozmiarze serii. Jeśli test na E2 nie przejdzie lub brakuje darmowej pojemności, wstrzymaj start publiczny do czasu wyboru sprawnego, niezależnego odbiornika w dostępnej puli lub zaakceptowania odpłatnego wariantu.

W próbie z 9 grudnia 2026 r. obraz AMD64 z rewizji `0db0b04` zweryfikował podpisaną kotwicę przez TLS i po restarcie zwrócił poprawny ACK dla ponowionego żądania. Kontener z limitem 512 MiB i 0,125 vCPU zużywał 35,78 MiB w pomiarze po próbie. Była to lokalna próba małej serii. Odbiór docelowej VM obejmuje obciążenie przewidywane dla usługi, niezależną kopię ewidencji oraz możliwość odtworzenia po odebraniu nieaktywnej instancji Always Free.
