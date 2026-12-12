# Serwer ARM64 w OCI Frankfurt

Stos tworzy w `eu-frankfurt-1` maszynę Ubuntu 24.04 ARM64 z Dockerem, domyślnie 2 OCPU, 8 GB RAM i dyskiem startowym 50 GB. Publiczny ruch trafia na TCP 80/443 i UDP 51820 dla uwierzytelnionego tunelu WireGuard runnera. Bezpośrednie SSH przez TCP 22 jest dostępne z adresu operatora. Baza działa na dysku maszyny.

## Pierwsze uruchomienie

1. Sprawdź, czy Frankfurt jest regionem domowym konta i czy w całym koncie jest wolny przydział Always Free dla kształtu `VM.Standard.A1.Flex` i wolumenów. Pierwszy wybór dla niezależnego odbiornika ewidencji to `VM.Standard.E2.1.Micro` z osobnego przydziału AMD64. Jeżeli odbiornik też ma działać w tej samej puli A1, ustaw `app_ocpus=1` przed utworzeniem stosu i sprawdź wydajność aplikacji pod przewidywanym obciążeniem. Przy braku pojemności wybierz inną domenę dostępności we Frankfurcie lub użyj zatwierdzonego wariantu zapasowego. [Limity Oracle](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm) · [Odbiornik ewidencji](../deploy/ledger-host.md) · [Hetzner ARM64](../deploy/hetzner.md)
2. Przygotuj klucz SSH. Na Windows możesz użyć `ssh-keygen -t ed25519 -f "$env:USERPROFILE/.ssh/racje-oci"`. Do Resource Managera wklej tylko zawartość pliku z rozszerzeniem `.pub`.
3. Z katalogu głównego repozytorium utwórz archiwum z konfiguracją i przypiętą wersją providera, bez nadrzędnego folderu.

   ```powershell
   Compress-Archive -LiteralPath infra/oci/main.tf,infra/oci/cloud-init.yaml,infra/oci/.terraform.lock.hcl -DestinationPath "$env:TEMP/racje-oci.zip" -Force
   ```

4. W **Resource Manager → Stacks → Create stack** wczytaj ZIP i wskaż Terraform w wersji co najmniej 1.5. Podaj `compartment_ocid`, `ssh_public_key`, `operator_ipv4_cidr` z końcówką `/32` i `public_host` z własnej strefy DNS. Opcjonalne `availability_domain` to pełna nazwa domeny dostępności wyświetlana przez OCI.
5. Uruchom **Plan**. Właściciel zatwierdza zasoby, przydział i ewentualny koszt przed **Apply**. Po zakończeniu odczytaj `public_ipv4` i ustaw w swojej strefie rekord A dla `public_host` wskazujący ten adres. Usuń przestarzałe A i AAAA. Sprawdź publiczne rozwiązywanie nazwy przed pierwszym wdrożeniem Caddy. Podczas zmiany hosta aktualizujesz rekord, a `public_host` i `oidc_issuer` zachowują tę samą wartość.
6. Zweryfikuj klucz hosta z konsoli OCI. Połącz się jako `ubuntu` z adresem IP i poczekaj na `cloud-init status --wait`. Otwórz nową sesję SSH, żeby uzyskać członkostwo w grupie `docker`. Sprawdź `uname -m`, `docker info`, `docker compose version`, `restic version`, `systemctl is-active cron` oraz `wg --version`. Wdróż i skonfiguruj SMTP, kopie oraz niezależny odbiornik według [instrukcji wydania](../deploy/README.md). Jeżeli adres operatora się zmieni, zaktualizuj `operator_ipv4_cidr` w stosie.

Koszt działania modelu OpenAI jest rozliczany osobno od hostingu. Pierwszą próbę działania serwera i zwykłego konta można wykonać z wyłączonymi płatnymi wywołaniami modelu.

Stos przydziela publiczny IPv4 związany z instancją. Zachowuj możliwość aktualizacji DNS na wypadek zmiany adresu. Uwzględnij możliwość odebrania nieaktywnej maszyny przez OCI. [Adresy publiczne OCI](https://docs.oracle.com/en-us/iaas/Content/Network/Tasks/managingpublicIPs.htm) · [Zasoby Always Free](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm)

Po starcie sprawdź Compose co najmniej 2.24.4, wychodzące połączenie do wybranego SMTP, dostarczenie wiadomości ze zweryfikowanego nadawcy i możliwość zdeponowania prywatnej kopii poza VM. Ustal odbiorcę alertów o dostępności HTTPS, gotowości API i aktualności kopii. [Wdrożenie i odtworzenie](../deploy/)
