# Niezależny odbiornik ewidencji usunięć

Wybierz osobny host ARM64 z Dockerem, odrębnymi poświadczeniami i trwałym dyskiem. Zachowaj ten sam host i strumień przy zmianie serwera aplikacji z OCI na Hetzner. Preferuj odrębnego dostawcę lub domenę dostępności. Wariant w jednej dzierżawie OCI nadal dzieli z aplikacją ryzyko regionalne i ryzyko utraty dostępu do konta.

## Utworzenie małego hosta

- **OCI.** W konsoli wybierz region domowy, **Compute → Instances → Create instance** i nazwę `racje-ledger`. Użyj Ubuntu 24.04 ARM64, `VM.Standard.A1.Flex`, 1 OCPU, 2 GB RAM, 50 GB dysku startowego i osobnego klucza publicznego operatora. Jeśli obie VM działają w jednej puli, wybierz przed provisioningiem aplikacji `app_ocpus=1`. Zestaw 1 OCPU / 8 GB dla aplikacji i 1 OCPU / 2 GB dla odbiornika mieści się w udokumentowanej puli 2 OCPU / 12 GB A1 przy pustej dzierżawie. Aplikacja z domyślnymi 2 OCPU wykorzystuje całą pulę OCPU. Wybierz inny AD, jeśli dostępny. Użyj dedykowanej podsieci lub dedykowanej grupy NSG z jawnie sprawdzonymi regułami Security List. Podsieć z publicznym IPv4 wymaga trasy do Internet Gateway. [Pula OCI Always Free](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm)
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

Na niezależnym hoście rozpakuj i zweryfikuj pakiet ARM64 o wybranym SHA. Przygotuj z tym samym wydaniem obraz odbiornika. Wykonaj polecenia z katalogu zweryfikowanego pakietu.

```bash
source infra/deploy/state.sh
use_bundle "$(cat REVISION)"
load_images
receiver="calorie-ledger:$CALORIE_RELEASE"
docker build --build-arg "BACKEND_IMAGE=calorie-backend:$CALORIE_RELEASE" \
  -f infra/integration/ledger/Dockerfile -t "$receiver" infra/integration
sudo install -d -o 10001 -g 10001 -m 700 /srv/calorie-ledger/data /srv/calorie-ledger/settings
```

W `/srv/calorie-ledger/settings/settings.json` zapisz przypięty obiekt `identity` i pola `bind` (`0.0.0.0` wewnątrz kontenera), `port` (`18445`), `database` (`/var/lib/ledger/ledger.sqlite`), `source_key_file`, `ack_key_file`, `bearer_file`, `tls_cert` oraz `tls_key`. Wskaż ścieżki tych pięciu plików pod `/run/ledger/` i umieść je w katalogu settings. Pliki settings i kluczy mają właściciela 10001 oraz tryb 600. Certyfikat musi pasować do nazwy odbiornika. Przypnij jego CA po stronie eksportera.

```bash
mounts=(--mount type=bind,src=/srv/calorie-ledger/settings,dst=/run/ledger,readonly
        --mount type=bind,src=/srv/calorie-ledger/data,dst=/var/lib/ledger)
# Inicjalizacja wykonywana jeden raz przy świadomym uruchomieniu nowego strumienia.
docker run --rm "${mounts[@]}" "$receiver" /app/.venv/bin/python -I \
  /opt/ledger/ledger_receiver.py init --settings /run/ledger/settings.json
read -rp 'Lokalny IPv4 interfejsu odbiornika: ' receiver_ipv4
docker run -d --name calorie-ledger --restart unless-stopped "${mounts[@]}" \
  --publish "$receiver_ipv4:18445:18445" "$receiver"
```

W OCI lokalny IPv4 to adres VNIC widziany przez system, także gdy DNS odbiornika wskazuje publiczny adres mapowany przez OCI. Uruchom wyłącznie kontener odbiornika. Ustaw na źródle `LEDGER_RECEIVER_URL=https://NAZWA:18445/v1/batches` i zakończ inicjalizację eksportera według instrukcji. Potwierdź uwierzytelniony ACK od odbiornika i `acknowledged` w `LEDGER_COVERAGE` pierwszej kopii. W próbie syntetycznej wykonaj zweryfikowane usunięcie aż do `ledger_complete=true` i upewnij się, że odbiornik na osobnym hoście przyjął końcowe potwierdzenie.

Używaj SQLite backup API (np. polecenia `.backup` klienta SQLite) do spójnej kopii magazynu razem z aktywnym WAL. Zdeponuj kopię, tożsamość strumienia, potwierdzenia i chronione klucze w magazynie odzyskiwanym niezależnie od kopii aplikacji. Zweryfikuj okresowo otwarcie SQLite w odseparowanym celu i podpisy wyeksportowanych kopert. Jeśli magazynu brakuje po restarcie, użyj odzyskania wcześniej utrwalonego magazynu i potwierdź jego pozycję z eksporterem przed wznowieniem usuwania.
