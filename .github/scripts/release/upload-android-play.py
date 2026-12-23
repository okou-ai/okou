"""Save one signed ai.okou.android AAB as an internal Play draft.

Run upload-android-play.py BUNDLE VERSION_CODE with GOOGLE_PLAY_ACCESS_TOKEN
set to a short-lived Android Publisher token. Python 3 standard library only.
Failures exit nonzero. Check Play Console before rerunning an uncertain commit.
"""

import hashlib
from http.client import HTTPException
import json
import os
from pathlib import Path
import ssl
import sys
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

EDITS = "/androidpublisher/v3/applications/ai.okou.android/edits"


class NoRedirect(HTTPRedirectHandler):
    # A redirect must never forward the bearer token or replay an edit.
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


PLAY = build_opener(NoRedirect(), HTTPSHandler(context=ssl.create_default_context()))


def request(method, path, body=None):
    headers = {"Authorization": "Bearer " + os.environ["GOOGLE_PLAY_ACCESS_TOKEN"]}
    if isinstance(body, bytes):
        headers["Content-Type"] = "application/octet-stream"
    elif body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()

    req = Request("https://androidpublisher.googleapis.com" + path, data=body, headers=headers, method=method)
    try:
        with PLAY.open(req, timeout=120) as response:
            return None if method == "DELETE" else json.load(response)
    except HTTPError as error:
        error.close()
        raise RuntimeError(f"Google Play {method} {path} returned HTTP {error.code}") from None


def draft(code):
    return {"name": f"Release Please {code}", "status": "draft", "versionCodes": [str(code)]}


def is_automation_draft(release, code):
    # Play can return the default priority even when the request omitted it.
    return {"inAppUpdatePriority": 0, **release} == {"inAppUpdatePriority": 0, **draft(code)}


def internal_track(edit, code):
    # Google's Tracks guide calls internal testing "qa". Clients also see "internal".
    tracks = request("GET", f"{edit}/tracks")["tracks"]
    matches = [t for t in tracks if t["track"] in ("internal", "qa")]
    if len(matches) != 1:
        raise RuntimeError("Cannot identify a unique Google Play internal testing track")

    track = matches[0]
    for release in track.get("releases", []):
        codes = [int(value) for value in release["versionCodes"]]
        if max(codes) >= code:
            raise RuntimeError("Google Play already has this version code or a newer one")
        if release["status"] != "completed" and not is_automation_draft(release, codes[0]):
            raise RuntimeError("Resolve the existing internal release in Play Console first")
    return track["track"]


def upload(bundle, code):
    if not os.environ.get("GOOGLE_PLAY_ACCESS_TOKEN") or code <= 0:
        raise ValueError("Expected a Google Play access token and positive Android version code")
    data = bundle.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    edit_id = request("POST", EDITS, {})["id"]
    edit = f"{EDITS}/{quote(edit_id, safe='')}"
    try:
        track = internal_track(edit, code)
        result = request("POST", f"/upload{edit}/bundles?uploadType=media", data)
        if result["versionCode"] != code or result["sha256"] != digest:
            raise RuntimeError("Google Play bundle version code or SHA-256 mismatch")

        release = draft(code)
        result = request("PUT", f"{edit}/tracks/{track}", {"track": track, "releases": [release]})
        drafts = [r for r in result["releases"] if r["status"] == "draft"]
        if result["track"] != track or len(drafts) != 1 or not is_automation_draft(drafts[0], code):
            raise RuntimeError("Google Play did not confirm the requested internal draft")
    except Exception:
        try:
            request("DELETE", edit)
        except (OSError, HTTPException, RuntimeError):
            print("Could not discard the uncommitted Play edit. It will expire.", file=sys.stderr)
        raise

    # After this point a lost response can mean success. Do not delete or retry.
    print(f"Committing internal Play draft {code} ({digest}). Check Play Console before retrying.")
    committed = request("POST", f"{edit}:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW")
    if committed["id"] != edit_id:
        raise RuntimeError("Google Play did not confirm the expected edit")
    print(f"Saved internal Play draft {code}")


if __name__ == "__main__":
    upload(Path(sys.argv[1]), int(sys.argv[2]))
