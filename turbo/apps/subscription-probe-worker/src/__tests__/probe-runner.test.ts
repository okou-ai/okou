import { chmod, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import {
  consumeCodexResetCredit,
  parseAntigravityUsageOutput,
  parseClaudeUsagePayload,
  parseCodexRateLimitsResult,
  probeAntigravityUsage,
  probeClaudeCodeUsage,
  probeCodexUsage,
} from "../../container/probe-runner.mjs";

const tempDirs: string[] = [];

async function writeFakeCli(name: string, script: string): Promise<string> {
  const dir = await mkdtemp(join(tmpdir(), "okou-probe-test-"));
  tempDirs.push(dir);
  const binPath = join(dir, name);
  await writeFile(binPath, script, { mode: 0o755 });
  await chmod(binPath, 0o755);
  return binPath;
}

afterEach(async () => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir) {
      await rm(dir, { recursive: true, force: true });
    }
  }
});

describe("probe-runner parsers and CLI drivers", () => {
  it("parses agy usage --json output and selects Gemini buckets", () => {
    const stdout = JSON.stringify({
      status: "SUCCESS",
      command: {
        name: "usage",
        data: {
          groups: [
            {
              name: "Gemini Models",
              buckets: [
                {
                  id: "gemini-weekly",
                  window: "weekly",
                  remaining_fraction: 0.527,
                  reset_time: "2026-12-13T14:39:11Z",
                },
                {
                  id: "gemini-5h",
                  window: "5h",
                  remaining_fraction: 0.956,
                  reset_time: "2026-12-09T07:39:11Z",
                },
              ],
            },
            {
              name: "Claude and GPT models",
              buckets: [
                {
                  id: "3p-weekly",
                  window: "weekly",
                  remaining_fraction: 0.1,
                  reset_time: "1970-01-01T00:00:00Z",
                },
              ],
            },
          ],
        },
      },
    });

    expect(parseAntigravityUsageOutput(stdout)).toEqual({
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: "2026-12-13T14:39:11.000Z",
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 4.4,
          remainingPercent: 95.6,
          resetAt: "2026-12-09T07:39:11.000Z",
          windowSeconds: 18000,
        },
        weekly: {
          usedPercent: 47.3,
          remainingPercent: 52.7,
          resetAt: "2026-12-13T14:39:11.000Z",
          windowSeconds: 604800,
        },
      },
    });
  });

  it("executes agy CLI with ephemeral HOME and writes antigravity-oauth-token", async () => {
    const fakeAgy = await writeFakeCli(
      "agy",
      `#!/usr/bin/env node
const fs = require("node:fs");
const path = require("node:path");
const tokenPath = path.join(process.env.HOME, ".gemini", "antigravity-cli", "antigravity-oauth-token");
const token = JSON.parse(fs.readFileSync(tokenPath, "utf8"));
if (token.access_token !== "ya29.real-token") process.exit(2);
if (token.refresh_token === "real-refresh") process.exit(3);
process.stdout.write(JSON.stringify({
  command: {
    name: "usage",
    data: {
      groups: [{
        name: "Gemini Models",
        buckets: [{
          id: "gemini-5h",
          window: "5h",
          remaining_fraction: 0.8,
          reset_time: "2026-12-09T12:00:00Z"
        }]
      }]
    }
  }
}));
`,
    );

    const res = await probeAntigravityUsage(
      { accessToken: "ya29.real-token" },
      { agyBin: fakeAgy, timeoutMs: 5000 },
    );

    expect(res).toEqual({
      status: "ok",
      snapshot: {
        subscriptionResetPeriod: "5-hour window",
        subscriptionNextResetAt: "2026-12-09T12:00:00.000Z",
        subscriptionUsage: {
          fiveHour: {
            usedPercent: 20,
            remainingPercent: 80,
            resetAt: "2026-12-09T12:00:00.000Z",
            windowSeconds: 18000,
          },
          weekly: null,
        },
      },
    });
  });

  it("executes claude CLI with CLAUDE_CODE_OAUTH_SCOPES and get_usage control_request", async () => {
    const fakeClaude = await writeFakeCli(
      "claude",
      `#!/usr/bin/env node
const readline = require("node:readline");
if (process.env.CLAUDE_CODE_OAUTH_TOKEN !== "sk-ant-oat01-real") process.exit(2);
if (!String(process.env.CLAUDE_CODE_OAUTH_SCOPES || "").includes("user:profile")) process.exit(3);
const rl = readline.createInterface({ input: process.stdin });
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.request.subtype === "initialize") {
    process.stdout.write(JSON.stringify({
      type: "control_response",
      response: {
        subtype: "success",
        request_id: msg.request_id,
        response: { account: { email: "dev@example.com", organization: "Example Org" } }
      }
    }) + "\\n");
  } else if (msg.request.subtype === "get_usage") {
    process.stdout.write(JSON.stringify({
      type: "control_response",
      response: {
        subtype: "success",
        request_id: msg.request_id,
        response: {
          subscription_type: "max_20x",
          rate_limits_available: true,
          rate_limits: {
            five_hour: { utilization: 15, resets_at: "2026-12-09T10:00:00Z" },
            seven_day: { utilization: 32, resets_at: "2026-12-14T00:00:00Z" }
          }
        }
      }
    }) + "\\n");
  }
});
`,
    );

    const res = await probeClaudeCodeUsage(
      { accessToken: "sk-ant-oat01-real" },
      { claudeBin: fakeClaude, timeoutMs: 5000 },
    );

    expect(res).toEqual({
      status: "ok",
      snapshot: {
        accountEmail: "dev@example.com",
        workspaceName: "Example Org",
        planType: "ultra",
        subscriptionResetPeriod: "weekly",
        subscriptionNextResetAt: "2026-12-14T00:00:00.000Z",
        subscriptionUsage: {
          fiveHour: {
            usedPercent: 15,
            remainingPercent: 85,
            resetAt: "2026-12-09T10:00:00.000Z",
            windowSeconds: 18000,
          },
          weekly: {
            usedPercent: 32,
            remainingPercent: 68,
            resetAt: "2026-12-14T00:00:00.000Z",
            windowSeconds: 604800,
          },
        },
      },
    });
  });

  it("parses Claude usage fallback shapes cleanly", () => {
    expect(
      parseClaudeUsagePayload(null, {
        subscription_type: "pro",
        rate_limits: {
          five_hour: {
            remaining_percentage: 70,
            resets_at: "2026-12-09T12:00:00Z",
          },
        },
      }),
    ).toEqual({
      planType: "pro",
      subscriptionResetPeriod: "5-hour window",
      subscriptionNextResetAt: "2026-12-09T12:00:00.000Z",
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 30,
          remainingPercent: 70,
          resetAt: "2026-12-09T12:00:00.000Z",
          windowSeconds: 18000,
        },
        weekly: null,
      },
    });
  });

  it("executes codex app-server account/rateLimits/read and reset credit consume", async () => {
    const fakeCodex = await writeFakeCli(
      "codex",
      `#!/usr/bin/env node
const fs = require("node:fs");
const path = require("node:path");
const readline = require("node:readline");
const auth = JSON.parse(fs.readFileSync(path.join(process.env.CODEX_HOME, "auth.json"), "utf8"));
if (auth.tokens.access_token !== "codex-access") process.exit(2);
if (auth.tokens.account_id !== "acct_42") process.exit(3);
if (process.env.CODEX_REFRESH_TOKEN_URL_OVERRIDE !== "http://127.0.0.1:1/blocked") process.exit(4);
const rl = readline.createInterface({ input: process.stdin });
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    process.stdout.write(JSON.stringify({ id: msg.id, result: {} }) + "\\n");
  } else if (msg.method === "account/rateLimits/read") {
    process.stdout.write(JSON.stringify({
      id: msg.id,
      result: {
        rateLimits: {
          planType: "pro",
          primary: { usedPercent: 12, windowDurationMins: 300, resetsAt: 1796810400 },
          secondary: { usedPercent: 45, windowDurationMins: 10080, resetsAt: 1797206400 },
          credits: { hasCredits: true, unlimited: false, balance: "12.5" }
        },
        rateLimitResetCredits: {
          availableCount: 2,
          credits: [
            { id: "c1", status: "available", grantedAt: 1796000000, expiresAt: 1893456000, resetType: "codexRateLimits" }
          ]
        }
      }
    }) + "\\n");
  } else if (msg.method === "account/rateLimitResetCredit/consume") {
    if (msg.params.idempotencyKey !== "idem-xyz") process.exit(5);
    process.stdout.write(JSON.stringify({ id: msg.id, result: { outcome: "reset" } }) + "\\n");
  }
});
`,
    );

    const usageRes = await probeCodexUsage(
      { accessToken: "codex-access", accountId: "acct_42" },
      { codexBin: fakeCodex, timeoutMs: 5000 },
    );
    expect(usageRes.status).toBe("ok");
    if (usageRes.status === "ok") {
      expect(usageRes.snapshot.planType).toBe("pro");
      expect(usageRes.snapshot.subscriptionCredits).toEqual({
        unlimited: false,
        balance: 12.5,
      });
      expect(usageRes.snapshot.subscriptionResetCredits).toBe(2);
      expect(usageRes.snapshot.subscriptionResetCreditsNextExpiresAt).toBe(
        new Date(1893456000 * 1000).toISOString(),
      );
      expect(usageRes.snapshot.subscriptionUsage?.fiveHour?.usedPercent).toBe(
        12,
      );
      expect(usageRes.snapshot.subscriptionUsage?.weekly?.usedPercent).toBe(45);
    }

    const consumeRes = await consumeCodexResetCredit(
      {
        accessToken: "codex-access",
        accountId: "acct_42",
        idempotencyKey: "idem-xyz",
      },
      { codexBin: fakeCodex, timeoutMs: 5000 },
    );
    expect(consumeRes.status).toBe("ok");
    if (consumeRes.status === "ok") {
      expect(consumeRes.outcome).toBe("reset");
      expect(consumeRes.snapshot?.planType).toBe("pro");
    }
  });

  it("extracts email from Codex idToken JWT", () => {
    const header = Buffer.from(JSON.stringify({ alg: "RS256" })).toString(
      "base64url",
    );
    const payload = Buffer.from(
      JSON.stringify({ email: "user@okou.ai" }),
    ).toString("base64url");
    const snapshot = parseCodexRateLimitsResult(
      {
        rateLimits: {
          planType: "plus",
          primary: { usedPercent: 5, windowDurationMins: 300, resetsAt: null },
        },
      },
      `${header}.${payload}.sig`,
    );
    expect(snapshot?.accountEmail).toBe("user@okou.ai");
  });
});
