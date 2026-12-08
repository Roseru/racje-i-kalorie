# Racje i Kalorie

## Krótki opis

Dziennik posiłków, racje MRE, kalorie i makroskładniki także offline.

## Pełny opis

Zapisuj posiłki w dzienniku i sprawdzaj dzienne spożycie energii, białka, tłuszczu i węglowodanów. Możesz wybrać produkt z katalogu racji MRE albo podać własny produkt i wielkość porcji. Dziennik działa także bez dostępu do internetu.

Jeśli chcesz korzystać z synchronizacji, załóż konto i potwierdź swój adres e-mail. Do logowania możesz użyć nazwy użytkownika lub adresu e-mail i tego samego hasła. Połącz konto z serwerem, aby pobierać zapisane wpisy i wysyłać zmiany po odzyskaniu połączenia.

Wybierz zdjęcie posiłku, jeśli chcesz otrzymać propozycję składników i porcji. Aplikacja prosi o zgodę na wysłanie zdjęcia do analizy. Przed zapisem sprawdź oszacowanie, popraw porcję i zatwierdź posiłek.

## Wersja i materiały

- **Język:** polski. **Kategoria:** zdrowie i fitness. Funkcja deklarowana w Health apps to Nutrition and Weight Management.
- Grafiki sklepu przygotowano w rozmiarach 512 × 512 i 1024 × 500 pikseli. [Ikona](ikona-512.png) · [Grafika promocyjna](grafika-1024x500.png)
- Zrzuty 1080 × 1920 pikseli pochodzą z natywnej aplikacji uruchomionej na emulatorze. Dziennik zawiera testową porcję zapisaną przed aktualizacją. [Dziennik](screenshots/01-dziennik.png) · [Katalog MRE](screenshots/02-katalog-mre.png)
- **Adresy dla sklepu:** HTTPS publicznego serwera z końcówką `/api/v1/privacy` lub `/api/v1/account-deletion`. Operator i działająca skrzynka do kontaktu są konfigurowane przed publikacją. Sprawdź obie strony bez logowania.
- **Dostęp dla recenzenta:** utwórz oddzielne zwykłe konto ze zweryfikowanym adresem i syntetycznym dziennikiem. W Play Console → App content → App access podaj nazwę logowania, hasło, drogę do dziennika i analizy zdjęcia. Nie umieszczaj danych logowania na karcie widocznej dla użytkowników.

## Mapa danych do formularza Play Console

| Dane | Kiedy opuszczają urządzenie | Cel i odbiorca |
| --- | --- | --- |
| Nazwa użytkownika, adres e-mail, dane sesji | Rejestracja i logowanie | Keycloak prowadzi konto. Dostawca SMTP doręcza kod. API identyfikuje użytkownika przez wystawcę i identyfikator konta. |
| Produkty, porcje, daty, dziennik i profil żywieniowy | Gdy użytkownik łączy konto i synchronizuje wpisy | Backend przechowuje dane do obliczeń i odtworzenia dziennika. Sprawdź przesyłane pola z kontraktem API wydawanego commita. |
| Zdjęcie jedzenia | Użytkownik potwierdzi wysłanie do analizy | API i worker przygotowują obraz do analizy przez OpenAI. Użytkownik przegląda propozycję przed zapisem. Lokalne zdjęcie może pozostać na urządzeniu. |
| Podsumowanie korekty energii | Użytkownik zamawia objaśnienie | Model może otrzymać wartości zbiorcze, m.in. liczbę dni, mediany i proponowaną wartość. |
| Pseudonim i wynik w rankingu | Po włączeniu udziału przez użytkownika | Inni uczestnicy mogą odczytać pseudonim, punkty, rangę i liczbę potwierdzonych odznak. |
| Produkty społecznościowe i interakcje | Przy skorzystaniu z funkcji publikacji, głosowania lub zgłoszenia | Katalog i moderacja przetwarzają wybrane dane produktu i interakcję. |

Przed wypełnieniem oświadczeń porównaj ten opis z zachowaniem podpisanego wydania i konfiguracją podłączonych usług, także ich zasadami retencji. Wypełnij App access, Data safety, Health apps, ocenę treści, grupę odbiorców i deklarację reklam na podstawie rzeczywistej usługi. Informacje o administratorze i jego kontakcie muszą być zgodne z danymi wpisanymi przez właściciela.

Na koncie osobistym utworzonym po 13 listopada 2023 r. Google przewiduje test zamknięty z co najmniej 12 testerami zapisanymi nieprzerwanie przez 14 dni przed wnioskiem o dostęp do produkcji. Wersję do obrony można wcześniej udostępnić w kanale wewnętrznym. [Procedura Google Play](https://support.google.com/googleplay/android-developer/answer/14151465)
