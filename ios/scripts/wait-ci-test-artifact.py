#!/usr/bin/env python3
"""Wait for a named producer's artifact in this run without allocating another job."""

import argparse
import hashlib
import http.client
import json
import os
import shutil
import sys
import tempfile
import time
import zipfile
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener


class HTTPSRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if urlsplit(newurl).scheme != "https":
            raise ValueError("Artifact download requires an HTTPS redirect")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def github_api(path, *, output=None, timeout=30):
    api = os.environ.get("GITHUB_API_URL", "https://api.github.com")
    req = Request(
        f"{api.rstrip('/')}/{path}",
        headers={
            "User-Agent": "okou-ios-ci",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
        },
    )
    # The signed artifact URL authenticates itself. Keep the GitHub token on
    # the original request, including when the artifact service redirects.
    req.add_unredirected_header("Authorization", "Bearer " + os.environ["GH_TOKEN"])
    opener = build_opener(HTTPSRedirect())
    for delay in (1, 2, 0):
        if output is not None:
            output.seek(0)
            output.truncate()
        try:
            with opener.open(req, timeout=timeout) as response:
                if output is None:
                    return response.read()
                shutil.copyfileobj(response, output, length=1024 * 1024)
                return None
        except HTTPError as exc:
            exc.close()
            if not delay or (exc.code != 429 and exc.code < 500):
                raise RuntimeError(f"GitHub returned HTTP {exc.code}") from None
        except (URLError, OSError, http.client.HTTPException) as exc:
            if not delay:
                raise RuntimeError(
                    f"GitHub transfer failed ({type(exc).__name__})"
                ) from None
        time.sleep(delay)


def request(path):
    return json.loads(github_api(path))


def stream_products(bundle, inputs, output):
    expected = {
        "product-identity": inputs / "product-identity",
        "product-toolchain.json": Path(os.environ["IOS_PRODUCT_TOOLCHAIN"]),
        "Package.resolved.before": inputs / "Package.resolved.before",
    }
    payload = "products.tar.zst"
    entries = bundle.namelist()
    if len(entries) != len(expected) + 1 or set(entries) != {*expected, payload}:
        raise ValueError("Unexpected product archive layout")
    # Do not write even a prefix of the executable products until all three
    # producer inputs match the independent files from this runner.
    for name, path in expected.items():
        if (
            bundle.getinfo(name).file_size != path.stat().st_size
            or bundle.read(name) != path.read_bytes()
        ):
            raise ValueError(f"Product input mismatch: {name}")
    print("Verified App test inputs, starting extraction", file=sys.stderr, flush=True)
    with bundle.open(payload) as source:
        shutil.copyfileobj(source, output, 1024 * 1024)


def receive_products(artifact, inputs, output):
    repo = os.environ["GITHUB_REPOSITORY"]
    with tempfile.TemporaryFile(dir=inputs) as archive:
        github_api(
            f"repos/{repo}/actions/artifacts/{int(artifact['id'])}/zip",
            output=archive,
            timeout=300,
        )
        if archive.tell() != artifact["size_in_bytes"]:
            raise ValueError("Downloaded product archive has an unexpected size")
        archive.seek(0)
        if (
            "sha256:" + hashlib.file_digest(archive, "sha256").hexdigest()
            != artifact["digest"]
        ):
            raise ValueError("Downloaded product archive digest does not match GitHub")
        archive.seek(0)
        with zipfile.ZipFile(archive) as bundle:
            stream_products(bundle, inputs, output)


def wait(kind):
    repo = os.environ["GITHUB_REPOSITORY"]
    run = os.environ["GITHUB_RUN_ID"]
    attempt = os.environ["GITHUB_RUN_ATTEMPT"]
    # PR metadata uses the branch tip; queue metadata uses the tested merge commit.
    run_head = os.environ["RUN_HEAD_SHA"]
    checkout = os.environ["GITHUB_SHA"]
    base = f"repos/{repo}/actions/runs/{run}"
    producer = "test-packages" if kind == "products" else "prepare-package-sources"
    name = (
        f"ios-ci-products-{checkout}-{attempt}"
        if kind == "products"
        else f"ios-package-sources-{checkout}"
    )
    params = urlencode({"name": name, "per_page": 100})
    deadline = time.monotonic() + (900 if kind == "products" else 300)
    while time.monotonic() < deadline:
        jobs = request(f"{base}/attempts/{attempt}/jobs?per_page=100")
        # Actions can briefly return null entries as jobs start.
        matching = [j for j in jobs["jobs"] if j and j["name"] == producer]
        if len(matching) > 1:
            raise ValueError("Ambiguous producer job")
        if matching:
            job = matching[0]
            if (
                job["head_sha"] != run_head
                or str(job["run_id"]) != run
                or str(job["run_attempt"]) != attempt
            ):
                raise ValueError("Producer identity does not match this run attempt")
            # Source artifacts keep their name across reruns. Wait for this attempt
            # to replace the previous upload before downloading by name.
            if kind == "sources" and job["conclusion"] != "success":
                if job["conclusion"] is not None:
                    raise ValueError(f"{producer} ended with {job['conclusion']}")
                time.sleep(5)
                continue
            items = request(f"{base}/artifacts?{params}")
            live = [
                a for a in items["artifacts"] if a["name"] == name and not a["expired"]
            ]
            if len(live) > 1:
                raise ValueError("Ambiguous input artifact")
            if live:
                origin = live[0]["workflow_run"]
                if str(origin["id"]) != run or origin["head_sha"] != run_head:
                    raise ValueError("Artifact identity does not match this run")
                print(
                    f"Receiving {name} from {producer}, artifact {live[0]['id']}",
                    file=sys.stderr,
                    flush=True,
                )
                return live[0]
            # Package tests run after the product upload and have their own gate.
            if job["conclusion"] not in (None, "success"):
                raise ValueError(
                    f"{producer} ended with {job['conclusion']} before publishing {kind}"
                )
        time.sleep(5)
    raise TimeoutError(f"{producer} did not publish {kind} before the wait limit")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("kind", choices=("sources", "products"))
    parser.add_argument("--product-inputs", type=Path)
    args = parser.parse_args()
    if args.product_inputs and args.kind != "products":
        parser.error("--product-inputs requires products")
    artifact = wait(args.kind)
    if args.product_inputs:
        receive_products(artifact, args.product_inputs, sys.stdout.buffer)
    else:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a") as out:
            out.write(f"name={artifact['name']}\n")
