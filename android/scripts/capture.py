#!/usr/bin/env python3
"""Run one committed recipe and collect its declared Test Storage PNGs and MP4s.

Run from the repository root. Outputs replace android/build/capture only.
The recipe inherits OKOU_CAPTURE_RUN_ID and uses run-capture-scenario.sh.
No production credentials are required. A failed recipe or incomplete bundle exits nonzero.
"""

import argparse
import hashlib
import html
import json
import os
from pathlib import Path
import re
import select
import shutil
import signal
import struct
import subprocess
import sys
import uuid
import zlib


ROOT = Path(__file__).resolve().parents[2]
RECIPES = ROOT / "android/capture"
OUTPUT = ROOT / "android/build/capture"
RAW = ROOT / "android/app/build/outputs/managed_device_android_test_additional_output"
SHA = re.compile(r"[0-9a-f]{40}")
CAPTURE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*\.(png|mp4)")


def confined(path, parent):
    resolved = path.resolve(strict=True)
    if not resolved.is_relative_to(parent) or resolved == parent:
        raise ValueError(f"Path must be inside {parent.relative_to(ROOT)}")
    return resolved


def capture_names(names):
    if not names or len(names) != len(set(names)) or any(not CAPTURE.fullmatch(n) for n in names):
        raise ValueError("Declare distinct required PNG or MP4 basenames")
    return names


def scenario_directory(value, names):
    capture_names(names)
    directory = confined(Path(value), RECIPES)
    source = confined(directory / "src", directory)
    if not source.is_dir():
        raise ValueError("Scenario has no src directory")
    return directory


def png_size(path):
    """Check PNG framing, CRCs and complete non-interlaced scanlines (no golden comparison)."""
    data = path.read_bytes()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError(f"Invalid PNG: {path.name}")
    offset, header, compressed, ended = 8, None, bytearray(), False
    while offset < len(data):
        if offset + 12 > len(data):
            raise ValueError("Truncated PNG chunk")
        size = struct.unpack_from(">I", data, offset)[0]
        kind = data[offset + 4:offset + 8]
        end = offset + size + 12
        if end > len(data):
            raise ValueError("Truncated PNG payload")
        payload = data[offset + 8:end - 4]
        if zlib.crc32(kind + payload) != struct.unpack_from(">I", data, end - 4)[0]:
            raise ValueError("PNG checksum mismatch")
        if header is None and kind != b"IHDR":
            raise ValueError("PNG header is missing")
        if kind == b"IHDR":
            if header is not None or size != 13:
                raise ValueError("Invalid PNG header")
            header = struct.unpack(">IIBBBBB", payload)
        elif kind == b"IDAT":
            compressed.extend(payload)
        elif kind == b"IEND":
            if size or end != len(data):
                raise ValueError("Invalid PNG end")
            ended = True
        offset = end
    if not ended or not header or not compressed:
        raise ValueError("Incomplete PNG")
    width, height, depth, color, compression, filtering, interlace = header
    channels = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}.get(color)
    if not width or not height or not channels or depth not in (1, 2, 4, 8, 16):
        raise ValueError("Invalid PNG dimensions/format")
    if compression or filtering or interlace:
        raise ValueError("Expected a non-interlaced device PNG")
    stride = (width * channels * depth + 7) // 8 + 1
    expected = stride * height
    decoder = zlib.decompressobj()
    pixels = decoder.decompress(compressed, expected + 1)
    if len(pixels) != expected or not decoder.eof or decoder.unused_data:
        raise ValueError("Incomplete PNG image data")
    if any(pixels[row * stride] > 4 for row in range(height)):
        raise ValueError("Invalid PNG scanline")
    return width, height


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def verify_capture(path, device, run_id):
    if device.get("runId") != run_id:
        raise ValueError("Capture device metadata differs from this run")
    if path.suffix == ".png":
        if (device.get("width"), device.get("height")) != png_size(path):
            raise ValueError(f"Capture dimensions disagree: {path.name}")
    else:
        # Android decodes the finalized MP4 before export. Bind that check to these exact bytes.
        for key in ("width", "height", "durationMs", "frames"):
            if type(device.get(key)) is not int or device[key] < (2 if key == "frames" else 1):
                raise ValueError(f"Invalid video {key}: {path.name}")
        with path.open("rb") as video:
            if video.read(8)[4:] != b"ftyp":
                raise ValueError(f"Invalid MP4: {path.name}")
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if device["sha256"] != digest.hexdigest():
        raise ValueError(f"Capture differs from device output: {path.name}")


def animation_scale(device):
    scale = device.get("animationDurationScale", 1)
    if type(scale) not in (int, float) or not 1 <= scale <= 20:
        raise ValueError("Invalid animation duration scale")
    return int(scale) if int(scale) == scale else scale


def collect_file(path, relative, metadata, run_id):
    verify_capture(path, metadata, run_id)
    destination = OUTPUT / relative
    destination.parent.mkdir(exist_ok=True)
    shutil.copyfile(path, destination)
    return {"file": relative, "device": metadata}


def review_card(relative, label):
    media = (f'<video controls preload="metadata" src="{relative}"></video>'
             if relative.endswith(".mp4") else f'<a href="{relative}"><img src="{relative}"></a>')
    return (f'<figure>{media}<figcaption><a href="{relative}">{html.escape(label)}</a>'
            '</figcaption></figure>')


def collect(names):
    names = capture_names(names)
    run_id = os.environ["OKOU_CAPTURE_RUN_ID"]
    bundle = {"runId": run_id, "images": [], "videos": []}
    cards = []
    for name in names:
        matches = []
        for path in RAW.rglob(name):
            metadata_path = path.with_name(name + ".json")
            if metadata_path.is_file():
                metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
                if metadata.get("runId") == run_id:
                    matches.append((path, metadata))
        if len(matches) != 1:
            raise ValueError(f"Expected exactly one current capture: {name}; found {len(matches)}")
        path, metadata = matches[0]
        group = "videos" if name.endswith(".mp4") else "images"
        capture = collect_file(path, f"{group}/{name}", metadata, run_id)
        bundle[group].append(capture)
        scale = animation_scale(metadata) if group == "videos" else 1
        if scale == 1:
            cards.append(review_card(capture["file"], name))
            continue
        companion = path.with_name(name + ".playback")
        timing = json.loads(path.with_name(name + ".playback.json").read_text(encoding="utf-8"))
        playback = collect_file(companion, f"playback/{path.stem}-{scale}x.mp4", timing, run_id)
        capture["playback"] = playback
        cards.append(review_card(capture["file"], f"{name} · Original ({scale}× animator duration)"))
        cards.append(review_card(playback["file"], f"{name} · {scale}× playback"))
    write_json(OUTPUT / "captures.json", bundle)
    (OUTPUT / "index.html").write_text(
        '<!doctype html><meta charset="utf-8"><title>Android Capture</title>'
        '<style>img,video{max-width:min(100%,420px);max-height:80vh}</style>'
        '<h1>Android Capture</h1><p><a href="run.json">Source and execution</a> · '
        '<a href="captures.json">Device metadata</a></p>' + "\n".join(cards), encoding="utf-8")


def verify_bundle(run_id):
    bundle = json.loads((OUTPUT / "captures.json").read_text(encoding="utf-8"))
    if bundle["runId"] != run_id or not (bundle["images"] or bundle["videos"]):
        raise ValueError("Recipe produced no current capture bundle")
    for group, suffix in (("images", ".png"), ("videos", ".mp4")):
        for capture in bundle[group]:
            path = confined(OUTPUT / capture["file"], OUTPUT / group)
            if path.suffix != suffix:
                raise ValueError(f"Unexpected capture type in {group}: {path.name}")
            verify_capture(path, capture["device"], run_id)
            if group == "videos":
                verify_playback(capture, path, run_id)


def verify_playback(capture, original, run_id):
    device = capture["device"]
    scale = animation_scale(device)
    if (scale > 1) != ("playback" in capture):
        raise ValueError(f"Unexpected or missing playback for {original.name}")
    if scale == 1:
        return
    playback = capture["playback"]
    path = confined(OUTPUT / playback["file"], OUTPUT / "playback")
    if path.name != f"{original.stem}-{scale}x.mp4":
        raise ValueError(f"Unexpected playback path for {original.name}")
    timing = playback["device"]
    verify_capture(path, timing, run_id)
    # MediaMetadataRetriever rounds both durations to milliseconds.
    if (timing.get("playbackSpeed") != scale or
            any(timing[key] != device[key] for key in ("width", "height", "frames")) or
            abs(timing["durationMs"] - device["durationMs"] / scale) > 1):
        raise ValueError(f"Playback differs from recording: {original.name}")


def execute(args):
    if not SHA.fullmatch(args.commit) or not SHA.fullmatch(args.driver):
        raise ValueError("Target and driver must be full lowercase commit SHAs")
    actual = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    if actual != args.commit:
        raise ValueError("Checked-out HEAD differs from requested commit")
    if subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT, text=True).strip():
        raise ValueError("Commit-addressed captures require a clean checkout")
    requested = Path(args.script)
    if requested.is_absolute() or ".." in requested.parts or requested.suffix != ".sh":
        raise ValueError("Select a repository-relative .sh recipe")
    script = confined(ROOT / requested, RECIPES)
    if not script.is_file():
        raise ValueError("Recipe is not a file")
    script_bytes = script.read_bytes()
    committed = subprocess.run(
        ["git", "cat-file", "blob", f"{actual}:{requested.as_posix()}"],
        cwd=ROOT, capture_output=True)
    if committed.returncode or committed.stdout != script_bytes:
        raise ValueError("Recipe must match a file stored in the requested commit")
    if OUTPUT.resolve() != OUTPUT:
        raise ValueError("Capture output directory must not be a symlink")
    if OUTPUT.exists():
        shutil.rmtree(OUTPUT)
    OUTPUT.mkdir(parents=True)
    run_id = uuid.uuid4().hex
    metadata = {"commitSha": actual, "driverSha": args.driver, "scriptPath": args.script,
                "scriptSha256": hashlib.sha256(script_bytes).hexdigest(), "runId": run_id,
                "status": "failed"}
    env = {**os.environ, "OKOU_CAPTURE_RUN_ID": run_id, "OKOU_CAPTURE_OUTPUT_DIR": str(OUTPUT)}
    process = None
    def interrupt(*_):
        raise KeyboardInterrupt()

    # The shell can redirect stdout or pipe it through tee. Keep a separate descriptor
    # open until the recipe and native runner have both exited, including worker cleanup.
    finished, alive = os.pipe()
    previous = signal.signal(signal.SIGTERM, interrupt)
    try:
        with (OUTPUT / "recipe.log").open("wb") as log:
            process = subprocess.Popen(["bash", str(script)], cwd=ROOT, env=env,
                                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                       start_new_session=True, pass_fds=(alive,))
            for line in process.stdout:
                log.write(line)
                sys.stdout.buffer.write(line)
                sys.stdout.buffer.flush()
            code = process.wait()
        metadata["recipeExitCode"] = code
        if code:
            return code if code > 0 else 128 - code
        verify_bundle(run_id)
        metadata["status"] = "success"
        return 0
    except (ValueError, OSError, KeyError, zlib.error) as error:
        metadata["error"] = str(error)
        raise
    finally:
        signal.signal(signal.SIGTERM, previous)
        os.close(alive)
        try:
            if process is not None:
                process.stdout.close()
                try:
                    os.killpg(process.pid, signal.SIGTERM)
                    select.select([finished], [], [], 10)
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    # The group may already be gone at either signal.
                    pass
                process.wait()
        finally:
            os.close(finished)
            write_json(OUTPUT / "run.json", metadata)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    run = commands.add_parser("run")
    for name in ("commit", "driver", "script"):
        run.add_argument("--" + name, required=True)
    validate = commands.add_parser("validate")
    validate.add_argument("directory")
    validate.add_argument("captures", nargs="+")
    gather = commands.add_parser("collect")
    gather.add_argument("captures", nargs="+")
    args = parser.parse_args()
    try:
        if args.command == "run":
            return execute(args)
        if args.command == "validate":
            print(scenario_directory(args.directory, args.captures))
        else:
            collect(args.captures)
        return 0
    except (ValueError, OSError, KeyError, zlib.error) as error:
        print(f"Capture failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
