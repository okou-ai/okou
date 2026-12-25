"""Check the generic response types Retrofit reads from an optimized APK or Play AAB.

Usage: ANDROID_HOME=... python3 check-release-api.py PACKAGE MAPPING_TXT [--channel apk|play]
Run after verifying the pair. Fail if the SDK cannot read the service or
a method is missing its typed Response or Call payload.
"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile


BANKING_SERVICE = "ai.okou.android.api.generated.banking.BankingApi"

SERVICES = (
    "ai.okou.android.api.generated.CanonicalApi",
    "ai.okou.android.api.generated.artifacts.ArtifactsApi",
    BANKING_SERVICE,
    "ai.okou.android.api.generated.browser.BrowserApi",
    "ai.okou.android.api.generated.connectors.ConnectorsApi",
    "ai.okou.android.api.generated.mail.MailApi",
    "ai.okou.android.api.generated.push.PushApi",
    "ai.okou.android.api.generated.remotedevices.RemoteDevicesApi",
    "ai.okou.android.api.generated.settings.SettingsApi",
    "ai.okou.android.api.generated.workflows.WorkflowsApi",
)

PLAY_SERVICES = tuple(service for service in SERVICES if service != BANKING_SERVICE)


def route_label(method, http_annotations):
    # @GET, @POST, etc. store the path in value. @HTTP has separate method and path fields.
    annotations = re.findall(r"\.annotation runtime L([^;]+);(.*?)\.end annotation", method, re.S)
    for name, fields in annotations:
        path = re.search(r'(?:value|path) = "(/[^"]+)"', fields)
        if path and name in http_annotations:
            verb = re.search(r'method = "([A-Z]+)"', fields)
            return f"{verb[1] if verb else http_annotations[name]} {path[1]}"
    return method.splitlines()[0]


def check_signatures(code, names, service="ai.okou.android.api.generated.CanonicalApi"):
    label = service.rsplit(".", 1)[-1]
    # apkanalyzer prints the DEX Signature annotation as split smali strings.
    methods = re.split(r"^\.method ", code, flags=re.M)[1:]
    if not methods:
        raise ValueError(f"No {label} methods found in the Release package")

    response = names["retrofit2.Response"].replace(".", "/")
    call = names["retrofit2.Call"].replace(".", "/")
    http_annotations = {
        target.replace(".", "/"): original.removeprefix("retrofit2.http.")
        for original, target in names.items() if original.startswith("retrofit2.http.")
    }
    # Raw collections and unbounded wildcards (*) also lose the element
    # serializer. Parameterized collections have '<' instead of ';' here.
    erased = ("Ljava/lang/Object;", "Ljava/util/List;", "Ljava/util/Map;", "*")
    invalid = []
    for method in methods:
        annotation = re.search(
            r"\.annotation system Ldalvik/annotation/Signature;(.*?)\.end annotation", method, re.S
        )
        signature = "".join(re.findall(r'"([^"]*)"', annotation[1])) if annotation else ""
        # A suspend method returns Object. Its actual response is inside
        # Continuation<? super Response<T>>. Binary reads return Call<T> directly.
        args, _, result = signature.partition(")")
        payload = args.partition(f"L{response}<")[2]
        if result.startswith(f"L{call}<"):
            payload = result.removeprefix(f"L{call}<")
        if not payload.startswith("L") or any(marker in payload for marker in erased):
            invalid.append(route_label(method, http_annotations))

    if invalid:
        raise ValueError(
            f"Missing or erased Retrofit response type in {label}: " + ", ".join(invalid)
        )
    print(f"Verified {len(methods)} optimized {label} signatures")
    return len(methods)


@contextmanager
def dex_apk_target(package):
    path = Path(package)
    if path.suffix != ".aab":
        yield str(package)
        return
    with tempfile.TemporaryDirectory(prefix="okou-aab-dex-") as directory:
        dex_apk = Path(directory) / "base-dex.apk"
        dex_entries = 0
        with zipfile.ZipFile(path) as bundle, zipfile.ZipFile(dex_apk, "w") as out:
            for name in sorted(bundle.namelist()):
                if re.fullmatch(r"base/dex/classes\d*\.dex", name):
                    out.writestr(name.removeprefix("base/dex/"), bundle.read(name))
                    dex_entries += 1
        if not dex_entries:
            raise ValueError(f"No base/dex/classes*.dex entries found in {path.name}")
        yield str(dex_apk)


def main(apk, mapping, services=None, *, channel="apk"):
    if channel not in ("apk", "play"):
        raise ValueError(f"Unsupported Android release channel: {channel}")
    expected_services = services if services is not None else (PLAY_SERVICES if channel == "play" else SERVICES)
    forbidden = (BANKING_SERVICE,) if channel == "play" and services is None else ()

    names = {}
    prefixes = tuple(f"{service} -> " for service in (*expected_services, *forbidden)) + (
        "retrofit2.Response -> ",
        "retrofit2.Call -> ",
        "retrofit2.http.",
    )
    with open(mapping, encoding="utf-8") as lines:
        for line in lines:
            if line.startswith(prefixes):
                original, target = line.strip().removesuffix(":").split(" -> ")
                names[original] = target

    leaked = [service for service in forbidden if service in names]
    if leaked:
        raise ValueError(
            "Unexpected Play-excluded Retrofit service in Play mapping: " + ", ".join(leaked)
        )
    missing = [service for service in expected_services if service not in names]
    if missing:
        raise ValueError(
            "Missing generated Retrofit service in Release mapping: " + ", ".join(missing)
        )

    analyzer = Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/17093898/bin/apkanalyzer"
    with dex_apk_target(apk) as target:
        def inspect_service(service):
            return subprocess.check_output(
                [analyzer, "dex", "code", "--class", names[service], target], text=True
            )

        max_workers = max(1, min(4, len(expected_services)))
        with ThreadPoolExecutor(max_workers=max_workers) as executor:
            futures = [(service, executor.submit(inspect_service, service)) for service in expected_services]
            for service, future in futures:
                check_signatures(future.result(), names, service)


def cli(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package")
    parser.add_argument("mapping")
    parser.add_argument("--channel", choices=("apk", "play"), default="apk")
    args = parser.parse_args(argv)
    main(args.package, args.mapping, channel=args.channel)


if __name__ == "__main__":
    cli()
