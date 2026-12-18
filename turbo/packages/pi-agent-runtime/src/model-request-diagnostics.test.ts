import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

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

import { piAgentStreamForConfig } from "./model";
import { resolvePiAgentModel } from "./model-catalog";
import { createPiAgentSessionForRuntime } from "./session-runtime";
import { piModelFailureReason } from "./model-request-diagnostics";
import authFailed from "./test/fixtures/provider-auth-failed.json";
import cyberSafetyRefusal from "./test/fixtures/provider-cyber-safety-refusal.json";
import rateLimit from "./test/fixtures/provider-rate-limit.json";
import requestProcessingError from "./test/fixtures/provider-request-processing-error.json";
import type { PiAgentModelConfig } from "./types";
import { normalizeContext, type AssistantMessage } from "@earendil-works/pi-ai";

const route = {
  provider: "openrouter",
  baseUrl: "https://openrouter.ai/api/v1",
  model: "openai/gpt-6-luna",
  apiKey: "synthetic-token",
  dialect: "openai-responses",
  transport: "sse",
} as const;
const server = setupServer();
const endpoint = "https://openrouter.ai/api/v1/responses";
beforeAll(() => {
  return server.listen({ onUnhandledRequest: "error" });
});
afterEach(() => {
  return server.resetHandlers();
});
afterAll(() => {
  return server.close();
});

/** Auto's production route: the OpenRouter Preset over Chat Completions. */
const autoRoute = {
  provider: "openrouter",
  baseUrl: "https://openrouter.ai/api/v1",
  model: "@preset/okou-1-0",
  catalogModel: "auto",
  apiKey: "synthetic-token",
  dialect: "openai-completions",
  transport: "sse",
} as const;
const autoEndpoint = "https://openrouter.ai/api/v1/chat/completions";

function stream(
  signal?: AbortSignal,
  {
    config = route,
    onProviderStreamEvent,
  }: {
    config?: PiAgentModelConfig;
    onProviderStreamEvent?: (event: unknown) => void;
  } = {},
) {
  const model = resolvePiAgentModel(config);
  if (!model) throw new Error("Pi model is required");
  return piAgentStreamForConfig(config)(
    model,
    normalizeContext({
      messages: [{ role: "user", content: "hello", timestamp: 1 }],
      tools: [],
    }),
    // One attempt keeps each observation attributable to a single request.
    { apiKey: config.apiKey, signal, maxRetries: 0, onProviderStreamEvent },
  );
}

/** OpenRouter reports a failure after HTTP 200 as a terminal error chunk. */
function completionsStreamError(error: Record<string, unknown>) {
  const chunk = {
    id: "synthetic-completion",
    object: "chat.completion.chunk",
    model: autoRoute.model,
    error,
    choices: [{ index: 0, delta: { content: "" }, finish_reason: "error" }],
  };
  return new HttpResponse(`data: ${JSON.stringify(chunk)}\n\ndata: [DONE]`, {
    headers: { "content-type": "text/event-stream" },
  });
}

/**
 * The failed message as the Pi RPC stream serializes it for guest-agent,
 * without per-request timing and usage.
 */
function sharedFailureRecord({
  timestamp: _timestamp,
  durationMs: _durationMs,
  usage: _usage,
  diagnostics,
  ...message
}: AssistantMessage): unknown {
  return JSON.parse(
    JSON.stringify({
      ...message,
      diagnostics: diagnostics?.map(
        ({ timestamp: _diagnosedAt, ...diagnostic }) => {
          return diagnostic;
        },
      ),
    }),
  );
}

function successResponse(text?: string) {
  const item = {
    id: "synthetic-message",
    type: "message",
    role: "assistant",
    status: "completed",
    content:
      text === undefined
        ? []
        : [{ type: "output_text", text, annotations: [] }],
  };
  const response = {
    id: "synthetic-response",
    status: "completed",
    output: text === undefined ? [] : [item],
    usage: { input_tokens: 1, output_tokens: 0, total_tokens: 1 },
  };
  return new HttpResponse(
    [
      {
        type: "response.created",
        response: { ...response, status: "in_progress" },
      },
      ...(text === undefined
        ? []
        : [
            {
              type: "response.output_item.added",
              output_index: 0,
              item: { ...item, content: [], status: "in_progress" },
            },
            {
              type: "response.output_text.delta",
              output_index: 0,
              item_id: item.id,
              delta: text,
            },
            { type: "response.output_item.done", output_index: 0, item },
          ]),
      { type: "response.completed", response },
    ]
      .map((event) => {
        return `data: ${JSON.stringify(event)}\n\n`;
      })
      // Terminate the last SSE frame at EOF so the HTTP body is fully drained.
      .join("")
      .trimEnd(),
    {
      headers: { "content-type": "text/event-stream" },
    },
  );
}

describe("Pi model request diagnostics", () => {
  it.each([
    {
      evidence: "an unrelated 401 with a numeric error code",
      status: 401,
      body: { error: { code: 401, message: "Another failure" } },
      reason: undefined,
    },
    {
      evidence: "the authentication message with a string code",
      status: 401,
      body: { error: { code: "401", message: "User not found." } },
      reason: undefined,
    },
    {
      evidence: "a conflicting HTTP status for the authentication message",
      status: 400,
      body: { error: { code: 401, message: "User not found." } },
      reason: undefined,
    },
    {
      evidence: "an explicit key error with the same message",
      status: 401,
      body: {
        error: {
          type: "invalid_api_key",
          code: 401,
          message: "User not found.",
        },
      },
      reason: "invalid_api_key",
    },
    {
      evidence: "the non-400 status",
      status: 401,
      body: { detail: "Bad Request" },
      reason: undefined,
    },
    {
      evidence: "additional provider response fields",
      status: 400,
      body: { detail: "Bad Request", param: "input" },
      reason: undefined,
    },
    {
      evidence: "a structured error containing quoted JSON",
      status: 400,
      body: {
        error: {
          type: "invalid_request_error",
          message: '{"detail":"Bad Request"}',
        },
      },
      reason: undefined,
    },
    {
      evidence: "the specific context error code",
      status: 400,
      body: {
        detail: "Bad Request",
        error: { code: "context_length_exceeded", message: "Prompt too long" },
      },
      reason: "context_window_exceeded",
    },
  ])("preserves $evidence", async ({ status, body, reason }) => {
    server.use(
      http.post(endpoint, () => {
        return HttpResponse.json(body, { status });
      }),
    );
    const result = await stream().result();
    expect(result.stopReason).toBe("error");
    expect(piModelFailureReason(result)).toBe(reason);
  });

  it("leaves an opaque HTTP 400 unclassified on a public route", async () => {
    const publicRoute = {
      provider: "openrouter",
      baseUrl: "https://openrouter.ai/api/v1",
      model: "@preset/okou-1-0",
      catalogModel: "okou-1.0",
      apiKey: "synthetic-token",
      dialect: "openai-responses",
      transport: "sse",
    } as const;
    server.use(
      http.post("https://openrouter.ai/api/v1/responses", () => {
        return HttpResponse.json({ detail: "Bad Request" }, { status: 400 });
      }),
    );
    const model = resolvePiAgentModel(publicRoute);
    if (!model) throw new Error("Public Responses model is required");
    const result = await piAgentStreamForConfig(publicRoute)(
      model,
      normalizeContext({
        messages: [{ role: "user", content: "hello", timestamp: 1 }],
      }),
      { apiKey: publicRoute.apiKey },
    ).result();

    expect(result.stopReason).toBe("error");
    expect(piModelFailureReason(result)).toBeUndefined();
  });

  it("keeps the same JSON in a successful answer as ordinary content", async () => {
    const text = '{"detail":"Bad Request"}';
    server.use(
      http.post(endpoint, () => {
        return successResponse(text);
      }),
    );
    const result = await stream().result();
    expect(result.stopReason).toBe("stop");
    expect(result.content).toMatchObject([{ type: "text", text }]);
    expect(piModelFailureReason(result)).toBeUndefined();
  });

  it("preserves a top-level provider message before the SDK renders HTTP 503", async () => {
    server.use(
      http.post(endpoint, () => {
        return HttpResponse.json(
          {
            message:
              "Our servers are currently overloaded. Please try again later.",
          },
          { status: 503 },
        );
      }),
    );
    const result = await stream().result();
    expect(result.stopReason).toBe("error");
    expect(piModelFailureReason(result)).toBe("provider_overloaded");
  });

  it.each([
    ...[
      "insufficient_quota",
      "billing_hard_limit_reached",
      "insufficient_credits",
    ].map((code) => {
      return {
        status: 429,
        body: { error: { code, message: "Private provider billing details" } },
        reason: "provider_insufficient_credits",
      };
    }),
    {
      status: 400,
      body: {
        error: {
          type: "invalid_request_error",
          message:
            "Your credit balance is too low to access the Anthropic API. Please purchase credits.",
        },
      },
      reason: "provider_insufficient_credits",
    },
    {
      status: 503,
      body: { error: { message: "Service unavailable" } },
      reason: "provider_server_error",
    },
    {
      status: 529,
      body: { error: { message: "Service unavailable" } },
      reason: "provider_overloaded",
    },
    {
      status: 429,
      body: {
        error: { code: "rate_limit_exceeded", message: "Rate limit exceeded" },
      },
      reason: "provider_rate_limited",
    },
    {
      status: 429,
      body: {
        error: { code: "usage_limit_reached", message: "Quota exhausted" },
      },
      reason: "usage_limit",
    },
    {
      status: 429,
      body: { error: { message: "You have hit your ChatGPT usage limit." } },
      reason: "usage_limit",
    },
    {
      status: 401,
      body: {
        error: {
          code: "invalid_api_key",
          message: "Private authentication details",
        },
      },
      reason: "invalid_api_key",
    },
    {
      status: 400,
      body: {
        error: { code: "context_length_exceeded", message: "Private prompt" },
      },
      reason: "context_window_exceeded",
    },
    {
      status: 403,
      body: {
        error: {
          code: 403,
          message: "Private safety policy details",
          metadata: {
            error_type: "content_policy_violation",
            flagged_input: "private-flagged-prompt",
          },
        },
      },
      reason: "safety_policy_refusal",
    },
  ])(
    "preserves $reason before SDK error rewriting",
    async ({ status, body, reason }) => {
      server.use(
        http.post(endpoint, () => {
          return HttpResponse.json(body, { status });
        }),
      );
      const result = await stream().result();
      expect(result.stopReason).toBe("error");
      expect(result.diagnostics).toMatchObject([
        {
          details: {
            httpStatus: status,
            transportAttempts: 1,
            failureReason: reason,
          },
        },
      ]);
      expect(piModelFailureReason(result)).toBe(reason);
      expect(JSON.stringify(result.diagnostics)).not.toContain(
        body.error.message,
      );
      expect(
        result.diagnostics?.[0]?.details?.transportFailure,
      ).toBeUndefined();
    },
  );

  it.each([503, 529])(
    "classifies JSON and opaque HTTP %s consistently",
    async (status) => {
      server.use(
        http.post(endpoint, () => {
          return new HttpResponse("Service unavailable", { status });
        }),
      );
      const result = await stream().result();
      expect(piModelFailureReason(result)).toBe(
        status === 529 ? "provider_overloaded" : "provider_server_error",
      );
    },
  );

  it.each([
    {
      reason: "provider_rate_limited",
      event: {
        type: "error",
        code: "rate_limit_exceeded",
        message: "Private provider rate details",
      },
    },
    {
      reason: "context_window_exceeded",
      event: {
        type: "response.failed",
        response: {
          status: "failed",
          error: {
            code: "context_length_exceeded",
            message: "Private prompt details",
          },
        },
      },
    },
  ])(
    "classifies a Responses $event.type event inside an HTTP 200 stream as $reason",
    async ({ event, reason }) => {
      server.use(
        http.post(endpoint, () => {
          return new HttpResponse(`data: ${JSON.stringify(event)}`, {
            headers: { "content-type": "text/event-stream" },
          });
        }),
      );
      const events: unknown[] = [];
      const result = await stream(undefined, {
        onProviderStreamEvent: (data) => {
          events.push(data);
        },
      }).result();
      // The caller's hook still sees the event the runtime classifies.
      expect(events).toStrictEqual([event]);
      expect(result.stopReason).toBe("error");
      expect(result.diagnostics).toMatchObject([
        {
          details: {
            httpStatus: 200,
            transportAttempts: 1,
            failureReason: reason,
          },
        },
      ]);
      expect(piModelFailureReason(result)).toBe(reason);
      expect(JSON.stringify(result.diagnostics)).not.toContain("Private");
    },
  );

  it.each([
    "Downloaded image content cannot exceed 30MB",
    "This content was flagged for possible cybersecurity risk.",
    "An error occurred while processing your request. You can retry your request.",
  ])(
    "does not classify successful assistant text as a terminal failure: %s",
    async (message) => {
      let requests = 0;
      server.use(
        http.post(endpoint, () => {
          requests++;
          return successResponse(message);
        }),
      );
      const result = await stream().result();
      expect(result.stopReason).toBe("stop");
      expect(result.content).toMatchObject([{ type: "text", text: message }]);
      expect(result.diagnostics).toBeUndefined();
      expect(piModelFailureReason(result)).toBeUndefined();
      expect(requests).toBe(1);
    },
  );

  it.each([200, 401])(
    "records observed HTTP %s independently of rate-limit prose",
    async (status) => {
      server.use(
        http.post(endpoint, () => {
          return HttpResponse.json(
            { detail: "Rate limit exceeded" },
            { status },
          );
        }),
      );
      expect((await stream().result()).diagnostics).toMatchObject([
        { details: { httpStatus: status, transportAttempts: 1 } },
      ]);
    },
  );

  it("does not attach an HTTP failure diagnostic to an aborted request", async () => {
    const controller = new AbortController();
    controller.abort();
    const result = await stream(controller.signal).result();
    expect(result.stopReason).toBe("aborted");
    expect(result.diagnostics).toBeUndefined();
  });

  it("does not retain a previous call's status after a network failure or success", async () => {
    let requests = 0;
    server.use(
      http.post(endpoint, () => {
        requests++;
        if (requests === 1)
          return HttpResponse.json(
            { detail: "Rate limit exceeded" },
            { status: 429 },
          );
        if (requests === 2) return HttpResponse.error();
        return successResponse();
      }),
    );
    expect((await stream().result()).diagnostics).toMatchObject([
      { details: { httpStatus: 429 } },
    ]);
    const failed = await stream().result();
    expect(failed.stopReason).toBe("error");
    expect(failed.diagnostics?.[0]?.details?.httpStatus).toBeUndefined();
    expect(failed.diagnostics?.[0]?.details?.transportAttempts).toBe(1);
    const recovered = await stream().result();
    expect(recovered.stopReason).toBe("stop");
    expect(recovered.diagnostics).toBeUndefined();
    expect(requests).toBe(3);
  });

  it.each([
    { recover: false, followUp: false },
    { recover: true, followUp: false },
    { recover: false, followUp: true },
  ])(
    "preserves native session retry behavior (recover=$recover, followUp=$followUp)",
    async ({ recover, followUp }) => {
      const directory = await mkdtemp(join(tmpdir(), "pi-rate-limit-"));
      onTestFinished(() => {
        return rm(directory, { recursive: true, force: true });
      });
      await writeFile(
        join(directory, "settings.json"),
        JSON.stringify({
          retry: { enabled: true, maxRetries: 2, baseDelayMs: 1 },
        }),
      );
      let requests = 0;
      server.use(
        http.post(endpoint, () => {
          requests++;
          return recover && requests === 2
            ? successResponse()
            : HttpResponse.json(
                { detail: "Rate limit exceeded" },
                { status: 429 },
              );
        }),
      );
      const created = await createPiAgentSessionForRuntime({
        cwd: directory,
        agentDir: directory,
        sessionManager: SessionManager.inMemory(directory),
        model: route,
        appendSystemPrompt: null,
      });
      onTestFinished(() => {
        return created.session.dispose();
      });
      const retries: unknown[] = [];
      const failures: unknown[] = [];
      let settlements = 0;
      let queuedFollowUp = false;
      created.session.agent.subscribe(async (event) => {
        if (
          followUp &&
          !queuedFollowUp &&
          event.type === "agent_end" &&
          requests === 3
        ) {
          queuedFollowUp = true;
          await created.session.followUp("next input after exhausted retries");
        }
      });
      created.session.subscribe((event) => {
        if (event.type === "auto_retry_start") retries.push(event);
        if (event.type === "agent_settled") settlements++;
        if (
          event.type === "message_end" &&
          event.message.role === "assistant" &&
          event.message.stopReason === "error"
        )
          failures.push(event.message);
      });
      const rateLimited = {
        role: "assistant",
        stopReason: "error",
        errorMessage: expect.stringContaining("Rate limit exceeded"),
        diagnostics: [
          {
            type: "okou_model_request",
            details: {
              httpStatus: 429,
              transportAttempts: 1,
              failureReason: "provider_rate_limited",
            },
          },
        ],
      };

      await created.session.prompt("hello");

      expect(requests).toBe(followUp ? 6 : recover ? 2 : 3);
      expect(settlements).toBe(1);
      expect(retries).toMatchObject(
        (followUp ? [1, 2, 1, 2] : recover ? [1] : [1, 2]).map((attempt) => {
          return { attempt, maxAttempts: 2 };
        }),
      );
      for (const failure of failures)
        expect(failure).toMatchObject(rateLimited);
      const final = created.session.messages.at(-1);
      if (recover) {
        expect(final).toMatchObject({ role: "assistant", stopReason: "stop" });
        expect(final).not.toHaveProperty("diagnostics");
      } else {
        expect(final).toMatchObject(rateLimited);
      }
    },
  );
});

/**
 * guest-agent's Rust tests read these fixtures as real Pi output. Each must
 * stay exactly what Auto's route produces for its provider response.
 */
describe("shared Auto route failure fixtures", () => {
  it.each(
    [
      {
        fixture: "provider-auth-failed",
        expected: authFailed,
        respond: () => {
          return HttpResponse.json(
            { error: { message: "User not found.", code: 401 } },
            { status: 401 },
          );
        },
      },
      {
        fixture: "provider-rate-limit",
        expected: rateLimit,
        respond: () => {
          return HttpResponse.json(
            { detail: "Rate limit exceeded" },
            { status: 429 },
          );
        },
      },
      {
        fixture: "provider-cyber-safety-refusal",
        expected: cyberSafetyRefusal,
        respond: () => {
          return completionsStreamError({
            message:
              "This content was flagged for possible cybersecurity risk. If this seems wrong, try rephrasing your request. If you’re doing authorized security work that requires more cyber permissive safeguards, apply for Daybreak access via https://example.invalid/policy before retrying.",
          });
        },
      },
      {
        fixture: "provider-request-processing-error",
        expected: requestProcessingError,
        respond: () => {
          return completionsStreamError({
            message:
              "An error occurred while processing your request. You can retry your request, or contact us through our help center at help.openai.com if the error persists. Please include the request ID 00000000-0000-4000-8000-000000000001 in your message.",
          });
        },
      },
    ].flatMap((shared) => {
      return (["events", "result"] as const).map((consumer) => {
        return { ...shared, consumer };
      });
    }),
  )(
    "produces $fixture through $consumer",
    async ({ expected, respond, consumer }) => {
      let requests = 0;
      server.use(
        http.post(autoEndpoint, () => {
          requests++;
          return respond();
        }),
      );
      const response = stream(undefined, { config: autoRoute });
      if (consumer === "result") {
        expect(sharedFailureRecord(await response.result())).toStrictEqual(
          expected,
        );
      }
      const terminal: AssistantMessage[] = [];
      for await (const event of response) {
        if (event.type === "error") terminal.push(event.error);
      }
      expect(terminal.map(sharedFailureRecord)).toStrictEqual([expected]);
      // Consuming both paths must not attach the diagnostic twice.
      expect(sharedFailureRecord(await response.result())).toStrictEqual(
        expected,
      );
      expect(requests).toBe(1);
    },
  );
});

describe("OpenRouter image input rejection", () => {
  it.each(["openai-completions", "openai-responses"] as const)(
    "keeps %s image-size failures classified without retrying",
    async (dialect) => {
      const directory = await mkdtemp(join(tmpdir(), "pi-image-limit-"));
      onTestFinished(() => {
        return rm(directory, { recursive: true, force: true });
      });
      await writeFile(
        join(directory, "settings.json"),
        JSON.stringify({
          retry: { enabled: true, maxRetries: 2, baseDelayMs: 1 },
        }),
      );
      const imageError = {
        message: "Downloaded image content cannot exceed 30MB",
        code: 413,
        metadata: { provider_name: null },
      };
      let requests = 0;
      server.use(
        http.post(
          `https://openrouter.ai/api/v1/${dialect === "openai-completions" ? "chat/completions" : "responses"}`,
          () => {
            requests++;
            return HttpResponse.json({ error: imageError }, { status: 413 });
          },
        ),
      );
      const created = await createPiAgentSessionForRuntime({
        cwd: directory,
        agentDir: directory,
        sessionManager: SessionManager.inMemory(directory),
        model: {
          provider: "openrouter",
          baseUrl: "https://openrouter.ai/api/v1",
          model: "@preset/okou-1-0",
          apiKey: "synthetic-token",
          dialect,
          transport: "sse",
        },
        appendSystemPrompt: null,
      });
      onTestFinished(() => {
        return created.session.dispose();
      });
      let retries = 0;
      created.session.subscribe((event) => {
        if (event.type === "auto_retry_start") retries++;
      });
      await created.session.prompt("hello");
      expect(requests).toBe(1);
      expect(retries).toBe(0);
      const final = created.session.messages.at(-1);
      expect(final).toMatchObject({ role: "assistant", stopReason: "error" });
      if (final?.role !== "assistant") throw new Error("Missing model result");
      expect(final.errorMessage).toContain(imageError.message);
      expect(piModelFailureReason(final)).toBe("provider_image_too_large");
      expect(final.diagnostics).toMatchObject([
        {
          type: "okou_model_request",
          details: {
            httpStatus: 413,
            transportAttempts: 1,
            failureReason: "provider_image_too_large",
          },
        },
      ]);
      expect(JSON.stringify(final.diagnostics)).not.toContain(
        imageError.message,
      );
    },
  );
});
