import { mkdtemp, rm, writeFile as writeFileAsync } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import { readDaemonLogTail } from "../daemon";
describe("remote daemon diagnostics", () => {
  it("reads a bounded redacted tail from daemon.log for startup diagnostics", async ({
    onTestFinished,
  }) => {
    const workDir = await mkdtemp(join(tmpdir(), "daemon-"));
    onTestFinished(() => {
      return rm(workDir, { recursive: true, force: true });
    });
    const logPath = join(workDir, "daemon.log");
    const lines: string[] = [];
    for (let i = 1; i <= 25; i += 1) {
      lines.push(`line-${i}`);
    }
    lines.push(
      "connect failed wss://pipe.okou.site/v1/pipes/abc?role=client&sig=secret-token-123&exp=999",
    );
    await writeFileAsync(logPath, `${lines.join("\n")}\n`, "utf8");

    const tail = readDaemonLogTail(logPath);
    expect(tail).not.toContain("line-1\n");
    expect(tail).toContain("line-25");
    expect(tail).toContain("sig=[REDACTED]&exp=999");
    expect(tail).not.toContain("secret-token-123");
  });
});
