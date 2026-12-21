"""Check optimized Retrofit types and the native computer transport in the Release APK.

Usage: ANDROID_HOME=... python3 check-release-api.py APK MAPPING_TXT
Run after verifying the pair. Fail if the SDK cannot read the service or
a method is missing its typed Response or Call payload.
"""

import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile


SERVICES = (
    "ai.okou.android.api.generated.CanonicalApi",
    "ai.okou.android.api.generated.artifacts.ArtifactsApi",
    "ai.okou.android.api.generated.banking.BankingApi",
    "ai.okou.android.api.generated.browser.BrowserApi",
    "ai.okou.android.api.generated.connectors.ConnectorsApi",
    "ai.okou.android.api.generated.mail.MailApi",
    "ai.okou.android.api.generated.push.PushApi",
    "ai.okou.android.api.generated.remotedevices.RemoteDevicesApi",
    "ai.okou.android.api.generated.settings.SettingsApi",
    "ai.okou.android.api.generated.workflows.WorkflowsApi",
)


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
        raise ValueError(f"No {label} methods found in the Release APK")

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


def check_node(apk, analyzer):
    library = "libokou_node_android.so"
    with zipfile.ZipFile(apk) as package:
        entries = sorted(name for name in package.namelist()
                         if name.endswith((library, "libiroh_ffi.so")))
        if entries != [f"lib/{abi}/{library}" for abi in ("arm64-v8a", "armeabi-v7a")]:
            raise ValueError(f"Unexpected native computer libraries: {entries}")
        for entry in entries:
            info = package.getinfo(entry)
            print(f"{entry}: {info.file_size} bytes, {info.compress_size} compressed")
    for owner, signature in (
        ("ai.okou.android.remotedevices.NodeCall", "complete(J[B)V"),
        ("ai.okou.android.remotedevices.NodeTransport", "initialize(Ljava/lang/Object;)V"),
        ("org.rustls.platformverifier.CertificateVerifier", "verifyCertificateChain("),
    ):
        code = subprocess.check_output(
            [analyzer, "dex", "code", "--class", owner, apk], text=True
        )
        if signature not in code:
            raise ValueError(f"Missing Release JNI entry point {owner}.{signature}")


def main(apk, mapping, services=SERVICES):
    names = {}
    prefixes = tuple(f"{service} -> " for service in services) + (
        "retrofit2.Response -> ",
        "retrofit2.Call -> ",
        "retrofit2.http.",
    )
    with open(mapping, encoding="utf-8") as lines:
        for line in lines:
            if line.startswith(prefixes):
                original, target = line.strip().removesuffix(":").split(" -> ")
                names[original] = target

    missing = [service for service in services if service not in names]
    if missing:
        raise ValueError(
            "Missing generated Retrofit service in Release mapping: " + ", ".join(missing)
        )

    analyzer = Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/13114758/bin/apkanalyzer"
    for service in services:
        code = subprocess.check_output(
            [analyzer, "dex", "code", "--class", names[service], apk], text=True
        )
        check_signatures(code, names, service)


if __name__ == "__main__":
    main(*sys.argv[1:])
    check_node(sys.argv[1], Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/13114758/bin/apkanalyzer")
