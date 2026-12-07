import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fauxAssistantMessage, normalizeContext } from "@earendil-works/pi-ai";
import type { AssistantMessage } from "@earendil-works/pi-ai";
import { retryAssistantCall } from "@earendil-works/pi-ai/utils/retry";
import { SessionManager } from "@earendil-works/pi-coding-agent";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import {
  afterAll,
  afterEach,
  beforeAll,
  describe,
  expect,
  it,
  onTestFinished,
} from "vitest";
import { piModelFailureReason } from "./model-request-diagnostics";
import { piAgentStreamForConfig } from "./model";
import { resolvePiAgentModel } from "./model-catalog";
import { createPiAgentSessionForRuntime } from "./session-runtime";
import cyberSafetyRefusal from "./test/fixtures/provider-cyber-safety-refusal.json";
import type { PiAgentModelConfig } from "./types";

/**
 * Real-session regressions for the structured retry classification carried by
 * the pinned Pi patches (see `turbo/patches/pi-pending-tools.md`). Both retry
 * owners read the latest `okou_model_request` diagnostic, whatever the
 * provider. Auto runs Pi on Chat Completions (`openai-completions`, built by
 * `turbo/apps/api/src/signals/services/pi-sandbox-config.ts`), so every case
 * runs on that route and on the public Responses dialect.
 */

/**
 * The provider body from the incident in #35577. It carries no status, no
 * provider error code, and none of the text the retry patterns recognize.
 */
const INCIDENT_BODY = {
  detail: "Unable to verify Daybreak Blue access. Please try again.",
};

const queueTimeout =
  "We were unable to start processing your request within the 900-second timeout limit. Please try again later.";

// The shared fixture records Auto's in-stream provider error envelope; the
// provider body carries only the refusal sentence.
const refusalMessage = (
  JSON.parse(cyberSafetyRefusal.errorMessage) as { error: { message: string } }
).error.message;

const server = setupServer();

beforeAll(() => {
  server.listen({ onUnhandledRequest: "error" });
});

afterEach(() => {
  server.resetHandlers();
});

afterAll(() => {
  server.close();
});

function sse(events: readonly unknown[], trailer = ""): Response {
  return new HttpResponse(
    events
      .map((event) => {
        return `data: ${JSON.stringify(event)}\n\n`;
      })
      .join("") + trailer,
    { headers: { "content-type": "text/event-stream" } },
  );
}

function responsesCompleted(text = "completed") {
  const item = {
    type: "message",
    id: "message",
    role: "assistant",
    status: "completed",
    content: [{ type: "output_text", text, annotations: [] }],
  };
  return sse([
    {
      type: "response.output_item.added",
      output_index: 0,
      item: { ...item, content: [] },
    },
    {
      type: "response.output_text.delta",
      output_index: 0,
      content_index: 0,
      delta: text,
    },
    { type: "response.output_item.done", output_index: 0, item },
    {
      type: "response.completed",
      response: {
        id: "response",
        status: "completed",
        output: [item],
        usage: { input_tokens: 1, output_tokens: 1, total_tokens: 2 },
      },
    },
  ]);
}

function completionsChunk(
  choice: Record<string, unknown>,
  fields: Record<string, unknown> = {},
) {
  return {
    id: "completion",
    object: "chat.completion.chunk",
    model: "@preset/okou-1-0",
    choices: [{ index: 0, delta: {}, ...choice }],
    ...fields,
  };
}

function completionsCompleted(text = "completed") {
  return sse(
    [
      completionsChunk({ delta: { content: text }, finish_reason: null }),
      completionsChunk(
        { finish_reason: "stop" },
        { usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 } },
      ),
    ],
    // End the last SSE frame at EOF so the SDK drains the whole body.
    "data: [DONE]",
  );
}

/** OpenRouter reports a mid-stream failure as an error chunk after HTTP 200. */
function completionsStreamFailure(error: Record<string, unknown>) {
  return sse(
    [completionsChunk({ finish_reason: "error" }, { error })],
    "data: [DONE]",
  );
}

/** A failure the provider reports inside an HTTP 200 stream. */
type StreamFailure = {
  readonly delivery: string;
  readonly respond: (message: string) => Response;
};

type StructuredRetryRoute = {
  readonly name: string;
  readonly config: PiAgentModelConfig;
  readonly endpoint: string;
  readonly completed: (text?: string) => Response;
  // A generic `server_error` code outranks refusal text on both routes (see the
  // shared provider-failure fixture), so the coded failure uses a code the
  // classifier leaves to the text.
  readonly streamFailures: readonly [
    codeless: StreamFailure,
    coded: StreamFailure,
  ];
};

const routes: readonly StructuredRetryRoute[] = [
  {
    name: "Chat Completions",
    config: {
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "@preset/okou-1-0",
      catalogModel: "okou-1.0",
      apiKey: "synthetic-token",
      dialect: "openai-completions",
      transport: "sse",
    },
    endpoint: "https://openrouter.ai/api/v1/chat/completions",
    completed: completionsCompleted,
    streamFailures: [
      {
        delivery: "a code-less error chunk",
        respond: (message) => {
          return completionsStreamFailure({ message });
        },
      },
      {
        delivery: "a 500 error chunk",
        respond: (message) => {
          return completionsStreamFailure({ code: 500, message });
        },
      },
    ],
  },
  {
    name: "Responses",
    config: {
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "openai/gpt-6-luna",
      apiKey: "synthetic-token",
      dialect: "openai-responses",
      transport: "sse",
    },
    endpoint: "https://openrouter.ai/api/v1/responses",
    completed: responsesCompleted,
    streamFailures: [
      {
        delivery: "an error event",
        respond: (message) => {
          return sse([{ type: "error", message }]);
        },
      },
      {
        delivery: "an invalid_prompt response.failed event",
        respond: (message) => {
          return sse([
            {
              type: "response.failed",
              response: {
                status: "failed",
                error: { code: "invalid_prompt", message },
              },
            },
          ]);
        },
      },
    ],
  },
];

const refusalLinks = [
  "https://example.invalid/policy",
  "https://example.invalid/503",
  "https://example.invalid/policy?request=500",
  "<redacted:url>",
];

/** One model turn through the production route, without any session budget. */
function turn(route: StructuredRetryRoute) {
  const model = resolvePiAgentModel(route.config);
  if (!model) throw new Error(`Expected the ${route.name} model`);
  return piAgentStreamForConfig(route.config)(
    model,
    normalizeContext({
      messages: [{ role: "user", content: "hello", timestamp: 1 }],
      tools: [],
    }),
    { apiKey: route.config.apiKey },
  );
}

/** A session carrying the retry budget the classifier decides to spend. */
async function session(
  route: StructuredRetryRoute,
  compaction?: { enabled: boolean; keepRecentTokens: number },
) {
  const directory = await mkdtemp(join(tmpdir(), "pi-structured-retry-"));
  onTestFinished(() => {
    return rm(directory, { recursive: true, force: true });
  });
  await writeFile(
    join(directory, "settings.json"),
    JSON.stringify({
      retry: { enabled: true, maxRetries: 2, baseDelayMs: 1 },
      compaction,
    }),
  );
  const created = await createPiAgentSessionForRuntime({
    cwd: directory,
    agentDir: directory,
    sessionManager: SessionManager.inMemory(directory),
    model: route.config,
    appendSystemPrompt: null,
  });
  onTestFinished(() => {
    return created.session.dispose();
  });
  const retries: { attempt: number; maxAttempts: number }[] = [];
  const answers: AssistantMessage[] = [];
  created.session.subscribe((event) => {
    if (event.type === "auto_retry_start")
      retries.push({ attempt: event.attempt, maxAttempts: event.maxAttempts });
    if (event.type === "message_end" && event.message.role === "assistant")
      answers.push(event.message);
  });
  return { created, retries, answers };
}

describe.each(routes)("structured retry classification on $name", (route) => {
  // The provider can return a refusal as a failed HTTP body or report it inside
  // an HTTP 200 stream, with or without an error code.
  const refusalDeliveries = [
    {
      delivery: "an HTTP 503 body",
      status: 503,
      respond: (message: string): Response => {
        return HttpResponse.json({ error: { message } }, { status: 503 });
      },
    },
    ...route.streamFailures.map((failure) => {
      return { ...failure, status: 200 };
    }),
  ];

  it("retries a provider-authored 503 the text classifier cannot read", async () => {
    let requests = 0;
    server.use(
      http.post(route.endpoint, () => {
        requests++;
        return requests === 1
          ? HttpResponse.json(INCIDENT_BODY, { status: 503 })
          : route.completed();
      }),
    );
    const { created, retries, answers } = await session(route);

    await created.session.prompt("hello");

    expect(requests).toBe(2);
    expect(retries).toStrictEqual([{ attempt: 1, maxAttempts: 2 }]);
    expect(answers.at(-1)).toMatchObject({ stopReason: "stop" });
  });

  it("exhausts the session budget and preserves the 503 classification", async () => {
    let requests = 0;
    server.use(
      http.post(route.endpoint, () => {
        requests++;
        return HttpResponse.json(INCIDENT_BODY, { status: 503 });
      }),
    );
    const { created, retries, answers } = await session(route);

    await created.session.prompt("hello");

    expect(requests).toBe(3);
    expect(retries).toStrictEqual([
      { attempt: 1, maxAttempts: 2 },
      { attempt: 2, maxAttempts: 2 },
    ]);
    const final = answers.at(-1);
    if (!final) throw new Error("Missing terminal assistant answer");
    expect(final).toMatchObject({
      stopReason: "error",
      diagnostics: [
        {
          type: "okou_model_request",
          details: {
            httpStatus: 503,
            transportAttempts: 1,
            failureReason: "provider_server_error",
          },
        },
      ],
    });
    expect(final.errorMessage).toContain(INCIDENT_BODY.detail);
    expect(piModelFailureReason(final)).toBe("provider_server_error");
  });

  it("keeps native text retries for an unclassified HTTP-200 failure", async () => {
    let requests = 0;
    server.use(
      http.post(route.endpoint, () => {
        requests++;
        return requests === 1
          ? route.streamFailures[0].respond("socket hang up")
          : route.completed();
      }),
    );
    const { created, retries, answers } = await session(route);

    await created.session.prompt("hello");

    expect(requests).toBe(2);
    expect(retries).toStrictEqual([{ attempt: 1, maxAttempts: 2 }]);
    expect(answers).toHaveLength(2);
    const first = answers[0];
    if (!first) throw new Error("Missing first assistant answer");
    expect(first).toMatchObject({
      stopReason: "error",
      diagnostics: [
        {
          type: "okou_model_request",
          details: { httpStatus: 200, transportAttempts: 1 },
        },
      ],
    });
    expect(piModelFailureReason(first)).toBeUndefined();
    expect(answers.at(-1)).toMatchObject({ stopReason: "stop" });
  });

  it("keeps a genuine context overflow on the compact-and-retry path", async () => {
    let requests = 0;
    server.use(
      http.post(route.endpoint, () => {
        requests++;
        if (requests === 2) {
          return HttpResponse.json(
            {
              error: {
                code: "context_length_exceeded",
                message: "context_length_exceeded",
              },
            },
            { status: 400 },
          );
        }
        return route.completed(
          requests === 3 || requests === 4
            ? "The prior turn completed."
            : "completed",
        );
      }),
    );
    const { created, retries, answers } = await session(route, {
      enabled: true,
      keepRecentTokens: 1,
    });

    await created.session.prompt("a prior turn");
    await created.session.prompt("hello");

    // Warmup, overflow, history and split-turn summaries, then continuation.
    expect(requests).toBe(5);
    expect(retries).toStrictEqual([]);
    expect(answers).toHaveLength(3);
    const overflow = answers[1];
    if (!overflow) throw new Error("Missing context overflow answer");
    expect(piModelFailureReason(overflow)).toBe("context_window_exceeded");
    expect(answers.at(-1)).toMatchObject({
      stopReason: "stop",
      content: [{ type: "text", text: "completed" }],
    });
    expect(
      created.session.sessionManager.getBranch().filter((entry) => {
        return entry.type === "compaction";
      }),
    ).toHaveLength(1);
  });

  it.each(refusalDeliveries)(
    "does not compact or replay a cybersecurity refusal with context-like link text in $delivery",
    async ({ respond }) => {
      const message = refusalMessage.replace(
        "https://example.invalid/policy",
        "https://example.invalid/context_length_exceeded",
      );
      let requests = 0;
      server.use(
        http.post(route.endpoint, () => {
          requests++;
          if (requests === 1) return route.completed();
          return respond(message);
        }),
      );
      const { created, retries, answers } = await session(route, {
        enabled: true,
        keepRecentTokens: 1,
      });

      await created.session.prompt("a prior turn");
      await created.session.prompt("hello");

      expect(requests).toBe(2);
      expect(retries).toStrictEqual([]);
      expect(answers).toHaveLength(2);
      const final = answers.at(-1);
      if (!final) throw new Error("Missing terminal assistant answer");
      expect(final.stopReason).toBe("error");
      expect(final.errorMessage).toContain(message);
      expect(piModelFailureReason(final)).toBe("safety_policy_refusal");
      expect(
        created.session.sessionManager.getBranch().some((entry) => {
          return entry.type === "context_edit" || entry.type === "compaction";
        }),
      ).toBe(false);
    },
  );

  it.each(
    refusalDeliveries.flatMap((delivery) => {
      return refusalLinks.map((link) => {
        return { ...delivery, link };
      });
    }),
  )(
    "keeps the full cybersecurity refusal terminal in $delivery with $link",
    async ({ status, respond, link }) => {
      const message = refusalMessage.replace(
        "https://example.invalid/policy",
        link,
      );
      let requests = 0;
      server.use(
        http.post(route.endpoint, () => {
          requests++;
          return respond(message);
        }),
      );
      const { created, retries, answers } = await session(route);

      await created.session.prompt("hello");

      expect(requests).toBe(1);
      expect(retries).toStrictEqual([]);
      expect(answers).toHaveLength(1);
      const final = answers.at(-1);
      if (!final) throw new Error("Missing terminal assistant answer");
      expect(final).toMatchObject({
        stopReason: "error",
        diagnostics: [
          {
            type: "okou_model_request",
            details: {
              httpStatus: status,
              transportAttempts: 1,
              failureReason: "safety_policy_refusal",
            },
          },
        ],
      });
      expect(piModelFailureReason(final)).toBe("safety_policy_refusal");
      expect(final.errorMessage).toContain(message);
    },
  );

  // A terminal condition in the provider body outranks the transport status, so
  // none of these may become retryable on a 429 or 503 alone.
  it.each([
    {
      reason: "provider_insufficient_credits",
      status: 429,
      body: { error: { code: "insufficient_quota", message: "No quota left" } },
    },
    {
      reason: "invalid_api_key",
      status: 401,
      body: { error: { code: "invalid_api_key", message: "Bad key" } },
    },
    {
      reason: "context_window_exceeded",
      status: 400,
      body: {
        error: { code: "context_length_exceeded", message: "Prompt too long" },
      },
    },
    {
      reason: "provider_queue_timeout",
      status: 503,
      body: { error: { code: "server_error", message: queueTimeout } },
    },
    // A transient reason whose body still names billing exhaustion: the
    // terminal text guard runs first and keeps the whole message terminal.
    {
      reason: "provider_server_error",
      status: 503,
      body: {
        error: { code: "server_error", message: "billing subsystem offline" },
      },
    },
  ])(
    "never retries $reason behind HTTP $status",
    async ({ status, body, reason }) => {
      let requests = 0;
      server.use(
        http.post(route.endpoint, () => {
          requests++;
          return HttpResponse.json(body, { status });
        }),
      );

      const result = await retryAssistantCall(
        () => {
          return turn(route).result();
        },
        { enabled: true, maxRetries: 2, baseDelayMs: 1 },
        undefined,
      );

      expect(requests).toBe(1);
      expect(result.stopReason).toBe("error");
      expect(result.diagnostics).toMatchObject([
        { type: "okou_model_request", details: { failureReason: reason } },
      ]);
    },
  );
});

describe("text retry classification without a model-request diagnostic", () => {
  // Messages that carry no model-request diagnostic — a native route, or any
  // caller outside this runtime — must still be judged exactly as before.
  it.each([
    { retried: true, errorMessage: "provider HTTP 503: no healthy upstream" },
    { retried: false, errorMessage: JSON.stringify(INCIDENT_BODY) },
  ])(
    "leaves text classification deciding an undiagnosed failure (retried=$retried)",
    async ({ retried, errorMessage }) => {
      let calls = 0;
      const result = await retryAssistantCall(
        () => {
          calls++;
          return Promise.resolve({
            ...fauxAssistantMessage(""),
            stopReason: "error" as const,
            errorMessage,
          });
        },
        { enabled: true, maxRetries: 2, baseDelayMs: 1 },
        undefined,
      );

      expect(calls).toBe(retried ? 3 : 1);
      expect(result.errorMessage).toBe(errorMessage);
    },
  );
});
