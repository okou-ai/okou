"""Check the Release APK's native ABIs and shared Node transport before signing."""

import os
from pathlib import Path
import subprocess
import sys
import zipfile


def check_node(apk, analyzer):
    library = "libokou_node_android.so"
    with zipfile.ZipFile(apk) as package:
        names = package.namelist()
        abis = {name.split("/")[1] for name in names if name.startswith("lib/") and name.endswith(".so")}
        if abis != {"arm64-v8a"}:
            raise ValueError(f"Unexpected Release APK ABIs: {sorted(abis)}")
        entries = [name for name in names if name.endswith((library, "libiroh_ffi.so"))]
        if entries != [f"lib/arm64-v8a/{library}"]:
            raise ValueError(f"Unexpected native computer libraries: {entries}")
        info = package.getinfo(entries[0])
        print(f"{info.filename}: {info.file_size} bytes, {info.compress_size} compressed")
    for owner, *signatures in (
        ("ai.okou.android.remotedevices.NodeCall", "complete(J[B)V"),
        ("ai.okou.android.remotedevices.NodeTransport", "initialize(Ljava/lang/Object;)V"),
        ("ai.okou.android.remotedevices.PhoneFileSession", "request(JJ)Ljava/lang/Object;"),
        (
            "ai.okou.android.remotedevices.PhoneFileTransfer",
            "begin([B)[B",
            "selectRange(JJ)I",
            "read()[B",
            "write([B)I",
            "cancel()V",
        ),
        ("org.rustls.platformverifier.CertificateVerifier", "verifyCertificateChain("),
    ):
        code = subprocess.check_output(
            [analyzer, "dex", "code", "--class", owner, apk], text=True
        )
        for signature in signatures:
            if signature not in code:
                raise ValueError(f"Missing Release JNI entry point {owner}.{signature}")


if __name__ == "__main__":
    analyzer = Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/17093898/bin/apkanalyzer"
    check_node(sys.argv[1], analyzer)
