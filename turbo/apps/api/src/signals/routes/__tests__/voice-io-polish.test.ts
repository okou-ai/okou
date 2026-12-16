import { voiceIoPolishSegmentsContract } from "@okouai/api-contracts/contracts/voice-io-polish";
import { http, HttpResponse } from "msw";

import { setupApp } from "../../../__tests__/test-helpers";
import { accept, testContext } from "../../../__tests__/test-context";
import { server } from "../../../mocks/server";
import { voiceIoPolishRoutes } from "../voice-io-polish";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  OPENROUTER_URL,
  openRouterTextRequestSchema,
  openRouterTextResponse,
} from "./helpers/openrouter";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function api() {
  return setupApp({ context, routes: voiceIoPolishRoutes })(
    voiceIoPolishSegmentsContract,
  );
}

async function onboardedAdmin(): Promise<ApiTestUser> {
  const admin = bdd.user();
  bdd.acceptStorageWrites();
  await bdd.completeOnboarding(admin);
  return admin;
}

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return api();
}

/** Serve each OpenRouter response in order and record the requests. */
function routerReplies(...replies: (() => Response)[]) {
  const requests: { url: string; body: unknown }[] = [];
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      requests.push({ url: request.url, body: await request.json() });
      const reply = replies[requests.length - 1];
      if (!reply) {
        throw new Error("Unexpected OpenRouter generation request");
      }
      return reply();
    }),
  );
  return requests;
}

const segments = Object.freeze([
  "um ship the nebula release Friday",
  "no Monday",
]);

function expectMergedRequest(requests: { url: string; body: unknown }[]) {
  expect(requests).toHaveLength(1);
  const sent = openRouterTextRequestSchema.parse(requests[0]?.body);
  expect(sent.model).toBe("google/gemini-3.1-flash-lite");
  expect(sent.messages[1]).toStrictEqual({
    role: "user",
    content: JSON.stringify({ segments }),
  });
  expect(sent.temperature).toBe(0);
  expect(sent.reasoning.effort).toBe("minimal");
  expect(sent.max_tokens).toBe(segments.join("").length + 4096);
  expect(sent.response_format?.type).toBeUndefined();
  expect(sent.messages[0]?.content).toContain(
    "Include every segment, not just the last one.",
  );
}

describe("POST /api/voice-io/polish/segments", () => {
  it("voice-io-polish-014 requires authentication", async () => {
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });

    const response = await accept(
      api().post({ headers: {}, body: { segments: ["Hello"] } }),
      [401],
    );
    expect(response.status).toBe(401);
  });

  it("voice-io-polish-013 rejects an oversized combined transcript", async () => {
    const admin = await onboardedAdmin();

    const response = await accept(
      signIn(admin).post({
        headers,
        body: { segments: ["a".repeat(131_073), "b".repeat(131_072)] },
      }),
      [400],
    );
    expect(response.status).toBe(400);
  });

  it("voice-io-polish-007 rejects a candidate blocked for safety", async () => {
    const admin = await onboardedAdmin();
    routerReplies(() => {
      return openRouterTextResponse("", "content_filter");
    });

    const response = await accept(
      signIn(admin).post({
        headers,
        body: { segments: ["private user dictation"] },
      }),
      [502],
    );

    expect(response.body.error.code).toBe("VOICE_POLISH_FAILED");
  });

  it("voice-io-polish-010 rejects incomplete polish without exposing provider detail", async () => {
    const admin = await onboardedAdmin();
    const detail = "private provider detail";
    const retryAfter = { "Retry-After": "20" };
    const replies = [
      () => {
        return HttpResponse.json(
          {
            error: {
              code: 400,
              message: `Unsupported value: ${detail}`,
              status: "INVALID_ARGUMENT",
            },
          },
          { status: 400, headers: retryAfter },
        );
      },
      () => {
        return HttpResponse.json(
          { error: { code: 500, message: detail, status: "INTERNAL" } },
          { headers: retryAfter },
        );
      },
      () => {
        return HttpResponse.json(
          {
            choices: [
              {
                finish_reason: "content_filter",
                message: { content: null, refusal: detail },
              },
            ],
          },
          { headers: retryAfter },
        );
      },
      () => {
        return openRouterTextResponse(detail, "length");
      },
      () => {
        return openRouterTextResponse("  ");
      },
    ];
    routerReplies(...replies);
    const client = signIn(admin);

    for (const _reply of replies) {
      const response = await accept(
        client.post({
          headers,
          body: { segments: ["um prepare the update"] },
        }),
        [502],
      );
      expect(response.body).toStrictEqual({
        error: {
          code: "VOICE_POLISH_FAILED",
          message: "Voice draft cleanup failed to produce a usable response",
        },
      });
      expect(JSON.stringify(response.body)).not.toContain(detail);
    }
  });

  it("voice-io-polish-011 merges ordered segments for a Clerk session without answering them", async () => {
    const admin = await onboardedAdmin();
    const requests = routerReplies(() => {
      return openRouterTextResponse("Ship the release on Monday.");
    });

    const response = await accept(
      signIn(admin).post({ headers, body: { segments: [...segments] } }),
      [200],
    );

    expect(response.body).toStrictEqual({
      text: "Ship the release on Monday.",
    });
    expectMergedRequest(requests);
  });
});
