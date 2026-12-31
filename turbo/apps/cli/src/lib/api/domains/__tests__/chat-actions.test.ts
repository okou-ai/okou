import { http, HttpResponse } from "msw";
import { expect, it, afterEach, beforeEach, vi } from "vitest";
import { server } from "../../../../mocks/server";
import { actionId, actionPath } from "../../../../test/fixtures/chat-actions";
import { requestChatAction } from "../chat-actions";

beforeEach(() => {
  vi.stubEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
  vi.stubEnv("OKOU_TOKEN", "test-token");
});
afterEach(() => {
  vi.unstubAllEnvs();
});

it.each([
  [403, ""],
  [201, "https://app.okou.ai/connectors/github/connect"],
  [201, "https://untrusted.example" + actionPath],
  [201, "https://app.okou.ai" + actionPath + "?duration=always"],
  [201, "https://app.okou.ai/actions/11111111-1111-4111-8111-111111111111"],
] as const)(
  "fails closed for an invalid action response %s %s",
  async (status, url) => {
    let calls = 0;
    server.use(
      http.post("https://api.okou.ai/api/chat/actions", () => {
        calls++;
        return HttpResponse.json(
          status === 201
            ? { url, actionId }
            : { error: { code: "FORBIDDEN", message: "Not available" } },
          { status },
        );
      }),
    );
    await expect(
      requestChatAction({
        actionType: "connector.connect",
        arguments: { connectorSlug: "github" },
      }),
    ).rejects.toThrow();
    expect(calls).toBe(1);
  },
);
