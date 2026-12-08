"""Public, account-independent privacy and deletion information for Google Play."""

from html import escape
from urllib.parse import quote

from fastapi import APIRouter, Request
from fastapi.responses import HTMLResponse

router = APIRouter(prefix="/api/v1", include_in_schema=False)


def page(title: str, body: str, status: int = 200) -> HTMLResponse:
    return HTMLResponse(
        '<!doctype html><html lang="pl"><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width, initial-scale=1">'
        f"<title>{title} · Racje i Kalorie</title>"
        "<style>body{font:1.05rem/1.6 system-ui;max-width:42rem;margin:auto;padding:2rem 1rem}"
        "h1,h2{line-height:1.2}a{overflow-wrap:anywhere}</style>"
        f"<main><p>Racje i Kalorie</p><h1>{title}</h1>{body}</main></html>",
        status_code=status,
        headers={
            "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; "
            "base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
            "X-Content-Type-Options": "nosniff",
            "Referrer-Policy": "no-referrer",
        },
    )


@router.get("/account-deletion", response_class=HTMLResponse)
def account_deletion(request: Request):
    settings = request.app.state.settings
    if not settings.public_support_email or not settings.public_operator_name:
        return page("Usunięcie konta", "<p>Trwa konfiguracja kontaktu z operatorem.</p>", 503)
    mailbox = escape(settings.public_support_email)
    subject = quote("Racje i Kalorie — proszę o usunięcie konta")
    return page(
        "Usunięcie konta i danych",
        f"<p>Wniosek obsługuje {escape(settings.public_operator_name)}. "
        "Możesz go złożyć również po odinstalowaniu aplikacji.</p>"
        f'<p><a href="mailto:{mailbox}?subject={subject}">Wyślij wniosek o usunięcie konta</a></p>'
        f"<p>Możesz też napisać na <strong>{mailbox}</strong> z adresu użytego przy rejestracji. "
        "Podaj nazwę aplikacji i napisz, że chcesz usunąć konto wraz z danymi. "
        "Do wniosku wystarczy e-mail. Zachowaj hasło dla siebie.</p>"
        "<p>Operator potwierdzi z Tobą wniosek przez zarejestrowaną skrzynkę. "
        "Po potwierdzeniu usuwa dostęp do konta oraz powiązane dane na serwerze, "
        "w tym prywatny dziennik, profil i dane analizy zdjęć. "
        "Techniczny zapis identyfikatora i wykonania usunięcia jest zachowywany, "
        "aby konto nie wróciło po odtworzeniu kopii. Starsze kopie podlegają rotacji. "
        "Standardowy harmonogram przewiduje 7 kopii dziennych, 4 tygodniowe i 3 miesięczne. "
        "Przy odzyskiwaniu usługi operator uwzględnia późniejsze usunięcia przed "
        "udostępnieniem danych.</p><p>Lokalne dane aplikacji możesz usunąć "
        "w ustawieniach Androida. Oryginały zdjęć w galerii pozostają pod Twoją kontrolą.</p>"
        '<p><a href="privacy">Polityka prywatności</a></p>',
    )


@router.get("/privacy", response_class=HTMLResponse)
def privacy(request: Request):
    settings = request.app.state.settings
    if not settings.public_operator_name or not settings.public_support_email:
        return page("Polityka prywatności", "<p>Trwa konfiguracja danych operatora.</p>", 503)
    mailbox = escape(settings.public_support_email)
    return page(
        "Polityka prywatności",
        f"<p>Operatorem usługi jest {escape(settings.public_operator_name)}. "
        f'Pytania o swoje dane możesz przesłać na <a href="mailto:{mailbox}">{mailbox}</a>.</p>'
        "<h2>Konto i dziennik</h2><p>W trybie gościa dziennik jest zapisywany na urządzeniu. "
        "Przy rejestracji system kont obsługuje nazwę użytkownika, adres e-mail i hasło. "
        "Do doręczenia kodu operator korzysta z poczty elektronicznej. "
        "Po połączeniu konta aplikacja przekazuje do serwera dane potrzebne do synchronizacji, "
        "w tym zapisane posiłki, produkty, profil żywieniowy i pomiary masy ciała. "
        "Po publikacji produktu inni użytkownicy mogą odczytać jego dane. Po włączeniu udziału "
        "w rankingu widzą pseudonim, punkty, rangę i liczbę potwierdzonych odznak.</p>"
        "<h2>Zdjęcia i OpenAI</h2><p>Po zatwierdzeniu analizy wybrane zdjęcie jest przesyłane "
        "na serwer. Usługa przekazuje obraz do OpenAI w celu oszacowania składników i porcji. "
        "Wynik możesz sprawdzić przed zapisaniem posiłku. Kopia obrazu przeznaczona do analizy "
        "jest oznaczana do usunięcia po zakończeniu zadania lub po upływie 24 godzin "
        "od przyjęcia. Plik usuwa proces porządkujący. "
        "Jeśli zamówisz objaśnienie korekty energii, usługa może przekazać do OpenAI "
        "dane podsumowania potrzebne do opracowania tekstu.</p>"
        "<h2>Przechowywanie i usuwanie</h2><p>Dane konta są przechowywane na serwerze "
        "w celu prowadzenia dziennika, a kopie zapasowe służą do przywracania usługi. "
        "Dane na urządzeniu pozostają dostępne również offline. "
        '<a href="account-deletion">Złóż wniosek o usunięcie konta i przeczytaj, '
        "które dane obejmuje.</a></p>",
    )
