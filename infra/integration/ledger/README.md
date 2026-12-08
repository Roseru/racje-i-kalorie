# Obsługa zweryfikowanego wniosku o usunięcie konta

## Inicjalizacja środowiska

1. Zainstaluj migracje do head bieżącego wydania backendu. Funkcje i ograniczenia operatora wymagają co najmniej `0026_ledger_review`. Na świeżej instalacji role grupowe tworzy `infra/local/init-db.sh`. W istniejącej bazie utwórz brakujące role przed migracją narzędziem niżej. Po migracji uruchom oba provisionery jeszcze raz, żeby potwierdzić efektywne ACL. Nie wykonuj plików SQL samodzielnie.
2. W środowisku Pythona backendu uruchom z katalogu repozytorium polecenia poniżej. Połączenie administracyjne ustal za pomocą prywatnych ustawień libpq `PG*` lub `PGSERVICE`. Przekaż osobne loginy i hasła przez `DELETION_OPERATOR_LOGIN`, `DELETION_OPERATOR_PASSWORD`, `DELETION_EXPORTER_LOGIN` i `DELETION_EXPORTER_PASSWORD`. Narzędzia wymagają PostgreSQL 17 i konta zdolnego ustawić chronione parametry sesji. Na połączeniach zdalnych zweryfikuj certyfikat serwera. Hasła, weryfikatory i klucze trzymaj poza repozytorium i logami.

   ```sh
   python infra/local/provision_deletion_operator.py
   python infra/local/provision_deletion_exporter.py
   ```

3. Na niezależnym hoście odbiornika przygotuj prywatny katalog danych SQLite, certyfikat TLS, losowy bearer i dwa różne losowe klucze binarne po 32 bajty. Ustal UUID odbiornika przed inicjalizacją. Konfigurator źródła dostaje dokładny issuer Keycloak, ustalony UUID i dostęp do tych kluczy w prywatnych plikach. Zapisz emitowany JSON. To niezależnie przechowywana tożsamość strumienia potrzebna podczas odtwarzania. Ponowienie z tymi samymi wartościami zwraca ten sam pin. Inne wartości lub zamrożone źródło kończą się błędem.

   ```sh
   python infra/local/configure_deletion_ledger.py \
     --issuer "$EXACT_ISSUER" --receiver-id "$RECEIVER_UUID" \
     --source-key-file "$SOURCE_KEY_FILE" --ack-key-file "$ACK_KEY_FILE" > "$TRUST_IDENTITY"
   ```

4. W prywatnym pliku `receiver-settings.json` umieść zapisany obiekt `identity` oraz ścieżki bezwzględne do `database`, `source_key_file`, `ack_key_file`, `bearer_file`, `tls_cert` i `tls_key`. Domyślny bind to `127.0.0.1:18445`. Na niezależnym hoście zaplanuj dostęp z eksportera przez HTTPS i ogranicz go regułami sieciowymi. Przy uruchomieniu obrazu jako UID 10001 przydziel właściciela katalogu danych temu UID. Zachowuj kopie SQLite z uwzględnieniem WAL lub używaj SQLite backup API. Klucze, tożsamość oraz magazyn muszą dać się odzyskać niezależnie od restic źródła.

   ```sh
   python infra/integration/ledger_receiver.py init --settings "$RECEIVER_SETTINGS"
   python infra/integration/ledger_receiver.py serve --settings "$RECEIVER_SETTINGS"
   ```

   Przy użyciu Dockera zbuduj obraz odbiornika z `infra/integration/ledger/Dockerfile`, kontekstem `infra/integration` i argumentem `BACKEND_IMAGE` z odebranego wydania. Inicjalizację SQLite wykonuje się jawnie tylko raz na dany magazyn. Brak pliku po awarii oznacza odzyskanie magazynu z niezależnej kopii.

5. Ustaw `LEDGER_EXPORT_DATABASE_URL` z loginem eksportera i `LEDGER_RECEIVER_URL` z dokładnym adresem HTTPS `/v1/batches`. Ustaw `LEDGER_RECEIVER_TOKEN` i `LEDGER_RECEIVER_CA` z prywatnej konfiguracji. Wykonaj `python -m calorie_app.modules.identity.ledger_export` i sprawdź dostarczenie kotwicy. Późniejsze operacje są możliwe tylko po zweryfikowanych ACK.

## Obsługa wniosku

1. Potwierdź własność konta przez uwierzytelnioną sesję lub zatwierdzone odzyskanie dostępu i zweryfikowany kanał kontaktu. Powiąż zgłoszenie z dokładną parą `(issuer, sub)` w zaufanej konsoli Keycloak. Użyj identyfikatora UUID użytkownika Keycloak. Wyszukanie wiadomości po deklarowanym adresie służy wyłącznie do rozpoczęcia weryfikacji.
2. Uprawniony administrator odczytuje UUID konta, stan i generację w bazie aplikacji. Stosuje parametryzowane zapytanie `SELECT id, generation, state FROM app.user_accounts WHERE issuer = $1 AND subject = $2`. Polecenie usuwające używa UUID konta i generacji. Sekrety i tokeny użytkownika pozostają po stronie użytkownika.
3. Dla zweryfikowanego konta istniejącego tylko w Keycloak administrator przyjmuje wniosek bez pierwszego bootstrap API. Po potwierdzeniu dokładnego `issuer/sub` uruchamia `begin-identity` z chronionym `DELETION_INTAKE_DATABASE_URL` (login migratora) i konfiguracją Keycloak z następnego punktu. Narzędzie autoryzowanym odczytem potwierdza tożsamość w zaufanym realmie i w jednej transakcji tworzy minimalny wiersz oraz uruchamia zwykłe `begin`. Używa istniejącego konta, jeśli klient zdążył się powiązać. Wznowienie korzysta z osobnego, zwykłego loginu operatora. Jeśli jest już blokada subjectu, odszukaj wcześniejszą operację. Dziennik gościa użytkownik czyści lokalnie na urządzeniu.

   ```sh
   python -m calorie_app.modules.identity.deletion begin-identity \
     --issuer "$EXACT_ISSUER" --subject "$VERIFIED_SUBJECT" --operation-id "$OPERATION"
   ```
4. Ustaw `DELETION_DATABASE_URL` z loginem operatora i `KEYCLOAK_ADMIN_CONFIG` ze ścieżką do prywatnego JSON. Każdy element listy ma pola `issuer`, `admin_base_url`, `realm`, `client_id`, `client_secret`. Użyj odrębnego confidential client z uprawnieniami odczytu i usunięcia użytkownika w tym realmie. Zarządzaj ACL poza klientem aplikacji. Legacy rola `realm-management/manage-users` obejmuje też tworzenie i edycję, więc chroń ten sekret jak konto administracyjne. Produkcyjne endpointy są dokładnymi adresami HTTPS. Gdy Keycloak używa prywatnego CA, ustaw `KEYCLOAK_ADMIN_CA` na zaufany plik PEM operatora.
   W Keycloak 26.8.2 dodaj wbudowany `kc-admin-api` jako domyślny zakres wyłącznie do confidential client operatora. Zapewnia wymagany scope i audience w tokenie Admin REST API. Uprawnienia konta serwisowego w realmie są nadal wymagane. [Instrukcja aktualizacji Keycloak](https://www.keycloak.org/docs/26.8.2/upgrading/)

5. Przydziel jeden losowy UUID operacji i zachowaj go w prywatnym zgłoszeniu. Wydaj poniższe polecenia. `--deliver` używa osobnego połączenia eksportera i dostarcza zdarzenia na kolejnych barierach. Jeśli dostarcza je osobny proces, można pominąć flagę i powtarzać `resume` po każdym potwierdzonym kroku, używając tego samego UUID.

   ```sh
   python -m calorie_app.modules.identity.deletion begin --account-id "$ACCOUNT" \
     --expected-generation "$GENERATION" --operation-id "$OPERATION"
   python -m calorie_app.modules.identity.deletion resume --operation-id "$OPERATION" --deliver
   python -m calorie_app.modules.identity.deletion status --operation-id "$OPERATION"
   ```

   Zakończ część serwerową zgłoszenia dopiero przy `ledger_complete=true` i niepustym `purged_at`. Odpowiedź Keycloak bez potwierdzonego odczytu braku użytkownika i sam lokalny purge są etapami pośrednimi. Po awarii zachowaj UUID i ponów tę samą operację. Nie usuwaj rekordów SQL samodzielnie ani nie pomijaj barier w razie utraty odbiornika. Dla wdrożeń obsługujących zdjęcia uwzględnij wykonanie mechanizmu sprzątającego wolumenu zdjęć. W aktach zgłoszenia zachowaj minimalny dowód wykonania bez tokenów, adresów w publicznych logach i treści rejestru.

## Odtworzenie po awarii

Zachowaj `recovery-pending` i odizoluj odtworzone PostgreSQL, Keycloak oraz wszystkie procesy zapisujące. Przed wystawieniem cutoff kontroler odcina stare źródło, API, workerów, uprawnienia operatora i wydawanie tokenów. Musi potwierdzić końcowy zapis źródła i zgodność jego sekwencji oraz hasha z niezależnym odbiornikiem po dostarczeniu końcowych zdarzeń. Brak dowodu ostatniego zapisu, opóźniona kopia odbiornika i cofnięcie jego stanu blokują odtworzenie do ruchu.

1. Pobierz przypięte `installation_id`, `stream_id`, `anchor_id`, `receiver_id`, `issuer` i dwa klucze z niezależnego zaufanego depozytu. Przygotuj plik trust z polami `identity`, `source_key_file` i `ack_key_file`. Z odrębnego źródła dowodów kontrolera pobierz pin z czterema UUID strumienia, `fence_id`, `fence_sha256` rzeczywistego dowodu odcięcia i `scope=production`. Odtwórz i zweryfikuj magazyn odbiornika poza źródłem.
2. Z tej instancji odbiornika wyeksportuj podpisany cutoff i pełny prefiks uwierzytelnionych kopert. Użyj nowych, chronionych ścieżek. `freeze` jest terminalne dla danego magazynu. Prefiks musi sięgać od kotwicy do cutoff.

   ```sh
   python infra/integration/ledger_receiver.py freeze --settings "$RECEIVER_SETTINGS" \
     --fence-pin "$FENCE_PIN" --output "$CUTOFF"
   python infra/integration/ledger_receiver.py export --settings "$RECEIVER_SETTINGS" \
     --output "$ENVELOPES"
   ```

3. Ustaw `LEDGER_RESTORE_DATABASE_URL` z dostępem administratora migracji wyłącznie do odtworzonej bazy. `backup-point` odczytuje historyczny ACK z odtworzonej kopii. Wymaga ACK dla dokładnego `next_sequence-1/head_hash` w kopii. Kopia bez tego ACK wymaga eskalacji i pozostaje zamknięta. Uruchom replay i potwierdź trwały wpis w `app.deletion_ledger_restore_receipts` oraz `app.deletion_ledger_source.enabled=false`.

   ```sh
   python -m calorie_app.modules.identity.ledger_restore backup-point \
     --trust "$TRUST" > "$BACKUP_POINT"
   python -m calorie_app.modules.identity.ledger_restore replay --trust "$TRUST" \
     --backup-point "$BACKUP_POINT" --cutoff "$CUTOFF" --fence-pin "$FENCE_PIN" \
     --envelopes "$ENVELOPES"
   ```

4. Replay starszej kopii odtwarza blokady subjectów i `deleting`; jego wynik pozostawia `recovery-pending`. Do normalnego wznowienia wybierz procedurę poniżej. Jeśli nie istnieje kompletna, oczyszczona kopia sięgająca dokładnie podpisanego cutoffu, ten wariant odzyskania pozostaje zamknięty. Zachowaj starszą kopię i dowody do odrębnego rozliczenia.

## Wznowienie z oczyszczonej kopii dokładnie w cutoffie

1. Dla planowanego odtworzenia zatrzymaj dopływ operacji, dokończ rozpoczęte usunięcia i dostarcz ACK wyniku purge. Wykonaj prywatne `python -m calorie_app.worker --sweep-only --once` aż znikną intencje sprzątania i pliki usuniętych kont. Przy zamknięciu zapisów zrób parowaną kopię PostgreSQL aplikacji, Keycloak i wolumenów zgodnie z `infra/deploy/backup.sh`. W wariancie po awarii potrzebujesz wcześniej zapisanej takiej kopii. Jej ostatni ACK ma być równy cutoffowi co do sekwencji i hasha. Każda operacja w niezależnym prefiksie ma kończyć się `purge/confirmed`. Zachowaj oryginalną kopię źródłową i oddzielny dowód jego trwałego odcięcia. Gdy stary host lub jego klucze mogły zostać przejęte, stosuj odrębną procedurę wymiany strumienia.
2. Zamroź dotychczasowy niezależny magazyn i zweryfikuj jego cutoff oraz pełny prefiks zgodnie z poprzednią sekcją. Zainicjuj **osobny** magazyn odbiornika z zamrożonego prefiksu. Użyj tego samego pinu i kluczy strumienia, nowej ścieżki SQLite, osobnego endpointu TLS i nowego bearera. Dopuść do nowego endpointu tylko odtworzony eksporter. Zachowaj poprzedni magazyn jako zamrożone archiwum. Po przełączeniu jedynym aktywnym odbiornikiem tego strumienia pozostaje następca.

   ```sh
   python infra/integration/ledger_receiver.py seed-replacement --settings "$RECEIVER_SETTINGS" \
     --fence-pin "$FENCE_PIN" --output "$REPLACEMENT_DB"
   python infra/integration/ledger_receiver.py serve --settings "$REPLACEMENT_SETTINGS"
   ```

3. Odtwórz **oczyszczoną parowaną kopię** zwykłym `restore.sh` do pustego celu. Przygotuj prywatny dostęp do odtworzonego Keycloak pod dokładnym issuerem przez odseparowany proxy z TLS i prywatnym rozwiązywaniem DNS. Publiczny ingress i procesy zapisujące pozostają zamknięte. `KEYCLOAK_ADMIN_CONFIG` i CA wskazują prywatny dostęp do tego celu. `LEDGER_RESTORE_DATABASE_URL` wskazuje odtworzoną bazę migratora. Zmienne eksportera wskazują następcę. Argument `--photo-root` wskazuje rzeczywisty odtworzony wolumen zdjęć. `--state` to katalog z *oryginalnym* znacznikiem wygenerowanym przez `restore.sh`. Administrator zatwierdzający wcześniej przypina w tym katalogu `recovery-approval.pub` (Ed25519 PEM). Osoba wykonująca próbę otrzymuje tylko klucz publiczny.
4. Wykonaj `prepare`. Narzędzie porównuje ACK z podpisanym cutoffem, pin i hash dowodu odcięcia, manifest kopii ze znacznikiem restore, generacje i blokady celów ze strumieniem. Sprawdza brak użytkowników przez autoryzowany Admin REST API przy dokładnym issuerze, brak intencji sprzątania, zgodność plików zdjęć z hashami zachowanych analiz oraz podpisany ACK od następcy. Brak któregokolwiek dowodu zatrzymuje przełączenie.

   ```sh
   args=(--state "$STATE" --manifest "$SNAPSHOT/SHA256SUMS" --trust "$TRUST"
         --cutoff "$CUTOFF" --fence-pin "$FENCE_PIN" --fence-evidence "$FENCE_EVIDENCE"
         --envelopes "$ENVELOPES" --photo-root "$RESTORED_PHOTOS")
   python -m calorie_app.modules.identity.ledger_cutover prepare "${args[@]}" > "$CANDIDATE_PROOF"
   ```

5. Osoba zatwierdzająca weryfikuje tożsamość obu hostów, fizyczne odcięcie starego źródła i poprzedniego odbiornika, mapowania wolumenów oraz dowody celów i podpisuje **dokładne bajty** raportu. Prywatny klucz pozostaje poza odtwarzanym hostem. `apply` ponawia wszystkie kontrole i weryfikuje podpis pod odtworzonym raportem. Łączy ten sam strumień i jego istniejącą historię z nową epoką odtworzonego PostgreSQL, zapisuje trwałe potwierdzenie i pod blokadą wdrożenia archiwizuje znacznik jako `recovery-approved-*`. Publiczny ingress pozostaje zamknięty. Po błędzie lub awarii między transakcją a zmianą nazwy ponów z tym samym podpisem.

   ```sh
   # Na odrębnej stacji zatwierdzającej
   openssl pkeyutl -sign -inkey "$PRIVATE_APPROVAL_KEY" -rawin \
     -in "$CANDIDATE_PROOF" -out "$APPROVAL"
   # Na odtworzonym celu
   python -m calorie_app.modules.identity.ledger_cutover apply "${args[@]}" --approval "$APPROVAL"
   ```

6. Zweryfikuj odnowione logowanie i standardowy zapis/odczyt konta kontrolnego przez prywatny endpoint. Sprawdź odmowę logowania usuniętych użytkowników i odmowę dostępu do API. Użyj zwykłej próby wdrożenia z zamkniętym gateway przed udostępnieniem ruchu. Jeśli kandydat lub jego odcięcie uległy zmianie, zatrzymaj przełączenie. Nie usuwaj ręcznie znaczników recovery.

## Próba syntetyczna

Użyj dedykowanego `infra/integration/compose.operator-deletion-lab.yaml` i pustego wolumenu projektu `calorie-etap1-deletion-lab`. Ustaw `DELETION_LAB_KEYCLOAK_IMAGE` na lokalny obraz zbudowany z `infra/keycloak-native`. Uruchom PostgreSQL na 35473, Keycloak na 35474 i Mailpit na 35476. Wykonaj migrację `alembic upgrade head` z `DATABASE_URL` wskazującym syntetycznego migratora oraz `DB_STATEMENT_TIMEOUT_MS=120000`.

Proxy terminujące TLS używa lokalnego CA wyłącznie dla tej próby. Po gotowości OIDC pod `https://localhost:35474/realms/kalorie/.well-known/openid-configuration` uruchom ze środowiska backendu w katalogu repozytorium:

```sh
python infra/integration/rehearse_operator_deletion.py --synthetic-docker-lab
python -m pytest -q infra/integration/tests/test_ledger_receiver.py
```

Próba zapisuje kopię sprzed usunięcia, przeprowadza dwa zweryfikowane usunięcia (w tym konto bez bootstrapu), sprząta plik zdjęcia i zapisuje oczyszczoną kopię. Odtwarza obie bazy i wolumen zdjęć, weryfikuje odmowę przełączenia starszej kopii oraz kopii z niepowiązanym plikiem i przeprowadza podpisane testowe przełączenie. Niezależny pin `contract-test` działa wyłącznie dla lokalnego issuera w trybie testowym. Próba weryfikuje świeże logowanie i synchronizację konta kontrolnego po przełączeniu. Odbiór produkcyjnego odcięcia i rzeczywistego niezależnego hosta wymaga oddzielnej próby.

Do zachowania syntetycznego magazynu SQLite i materiałów replay dodaj `--state-dir` z nowym prywatnym katalogiem poza repozytorium. Katalog zawiera testowe klucze i dane konfiguracji. Zatrzymanie projektu Dockera zachowuje jego wolumeny.
