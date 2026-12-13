"""Check the generic response types Retrofit reads from the optimized APK.

Usage: ANDROID_HOME=... python3 check-release-api.py APK MAPPING_TXT
Run after verifying the pair. Fail if the SDK cannot read the service or
a method is missing its typed Response or Call payload.
"""

import os
from pathlib import Path
import re
import subprocess
import sys


def check_signatures(code, response, call):
    # apkanalyzer prints the DEX Signature annotation as split smali strings.
    methods = re.split(r"^\.method ", code, flags=re.M)[1:]
    if not methods:
        raise ValueError("No CanonicalApi methods found in the Release APK")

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
            route = re.search(r'value = "(/[^"]+)"', method)
            invalid.append(route[1] if route else method.splitlines()[0])

    if invalid:
        raise ValueError("Missing or erased Retrofit response type in " + ", ".join(invalid))
    print(f"Verified {len(methods)} optimized CanonicalApi signatures")


def main(apk, mapping):
    service = "ai.okou.android.api.generated.CanonicalApi"
    names = {}
    prefixes = (service + " -> ", "retrofit2.Response -> ", "retrofit2.Call -> ")
    with open(mapping, encoding="utf-8") as lines:
        for line in lines:
            if line.startswith(prefixes):
                original, target = line.strip().removesuffix(":").split(" -> ")
                names[original] = target

    analyzer = Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/13114758/bin/apkanalyzer"
    code = subprocess.check_output(
        [analyzer, "dex", "code", "--class", names[service], apk], text=True
    )
    check_signatures(code, names["retrofit2.Response"].replace(".", "/"),
                     names["retrofit2.Call"].replace(".", "/"))


if __name__ == "__main__":
    main(*sys.argv[1:])
