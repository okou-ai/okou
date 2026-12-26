import { execFile } from "node:child_process";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { beforeAll, describe, expect, it } from "vitest";

const scenarios = [
  "slow-32-stdout",
  "slow-64-stdout",
  "slow-32-stderr",
  "slow-64-stderr",
  "slow-32-mixed",
  "slow-64-mixed",
  "exit",
  "quiet",
  "abort",
  "timeout",
  "flush-abort",
  "flush-timeout",
  "open-error",
  "write-error",
  "premature-close",
  "spawn-error",
  "semantics",
  "compatibility",
  "accumulator",
  "drain-abort",
  "flush-write-error",
];

describe("installed official Pi Bash spool contract", () => {
  // Each scenario patches Node built-ins in a fresh process. Share only compiled code.
  let compileCacheDir: string;
  beforeAll(async () => {
    compileCacheDir = await mkdtemp(join(tmpdir(), "pi-bash-spool-compile-"));
    return () => {
      return rm(compileCacheDir, { recursive: true, force: true });
    };
  });

  it.each(scenarios)(
    "%s",
    async (scenario) => {
      const { stdout, stderr } = await promisify(execFile)(
        process.execPath,
        [
          fileURLToPath(
            new URL("./test-fixtures/bash-spool.mjs", import.meta.url),
          ),
          scenario,
        ],
        {
          env: { ...process.env, NODE_COMPILE_CACHE: compileCacheDir },
          timeout: 30_000,
          killSignal: "SIGKILL",
          maxBuffer: 1024 * 1024,
        },
      );
      expect(stderr).toBe("");
      expect(stdout).toContain(`"scenario":"${scenario}"`);
    },
    35_000,
  );
});
