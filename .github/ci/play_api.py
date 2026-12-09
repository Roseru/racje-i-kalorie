"""Transport for the Google Play API calls used by Android release workflows."""

import http.client
import json
import os
import shutil
from contextlib import nullcontext
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


APPLICATION_ID = "pl.roseru.kalorie.play"
GOOGLE = "https://androidpublisher.googleapis.com"


class DownloadRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, file, code, message, headers, new_url):
        target = urlsplit(new_url)
        if target.scheme != "https" or not target.hostname or target.username or target.password:
            return None
        return super().redirect_request(request, file, code, message, headers, new_url)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, file, code, message, headers, new_url):
        return None


def play_request(method, path, *, payload=None, bundle=None, resource="edits", destination=None):
    headers = {"Accept": "application/octet-stream" if destination else "application/json"}
    data = None
    upload = "/upload" if bundle else ""
    if bundle:
        headers["Content-Type"] = "application/octet-stream"
        headers["Content-Length"] = str(bundle.stat().st_size)
    elif payload is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(payload).encode()
    url = f"{GOOGLE}{upload}/androidpublisher/v3/applications/{APPLICATION_ID}/{resource}{path}"
    try:
        with bundle.open("rb") if bundle else nullcontext() as body:
            request = Request(url, data=body if bundle else data, headers=headers, method=method)
            # Play may redirect a binary download to Google storage. Keep OAuth on the API origin.
            request.add_unredirected_header("Authorization", "Bearer " + os.environ["PLAY_ACCESS_TOKEN"])
            opener = build_opener(DownloadRedirect if destination else NoRedirect)
            with opener.open(request, timeout=180) as response:
                if destination:
                    with destination.open("xb") as file:
                        shutil.copyfileobj(response, file, length=1024 * 1024)
                    return None
                body = response.read()
                return json.loads(body) if body else {}
    except HTTPError as exc:
        raise ValueError(f"Play API {method} {resource} returned HTTP {exc.code}. Check the Play Console.") from None
    except (OSError, http.client.HTTPException) as exc:
        raise ValueError(f"Play API {method} {resource} did not return a confirmed result. "
                         "Read the Console or rerun candidate verification before retrying.") from exc
