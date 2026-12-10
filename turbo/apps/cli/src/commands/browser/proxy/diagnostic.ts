import { randomUUID } from "node:crypto";
import { rename, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { uuid } from "zod";
import { decodeSandboxTokenPayload } from "../../../lib/api/sandbox-token";
import type { TimedProxyExit } from "../proxy-exit";

function recordPath(): string | undefined {
  // Tool shells share the Run token with their Guest tasks. They need not
  // inherit the agent process's separate OKOU_RUN_ID environment variable.
  const run = uuid().safeParse(decodeSandboxTokenPayload()?.runId);
  if (run.success) {
    return join(tmpdir(), `okou-browser-proxy-exit-${run.data}.json`);
  }
  return undefined;
}

export async function writeProxyDiagnostic(
  instanceId: string,
  exit: TimedProxyExit,
): Promise<void> {
  const path = recordPath();
  if (!path) return;
  const staged = `${path}.${randomUUID()}`;
  try {
    await writeFile(staged, JSON.stringify({ ...exit, instanceId }), {
      flag: "wx",
      mode: 0o600,
    });
    await rename(staged, path);
  } catch {
    await rm(staged, { force: true }).catch(() => {});
  }
}
