import { http, HttpResponse } from "msw";
import { beforeEach, expect, it, vi } from "vitest";
import { server } from "../../../mocks/server";
import { createUsageCommand } from "../index";

const endpoint = "http://localhost:3000/api/usage/subscription-tokens";
const totals = {
  totalTokens: 120,
  inputTokens: 10,
  outputTokens: 20,
  cacheReadTokens: 80,
  cacheWriteTokens: 10,
  requests: 2,
};
const model = { modelKey: "gpt-6.3-astra", ...totals };
const usage = {
  period: { start: "2026-12-10T16:00:00Z", end: "2026-12-10T17:00:00Z" },
  timezone: "Asia/Shanghai",
  granularity: "hour",
  totals,
  models: [{ ...model, label: "GPT 6.3 Astra" }],
  buckets: [
    {
      bucketStart: "2026-12-10T16:00:00Z",
      bucketKey: "2026-12-11T00:00",
      label: "00:00",
      totalTokens: 120,
      requests: 2,
      byModel: [model],
    },
  ],
};
const log = vi.spyOn(console, "log").mockImplementation(() => {});

beforeEach(() => {
  vi.stubEnv("OKOU_TOKEN", "test-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
});

function run(...args: string[]) {
  return createUsageCommand().parseAsync(["node", "okou", ...args]);
}

it("shows today's totals, model and time breakdown in the runtime timezone by default", async () => {
  server.use(
    http.get(endpoint, ({ request }) => {
      const params = new URL(request.url).searchParams;
      expect(params.get("range")).toBe("today");
      expect(params.get("tz")).toBe(
        Intl.DateTimeFormat().resolvedOptions().timeZone,
      );
      return HttpResponse.json(usage);
    }),
  );
  await run();
  const output = log.mock.calls.flat().join("\n");
  expect(output).toContain("120 tokens across 2 requests");
  expect(output).toContain(
    "Input: 10  Output: 20  Cache read: 80  Cache write: 10",
  );
  expect(output).toContain("GPT 6.3 Astra: 120");
  expect(output).toContain("2026-12-11 00:00 to 2026-12-11 01:00");
  expect(output).toContain("2026-12-11 00:00  120");
});

it("passes the requested window and timezone and preserves per-model buckets in JSON", async () => {
  server.use(
    http.get(endpoint, ({ request }) => {
      expect(request.headers.get("authorization")).toBe("Bearer test-token");
      expect(Object.fromEntries(new URL(request.url).searchParams)).toEqual({
        range: "24h",
        tz: "Asia/Shanghai",
      });
      return HttpResponse.json(usage);
    }),
  );
  await run("--range", "24h", "--timezone", "Asia/Shanghai", "--json");
  expect(JSON.parse(log.mock.calls.flat().join("\n"))).toStrictEqual(usage);
});

it.each([
  [null, "No current billing period"],
  [usage.period, "No subscription usage recorded"],
] as const)("explains empty usage for period %j", async (period, message) => {
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        ...usage,
        period,
        granularity: "day",
        buckets: [],
        models: [],
        totals: {
          totalTokens: 0,
          requests: 0,
          inputTokens: 0,
          outputTokens: 0,
          cacheReadTokens: 0,
          cacheWriteTokens: 0,
        },
      });
    }),
  );
  await run("--range", "billingPeriod");
  expect(log.mock.calls.flat().join("\n")).toContain(message);
});

it("reports unavailable usage without returning fabricated totals", async () => {
  const error = vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("exit");
  });
  server.use(
    http.get(endpoint, () => {
      return HttpResponse.json(
        {
          error: { code: "NOT_FOUND", message: "Not found" },
        },
        { status: 404 },
      );
    }),
  );
  await expect(run("--json")).rejects.toThrow("exit");
  expect(error.mock.calls.flat().join("\n")).toContain(
    "unavailable in this workspace",
  );
  expect(log).not.toHaveBeenCalled();
});
