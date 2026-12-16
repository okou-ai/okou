"""Run the native staging CLI with 64 KiB chunks for cancellation tests."""

import importlib.util
import sys
from pathlib import Path

path = Path(__file__).resolve().parents[2] / "runner/run-native-test.py"
spec = importlib.util.spec_from_file_location("run_native_test", path)
staging = importlib.util.module_from_spec(spec)
spec.loader.exec_module(staging)
staging.CHUNK_SIZE = 64 * 1024
sys.exit(staging.main())
