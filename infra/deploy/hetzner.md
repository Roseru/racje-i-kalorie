# Zapasowy host ARM64 w Hetzner Cloud

1. Po zatwierdzeniu kosztu utwórz serwer z rodziny CAX w dostępnej lokalizacji UE. Wybierz Ubuntu 24.04 ARM64, minimum 4 vCPU, 8 GiB RAM i 80 GB dysku oraz Primary IPv4. Przy większym zestawie danych dobierz dysk do rozmiaru wolumenów, obrazów i kopii. Wskaż klucz publiczny operatora. Przypnij reguły Firewalla do hosta przed uruchomieniem. [Serwery Hetzner Cloud](https://docs.hetzner.com/cloud/servers/overview/)
2. Dla pracy publicznej dopuść przychodzące TCP 80/443 z Internetu, UDP 51820 dla WireGuard i TCP 22 wyłącznie z IPv4 operatora `/32`. W czasie odzyskiwania pozostaw TCP 80/443 i UDP 51820 zamknięte z Internetu. Pozostaw wychodzący HTTPS, DNS i STARTTLS na TCP 587. Hetzner domyślnie blokuje wychodzące TCP 25 i 465. [Polityka SMTP Hetzner](https://docs.hetzner.com/cloud/servers/faq/#why-can-i-not-send-any-mails-from-my-server)
3. Zweryfikuj klucz hosta w konsoli i na pierwszej sesji administratorskiej wykonaj poniższe polecenia. Otwórz drugą sesję SSH jako `ubuntu` i potwierdź dostęp przed zakończeniem pierwszej sesji.

   ```bash
   apt-get update
   apt-get install -y docker.io docker-compose-v2 unzip curl restic cron wireguard-tools
   id ubuntu >/dev/null 2>&1 || adduser --disabled-password --gecos "" ubuntu
   install -d -o ubuntu -g ubuntu -m 700 /home/ubuntu/.ssh
   install -o ubuntu -g ubuntu -m 600 /root/.ssh/authorized_keys /home/ubuntu/.ssh/authorized_keys
   usermod -aG docker ubuntu
   systemctl enable --now docker cron
   timedatectl set-timezone UTC
   ```

   W sesji `ubuntu` sprawdź `uname -m` (`aarch64`), `docker info`, `docker compose version` (minimum 2.24.4), `restic version`, `wg --version` i `systemctl is-active cron`.
4. Przy pierwszym starcie z pustym stanem ustaw rekord A stałego hosta na nowy IPv4, usuń nieaktualne AAAA, otwórz ingress i użyj [zwykłego wdrożenia ARM64](README.md#3-uruchom-https-oidc-i-bazę). W przypadku awarii użyj zabezpieczonego `runtime.env`, pasującego pakietu ARM64 i kopii z Restic. Użyj [procedury odtworzenia i ewidencji usunięć](README.md#4-kopia-i-odtworzenie) przy zamkniętym ingress. Zachowaj dokładną nazwę publiczną i issuer. Stary host musi zostać odcięty, a odtworzenie zatwierdzone według ścieżki odzyskiwania przed skierowaniem DNS i ruchu na nowy IPv4. Do prywatnej próby sprawdzającej użyj właściwego hosta TLS z lokalnym rozwiązywaniem DNS.
5. Po przełączeniu sprawdź publiczne HTTPS i discovery, logowanie z telefonu, rejestrację przez SMTP, zapis i synchronizację konta kontrolnego. Skonfiguruj nową parę WireGuard, przypnij właściwy klucz SSH runnera i przenieś harmonogram kopii z monitorem. Zaktualizuj źródłowy adres IP dopuszczony przez zaporę niezależnego odbiornika ewidencji usunięć. Potwierdź jego ACK i świeżą kopię na nowym hoście.
