"""Check the shared Node transport before an Android Release APK can be signed."""

import os
from pathlib import Path
import subprocess
import sys
import zipfile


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


if __name__ == "__main__":
    analyzer = Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/13114758/bin/apkanalyzer"
    check_node(sys.argv[1], analyzer)
