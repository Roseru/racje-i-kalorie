# Monitoring poczty i kolejki AI

Uruchamiaj kontrole na VM aktywnego wydania. Poniższe polecenia korzystają z lokalnego kontenera API, logów Keycloak i opcjonalnie zagregowanych statystyk Brevo. Każde zwraca jedną linię JSON i kod 1, gdy wykryje problem lub nie odczyta pomiaru.

```bash
state="$HOME/calorie/state"
release="$(cat "$state/current-release-directory")"
revision="$(cat "$state/current-revision")"
deploy="$release/infra/deploy"
python3 "$deploy/monitor_signals.py" local --runtime-env "$state/runtime.env" \
  --public-host public.example.org --revision "$revision"
python3 "$deploy/monitor_signals.py" brevo --key-file "$state/brevo-monitor.key"
```

W trybie lokalnym check zlicza osobno błędy złożenia wiadomości rejestracyjnej i resetu w logach Keycloak z ostatniej godziny. Alert zgłasza każdy błąd. Przy aktualizacji Keycloak sprawdź zachowanie zdarzenia `SEND_RESET_PASSWORD_ERROR` z kodem `email_send_failed` i zachowaj dostęp kontenera do logów z tej godziny. Skrypt wypisuje liczniki zamiast surowych zdarzeń.

Kolejka zwraca m.in. liczbę gotowych zadań, upłyniętych dzierżaw, przekroczonych terminów oraz czas najstarszego gotowego zadania, liczony od `next_attempt_at`. Odczyt używa istniejącej roli API i transakcji tylko do odczytu. Przy włączonym AI alarmuje brak pracującego kontenera workera, co najmniej 10 gotowych zadań, oczekiwanie co najmniej 120 s, dowolna przeterminowana dzierżawa albo zadanie po terminie. Progi gotowości można ustawić przez `--max-ready` i `--max-wait-seconds`. Monitorowanie co minutę daje czas na reakcję przed pięciominutowym terminem pierwszego pobrania zadania zdjęcia. Przy wyłączonym AI raport zachowuje liczniki bez alarmu od kolejki.

## Doręczenia w Brevo

Użyj konta Brevo obsługującego ten projekt. Wygeneruj klucz API na potrzeby odczytu statystyk i zapisz go jako pojedynczą linię w pliku `brevo-monitor.key` z prawami 600, należącym do użytkownika harmonogramu. Skrypt korzysta z agregatów konta z dwóch dni kalendarzowych włącznie z dzisiejszym. Progi domyślne to jedno miękkie lub twarde odbicie, blokada lub błędny adres łącznie oraz dowolne zgłoszenie spamu. Dla alertu o większej skali zmień `--failure-limit`. Skrypt pomija treści i indywidualne zdarzenia. Współdzielone konto Brevo uwzględni w licznikach także inne wysyłki.

Po awarii porównaj **Transactional → Statistics** w Brevo z wynikiem checku VM. Błąd na VM przy braku żądania w Brevo kieruje diagnostykę na DNS, połączenie, TLS lub uwierzytelnianie SMTP. Liczniki dostarczeń i odbić wskazują stan po przekazaniu do Brevo. Przy odbiorze wydania potwierdź pojawienie się wiadomości na dedykowanej skrzynce. [Raporty transakcyjne Brevo](https://help.brevo.com/hc/en-us/articles/208858829-Review-your-transactional-email-reports) · [API raportu zagregowanego](https://developers.brevo.com/reference/get-aggregated-smtp-report) · [Próba odbioru z wydania](../keycloak-native/README.md#odbiór-poczty-z-publicznego-wydania)

## Alert

Podepnij oba kody wyjścia pod dotychczasowe niezależne powiadomienia z harmonogramu. Ustaw osobny check dla VM i dla Brevo. Powiadomienia powinny docierać niezależnie od SMTP wydania. Użyj co najmniej jednej osobnej próby ścieżki powiadomień po zakończeniu konfiguracji.

Jeśli alerty obsługuje OCI, utwórz temat w **Notifications** i subskrypcję operatora. Potwierdź subskrypcję. Ogranicz dynamiczną grupę do VM i nadaj jej `use metrics` w przedziale z metrykami, ograniczając uprawnienie do `target.metrics.namespace = 'calorie_ops'`. Po skonfigurowaniu OCI CLI z uwierzytelnieniem tożsamością instancji wywołuj poniższy fragment w harmonogramie osobno dla każdej próby. Przekazuje wyłącznie wskaźnik problemu z kodu wyjścia.

```bash
# Ustaw w harmonogramie OCI_REGION i OCI_METRIC_COMPARTMENT na region i OCID przedziału.
# Wartości nazwy metryki: LocalCheckFailed oraz BrevoCheckFailed.
metric=LocalCheckFailed
value=0
python3 "$deploy/monitor_signals.py" local --runtime-env "$state/runtime.env" \
  --public-host public.example.org --revision "$revision" || value=1
payload="$(mktemp)"
trap 'rm -f -- "$payload"' EXIT
python3 - "$metric" "$value" "${OCI_METRIC_COMPARTMENT:?}" > "$payload" <<'PY'
import json
import sys
from datetime import datetime, timezone

name, value, compartment = sys.argv[1:]
print(json.dumps([{
    "namespace": "calorie_ops",
    "compartmentId": compartment,
    "name": name,
    "dimensions": {"environment": "production"},
    "datapoints": [{"timestamp": datetime.now(timezone.utc).isoformat(), "value": int(value)}],
}]))
PY
oci monitoring metric-data post --auth instance_principal --metric-data "file://$payload" \
  --endpoint "https://telemetry-ingestion.${OCI_REGION:?}.oraclecloud.com"
```

Dla Brevo ustaw `metric=BrevoCheckFailed` i zastąp polecenie sprawdzające odpowiednim wywołaniem `brevo` z pierwszego bloku. Gdy pojawi się pierwsza próbka, wybierz przedział i przestrzeń `calorie_ops` w **Monitoring → Alarm Definitions**. Skieruj zapytania `LocalCheckFailed[1m].max() > 0` i `BrevoCheckFailed[5m].max() > 0` do tematu operatora. Ustaw osobne alarmy braku metryki po trzech spodziewanych odstępach harmonogramu. Do próby subskrypcji opublikuj pojedynczą syntetyczną wartość `1` pod tymczasową metryką i sprawdź powiadomienie. [Metryki własne OCI](https://docs.oracle.com/en-us/iaas/Content/Monitoring/Tasks/publishingcustommetrics.htm) · [Alarm OCI](https://docs.oracle.com/en-us/iaas/Content/Monitoring/Tasks/create-alarm-basic.htm) · [Alarm braku metryki](https://docs.oracle.com/en-us/iaas/Content/Monitoring/Tasks/create-alarm-absence.htm)

Próbę bez klucza Brevo, SMTP i wywołań modelu uruchom poleceniem `python -m unittest discover -s infra/deploy -p test_monitor_signals.py -v`.
