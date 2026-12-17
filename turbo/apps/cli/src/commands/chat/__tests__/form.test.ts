import { parseElicitationActionUrlParts } from "@okouai/api-contracts/validators/mcp-elicitation";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, expect, it, vi } from "vitest";

import { server } from "../../../mocks/server";
import { chatCommand } from "../index";

const threadId = "550e8400-e29b-41d4-a716-446655440001";
const schema = {
  type: "object",
  properties: {
    audience: { type: "string", enum: ["Design", "Engineering"] },
    pages: { type: "integer", minimum: 1, maximum: 10 },
  },
  required: ["audience"],
};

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

function form(input = JSON.stringify(schema)) {
  return chatCommand.parseAsync(
    ["form", "--message", "Who is this for?", "--schema", input, "--json"],
    { from: "user" },
  );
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
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
});

it("prints a validated form link bound to the current chat", async () => {
  mockForms(true);
  await form();
  expect(console.log).toHaveBeenCalledOnce();
  const result = JSON.parse(String(vi.mocked(console.log).mock.calls[0]?.[0]));
  const url = new URL(result.actionUrl);
  expect(url.origin).toBe("https://app.okou.ai");
  expect(parseElicitationActionUrlParts(url, url.href)).toMatchObject({
    threadId,
    requestId: result.elicitationId,
    payload: { v: 1, message: "Who is this for?", requestedSchema: schema },
  });
});

it("keeps form generation disabled until the member opts in", async () => {
  mockForms(false);
  await expect(form()).rejects.toThrow("command exited");
  expect(console.log).not.toHaveBeenCalled();
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("not enabled"),
  );
});

it("keeps the form command out of external channels", async () => {
  vi.stubEnv("OKOU_CURRENT_INTEGRATION", "slack");
  await expect(form()).rejects.toThrow("command exited");
  expect(console.log).not.toHaveBeenCalled();
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("Web chat"),
  );
});

it("rejects a schema with an undefined required field", async () => {
  mockForms(true);
  await expect(
    form(JSON.stringify({ ...schema, required: ["unknown"] })),
  ).rejects.toThrow("command exited");
  expect(console.error).toHaveBeenCalledWith(
    expect.stringContaining("unknown"),
  );
  expect(console.log).not.toHaveBeenCalled();
});
