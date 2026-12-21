import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { parseChatOptionsActionUrlParts } from "@okouai/api-contracts/validators/chat-options";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, expect, it, vi } from "vitest";

import { server } from "../../../mocks/server";
import { chatCommand } from "../index";

const threadId = "550e8400-e29b-41d4-a716-446655440001";
const spec = {
  title: "Report structure",
  note: "Highlighted parts adapt to your source data.",
  options: [
    {
      id: "executive",
      label: "Executive brief",
      description: "Lead with conclusions and key metrics.",
      preview:
        "**{{Title}}**\n\n- Key takeaway: {{Main finding}}\n- Next step: {{Recommended action}}",
    },
    {
      id: "deep-dive",
      label: "Deep dive",
      preview: "1. Context\n2. {{Detailed analysis}}\n3. Recommendations",
    },
  ],
  actions: [
    {
      type: "prefill",
      label: "Adjust this plan",
      text: "For {{option}}, please adjust: ",
    },
    { type: "confirm", label: "Generate report" },
  ],
};

let tempDir: string | undefined;

function mockForms(enabled: boolean) {
  server.use(
    http.get(
      "http://localhost:3000/api/feature-switches/enabled",
      ({ request }) => {
        expect(request.headers.get("authorization")).toBe("Bearer test-token");
        return HttpResponse.json({
          enabled: enabled ? [FeatureSwitchKey.ChatForms] : [],
        });
      },
    ),
  );
}

function runOptions(args: string[]) {
  return chatCommand.parseAsync(["options", ...args], { from: "user" });
}

beforeEach(() => {
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  vi.stubEnv("OKOU_TOKEN", "test-token");
  vi.stubEnv("OKOU_CHAT_THREAD_ID", threadId);
  vi.stubEnv("OKOU_CURRENT_INTEGRATION", "web");
  vi.spyOn(console, "log").mockImplementation(() => {});
  vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("command exited");
  });
});

afterEach(() => {
  if (tempDir) {
    rmSync(tempDir, { recursive: true, force: true });
    tempDir = undefined;
  }
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
});

it("checks direct options support without generating a link or request ID", async () => {
  mockForms(true);
  await runOptions(["--json"]);
  expect(console.log).toHaveBeenCalledOnce();
  expect(
    JSON.parse(String(vi.mocked(console.log).mock.calls[0]?.[0])),
  ).toStrictEqual({
    status: "ok",
    format: "okou-options",
    nextStep: expect.stringContaining("okou-options"),
  });
});

it("rejects a direct options check when chat forms are disabled", async () => {
  mockForms(false);
  await expect(runOptions([])).rejects.toThrow("command exited");
  expect(console.log).not.toHaveBeenCalled();
});

it("prints a validated options card link bound to the current chat with --spec --json", async () => {
  mockForms(true);
  await runOptions(["--spec", JSON.stringify(spec), "--json"]);

  expect(console.log).toHaveBeenCalledOnce();
  const result = JSON.parse(String(vi.mocked(console.log).mock.calls[0]?.[0]));
  expect(result.status).toBe("ok");
  const url = new URL(result.actionUrl);
  expect(url.origin).toBe("https://app.okou.ai");
  expect(parseChatOptionsActionUrlParts(url, url.href)).toMatchObject({
    threadId,
    requestId: result.requestId,
    payload: { v: 1, ...spec },
  });
});

it("reads the options spec from --spec-file and outputs actionUrl on its own line", async () => {
  mockForms(true);
  tempDir = mkdtempSync(join(tmpdir(), "okou-chat-options-"));
  const filePath = join(tempDir, "spec.json");
  writeFileSync(filePath, JSON.stringify(spec), "utf8");

  await runOptions(["--spec-file", filePath]);

  const firstLine = String(vi.mocked(console.log).mock.calls[0]?.[0]);
  const url = new URL(firstLine);
  expect(parseChatOptionsActionUrlParts(url, url.href)).toMatchObject({
    threadId,
    payload: { v: 1, ...spec },
  });
});

it("keeps options card generation disabled until chatForms is enabled", async () => {
  mockForms(false);
  await expect(
    runOptions(["--spec", JSON.stringify(spec), "--json"]),
  ).rejects.toThrow("command exited");
  expect(console.log).not.toHaveBeenCalled();
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("not enabled"),
  );
});

it("keeps the options command out of external channels", async () => {
  vi.stubEnv("OKOU_CURRENT_INTEGRATION", "slack");
  await expect(
    runOptions(["--spec", JSON.stringify(spec), "--json"]),
  ).rejects.toThrow("command exited");
  expect(console.log).not.toHaveBeenCalled();
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("Web chat"),
  );
});

it("rejects specs missing a confirm action, blank prefill text, or extra fields", async () => {
  mockForms(true);
  await expect(
    runOptions([
      "--spec",
      JSON.stringify({
        ...spec,
        actions: [
          { type: "prefill", label: "Only prefill", text: "Adjust {{option}}" },
        ],
      }),
      "--json",
    ]),
  ).rejects.toThrow("command exited");
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("confirm"),
  );

  vi.mocked(console.error).mockClear();
  await expect(
    runOptions([
      "--spec",
      JSON.stringify({
        ...spec,
        actions: [
          { type: "prefill", label: "Adjust this plan", text: "   " },
          { type: "confirm", label: "Generate report" },
        ],
      }),
      "--json",
    ]),
  ).rejects.toThrow("command exited");
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("Invalid options spec"),
  );

  vi.mocked(console.error).mockClear();
  await expect(
    runOptions([
      "--spec",
      JSON.stringify({ ...spec, recommended: "executive" }),
      "--json",
    ]),
  ).rejects.toThrow("command exited");
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("Invalid options spec"),
  );
});
