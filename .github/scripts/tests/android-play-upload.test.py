"""Exercise the release command against Android Publisher HTTP responses."""

from email.message import Message
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.response import addinfourl

SCRIPT = Path(__file__).parents[1] / "release/upload-android-play.py"
EDITS = "/androidpublisher/v3/applications/ai.okou.android/edits"
EDIT = EDITS + "/123"
COMMIT = EDIT + ":commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW"
LIVE = {"status": "completed", "versionCodes": ["40"]}
DRAFT = {"name": "Release Please 42", "status": "draft", "versionCodes": ["42"]}


def response(payload, status=200, location=None):
    headers = Message()
    if location:
        headers["Location"] = location
    result = addinfourl(io.BytesIO(json.dumps(payload).encode()), headers, "https://androidpublisher.googleapis.com", status)
    result.msg = "fixture"
    return result


class PlayUploadTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.bundle = Path(directory.name) / "signed.aab"
        self.bundle.write_bytes(b"test bundle")
        self.uploaded = {"versionCode": 42, "sha256": hashlib.sha256(self.bundle.read_bytes()).hexdigest()}
        self.track = {"track": "internal", "releases": [LIVE]}
        self.saved = {"track": "internal", "releases": [DRAFT]}
        self.calls = []

    def run_upload(self, *responses, tracks=None):
        if tracks is None:
            tracks = [self.track, {"track": "production"}]
        self.calls.clear()
        replies = iter([response({"id": "123"}), response({"tracks": tracks}), *responses])

        def send(req):
            self.assertEqual(req.type, "https")
            self.assertEqual(req.host, "androidpublisher.googleapis.com")
            self.calls.append((req.get_method(), req.selector, req.data, dict(req.header_items())))
            reply = next(replies)
            if isinstance(reply, Exception):
                raise reply
            return reply

        with (patch.dict(os.environ, GOOGLE_PLAY_ACCESS_TOKEN="fixture-token", clear=True),
              patch.object(sys, "argv", [str(SCRIPT), str(self.bundle), "42"]),
              patch("urllib.request.HTTPSHandler.https_open", side_effect=send)):
            runpy.run_path(str(SCRIPT), run_name="__main__")

    def test_commit_only_a_verified_draft(self):
        for track in ("internal", "qa"):
            with self.subTest(track=track):
                self.track["track"] = track
                self.saved["track"] = track
                if track == "qa":
                    self.track["releases"].append({"name": "Release Please 41", "versionCodes": ["41"],
                                                   "status": "draft", "inAppUpdatePriority": 0})
                self.run_upload(response(self.uploaded), response(self.saved), response({"id": "123"}))
                self.assertEqual([(m, p) for m, p, _, _ in self.calls], [
                    ("POST", EDITS), ("GET", EDIT + "/tracks"),
                    ("POST", "/upload" + EDIT + "/bundles?uploadType=media"),
                    ("PUT", EDIT + "/tracks/" + track), ("POST", COMMIT),
                ])
                self.assertEqual(self.calls[2][2], self.bundle.read_bytes())
                self.assertEqual(self.calls[2][3]["Content-type"], "application/octet-stream")
                self.assertEqual(json.loads(self.calls[3][2]), self.saved)
                for _, _, _, headers in self.calls:
                    self.assertEqual(headers["Authorization"], "Bearer fixture-token")

    def test_leave_conflicting_tracks_untouched(self):
        for tracks in [
            [{"track": "production"}], [self.track, {"track": "qa"}],
            [{"track": "internal", "releases": [DRAFT]}],
            [{"track": "internal", "releases": [LIVE | {"versionCodes": ["43"]}]}],
            [{"track": "internal", "releases": [LIVE, LIVE | {"status": "draft", "name": "Manual"}]}],
            [{"track": "internal", "releases": [LIVE | {"status": "draft", "name": "Release Please 40",
                                                        "releaseNotes": [{"language": "en-US", "text": "Review"}]}]}],
        ]:
            with self.subTest(tracks=tracks):
                with self.assertRaises(RuntimeError):
                    self.run_upload(response(None, 204), tracks=tracks)
                self.assertEqual([(m, p) for m, p, _, _ in self.calls],
                                 [("POST", EDITS), ("GET", EDIT + "/tracks"), ("DELETE", EDIT)])

    def test_discard_incorrect_or_failed_uploads(self):
        for replies in [
            [response(self.uploaded | {"versionCode": 1})],
            [response(self.uploaded | {"sha256": "0" * 64})],
            [response({"error": "fixture-token"}, 403)],
            [response(None, 302, "https://other.invalid/bundle")],
            [response(self.uploaded), response(self.saved | {"track": "production"})],
            [response(self.uploaded), response(self.saved | {"releases": [DRAFT | {"versionCodes": ["40"]}]})],
            [response(self.uploaded), response(self.track)],
        ]:
            with self.subTest(replies=replies):
                with self.assertRaises(RuntimeError) as caught:
                    self.run_upload(*replies, response(None, 204))
                self.assertNotIn("fixture-token", str(caught.exception))
                self.assertEqual(self.calls[-1][:2], ("DELETE", EDIT))
                self.assertNotIn(COMMIT, [call[1] for call in self.calls])

    def test_no_replay_or_discard_after_uncertain_commit(self):
        with self.assertRaises(TimeoutError):
            self.run_upload(response(self.uploaded), response(self.saved), TimeoutError())
        self.assertEqual(len(self.calls), 5)
        self.assertEqual(self.calls[-1][:2], ("POST", COMMIT))


if __name__ == "__main__":
    unittest.main()
