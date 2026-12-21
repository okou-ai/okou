import assert from "node:assert/strict";
import { test } from "node:test";
import "../src/__tests__/global-setup-env.ts";
import {
  gzipRunnerDispatchBody,
  runnerDispatchEncoding,
} from "../src/signals/external/runner-ingress.ts";

test("selects gzip encoding starting at 16 KiB and skips non-shrinking payloads", async () => {
  assert.equal(runnerDispatchEncoding(16 * 1024 - 1), "identity");
  assert.equal(runnerDispatchEncoding(16 * 1024), "gzip");
  const tiny = await gzipRunnerDispatchBody("tiny", 4);
  assert.equal(tiny.bytes, undefined);
});
