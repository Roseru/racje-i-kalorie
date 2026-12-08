# Serwer demonstracyjny na Oracle Always Free

Ten katalog tworzy jedną maszynę Ubuntu 24.04 ARM64 z Dockerem w regionie domowym konta. Maszyna ma 2 OCPU, 8 GB RAM i dysk startowy 50 GB. Do Internetu są otwarte porty TCP 80 i 443. SSH przyjmuje ruch tylko z adresu operatora. Baza danych aplikacji będzie działać na dysku tej maszyny.

## Pierwsze uruchomienie

1. Zaloguj się do OCI Free Tier i wybierz **home region**. Sprawdź dostępny limit Always Free dla kształtu `VM.Standard.A1.Flex` i wolumenów w całym koncie. Szablon zakłada wolne 2 OCPU, 8 GB pamięci i 50 GB dysku. W przypadku braku pojemności spróbuj innej domeny dostępności w tym samym regionie lub ponów później. [Limity Oracle](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm)
2. Przygotuj klucz SSH. Na Windows możesz użyć `ssh-keygen -t ed25519 -f "$env:USERPROFILE/.ssh/racje-oci"`. Do Resource Managera wklej tylko zawartość pliku z rozszerzeniem `.pub`.
3. Z katalogu głównego repozytorium utwórz archiwum z konfiguracją i przypiętą wersją providera, bez nadrzędnego folderu.

   ```powershell
   Compress-Archive -LiteralPath infra/oci/main.tf,infra/oci/cloud-init.yaml,infra/oci/.terraform.lock.hcl -DestinationPath "$env:TEMP/racje-oci.zip" -Force
   ```

4. W **Resource Manager → Stacks → Create stack** wczytaj ZIP i wskaż Terraform w wersji co najmniej 1.5. Podaj identyfikator regionu domowego, OCID compartmentu, publiczny klucz SSH i adres IPv4 swojego łącza z końcówką `/32`. Opcjonalne pole domeny dostępności przydaje się przy braku pojemności w pierwszej domenie.
5. Uruchom **Plan**. Przed **Apply** sprawdź typ maszyny, rozmiar dysku i dostępność bezpłatnej puli. Po udanym Apply odczytaj wartości `public_ipv4` i `demo_hostname` z wyników zadania. Nazwa demonstracyjna korzysta z publicznego DNS sslip.io i wskazuje przydzielony adres IP. [Zasada działania DNS](https://sslip.io/)
6. Połącz się przez `ssh -i "$env:USERPROFILE/.ssh/racje-oci" ubuntu@ADRES_IP` i poczekaj na `cloud-init status --wait`. Otwórz nową sesję SSH, aby system uwzględnił grupę `docker` konta wdrożeniowego `ubuntu`. Sprawdź `docker info` oraz `docker compose version` z tego konta. Wdróż wydanie według instrukcji z katalogu [infra/deploy](../deploy/). Na nowej maszynie trzeba skonfigurować również dostarczanie poczty dla rejestracji. Jeśli zmieni się publiczny adres operatora, zmień zmienną `operator_ipv4_cidr` i ponownie uruchom Plan i Apply.

Koszt działania modelu OpenAI jest rozliczany osobno od hostingu. Pierwszą próbę działania serwera i zwykłego konta można wykonać z wyłączonymi płatnymi wywołaniami modelu.

Przed użyciem z Google Play utrwal własną nazwę DNS, która pozostanie issuerem po odtworzeniu na innym hoście. Szablon demonstracyjny przydziela adres publiczny związany z instancją. Dla docelowej maszyny zaplanuj przypisanie rezerwowanego IPv4 lub zmianę rekordu własnej domeny podczas odtworzenia. Przy wyborze Always Free uwzględnij dostępność A1 w regionie oraz możliwość odzyskania nieaktywnej maszyny przez OCI. Właściciel określa dopuszczalny koszt hostingu i alternatywę na wypadek braku pojemności. [OCI Public IP Addresses](https://docs.oracle.com/en-us/iaas/Content/Network/Tasks/managingpublicIPs.htm), [Always Free Resources](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm)

Po starcie sprawdź Compose co najmniej 2.24.4, wychodzące połączenie do wybranego SMTP, dostarczenie wiadomości ze zweryfikowanego nadawcy i możliwość zdeponowania prywatnej kopii poza VM. Ustal odbiorcę alertów o dostępności HTTPS, gotowości API i aktualności kopii. [Wdrożenie i odtworzenie](../deploy/)
