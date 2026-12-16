import { beforeEach } from "vitest";
import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { getApiTestMocks } from "../../../../__tests__/mocks";
import { server } from "../../../../mocks/server";

export function setupResendHttp() {
  let requests: unknown[];
  beforeEach(() => {
    requests = [];
  });
  function acceptEmails() {
    const emails = requests;
    getApiTestMocks().resend.useRealClient.mockReturnValue(true);
    server.use(
      http.post("https://api.resend.com/emails", async ({ request }) => {
        if (request.headers.get("authorization") !== "Bearer test-resend-key") {
          return HttpResponse.json(
            { message: "Invalid API key" },
            { status: 401 },
          );
        }
        emails.push(await request.json());
        return HttpResponse.json({ id: randomUUID() });
      }),
    );
    return emails;
  }
  return {
    acceptEmails,
    deliveries: () => {
      return requests;
    },
  };
}
