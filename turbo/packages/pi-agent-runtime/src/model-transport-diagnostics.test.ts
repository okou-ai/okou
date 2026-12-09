import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { createServer, type RequestListener } from "node:http";
import { EventEmitter, once } from "node:events";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it, onTestFinished } from "vitest";
import {
  fauxAssistantMessage,
  normalizeContext,
  type AssistantMessage,
} from "@earendil-works/pi-ai";
import { SessionManager } from "@earendil-works/pi-coding-agent";
import { piAgentStreamForConfig } from "./model";
import { resolvePiAgentModel } from "./model-catalog";
import {
  piModelFailureReason,
  piModelTransportFailure,
} from "./model-request-diagnostics";
import { createPiAgentSessionForRuntime } from "./session-runtime";
import autoStreamTerminated from "./test/fixtures/provider-stream-terminated.json";
import {
  modelTransportFailure,
  observeModelResponseBody,
} from "./model-transport-diagnostics";

const routes = {
  // Auto's managed preset, the public route production Pi runs use.
  "openai-completions": {
    provider: "openrouter",
    model: "@preset/okou-1-0",
    catalogModel: "okou-1.0",
    apiKey: "synthetic-token",
    dialect: "openai-completions",
    transport: "sse",
  },
  "openai-responses": {
    provider: "openrouter",
    model: "openai/gpt-6-luna",
    apiKey: "synthetic-token",
    dialect: "openai-responses",
    transport: "sse",
  },
} as const;
type Dialect = keyof typeof routes;

/** The first event each dialect streams before the connection is lost. */
const firstEvents: Record<Dialect, string> = {
  "openai-completions": `data: ${JSON.stringify({
    id: "synthetic-completion",
    object: "chat.completion.chunk",
    model: routes["openai-completions"].model,
    choices: [
      {
        index: 0,
        delta: { role: "assistant", content: "" },
        finish_reason: null,
      },
    ],
  })}\n\n`,
  "openai-responses": `data: ${JSON.stringify({
    type: "response.created",
    response: { id: "test" },
  })}\n\n`,
};

/** Cut off a started body the way each covered failure reaches undici. */
const drops = {
  "socket close": (dialect: Dialect): RequestListener => {
    return (request, response) => {
      request.resume();
      // A drained request keeps the close an orderly FIN instead of a reset.
      request.on("end", () => {
        response.writeHead(200, { "content-type": "text/event-stream" });
        response.write(firstEvents[dialect], () => {
          response.socket?.destroy();
        });
      });
    };
  },
  "content-length mismatch": (dialect: Dialect): RequestListener => {
    return (request, response) => {
      request.resume();
      response.writeHead(200, {
        "content-type": "text/event-stream",
        "content-length": "10000",
        connection: "close",
      });
      response.end(firstEvents[dialect]);
    };
  },
};

async function provider(dialect: Dialect, handler: RequestListener) {
  const server = createServer(handler);
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  onTestFinished(async () => {
    const closed = new Promise<void>((resolve, reject) => {
      server.close((error) => {
        if (error) reject(error);
        else resolve();
      });
    });
    server.closeAllConnections();
    await closed;
  });
  const address = server.address();
  if (!address || typeof address === "string")
    throw new Error("Missing test port");
  return {
    ...routes[dialect],
    baseUrl: `http://127.0.0.1:${address.port}`,
  };
}

function stream(
  config: Awaited<ReturnType<typeof provider>>,
  signal?: AbortSignal,
) {
  const model = resolvePiAgentModel(config);
  if (!model) throw new Error(`Missing ${config.dialect} test model`);
  return piAgentStreamForConfig(config)(
    model,
    normalizeContext({
      messages: [{ role: "user", content: "hello", timestamp: 1 }],
      tools: [],
    }),
    // One attempt keeps transport evidence attributable to a single request.
    { apiKey: config.apiKey, signal, maxRetries: 0 },
  );
}

describe("Pi causal transport evidence", () => {
  it.each(["events", "result"])(
    "records Auto's dropped stream as the shared Rust fixture through %s",
    async (consumer) => {
      const response = stream(
        await provider(
          "openai-completions",
          drops["socket close"]("openai-completions"),
        ),
      );
      if (consumer === "events") {
        const failures: AssistantMessage[] = [];
        for await (const event of response) {
          if (event.type === "error") failures.push(event.error);
        }
        expect(failures).toMatchObject([
          { diagnostics: autoStreamTerminated.diagnostics },
        ]);
      }
      const result = await response.result();
      expect(result).toMatchObject(autoStreamTerminated);
      expect(piModelFailureReason(result)).toBe("response_connection_lost");
      expect(piModelTransportFailure(result)).toStrictEqual(
        autoStreamTerminated.diagnostics[0]?.details.transportFailure,
      );
      expect(JSON.stringify(result.diagnostics)).not.toContain("127.0.0.1");
    },
  );

  it.each([
    {
      dialect: "openai-completions",
      drop: "content-length mismatch",
      errorMessage:
        "terminated: Response body length does not match content-length header (UND_ERR_RES_CONTENT_LENGTH_MISMATCH)",
      causeCode: "UND_ERR_RES_CONTENT_LENGTH_MISMATCH",
    },
    {
      dialect: "openai-responses",
      drop: "socket close",
      errorMessage: "terminated: other side closed (UND_ERR_SOCKET)",
      causeCode: "UND_ERR_SOCKET",
    },
    {
      dialect: "openai-responses",
      drop: "content-length mismatch",
      errorMessage:
        "terminated: Response body length does not match content-length header (UND_ERR_RES_CONTENT_LENGTH_MISMATCH)",
      causeCode: "UND_ERR_RES_CONTENT_LENGTH_MISMATCH",
    },
  ] as const)(
    "classifies a $drop on $dialect as a lost response connection",
    async ({ dialect, drop, errorMessage, causeCode }) => {
      const result = await stream(
        await provider(dialect, drops[drop](dialect)),
      ).result();
      const transportFailure = {
        phase: "response_body",
        signalAborted: false,
        errorName: "TypeError",
        causeCode,
      };
      expect(result).toMatchObject({
        api: dialect,
        stopReason: "error",
        errorMessage,
        diagnostics: [
          {
            type: "okou_model_request",
            details: {
              httpStatus: 200,
              transportAttempts: 1,
              failureReason: "response_connection_lost",
              transportFailure,
            },
          },
        ],
      });
      expect(piModelFailureReason(result)).toBe("response_connection_lost");
      expect(piModelTransportFailure(result)).toStrictEqual(transportFailure);
    },
  );

  it("retries a dropped Auto stream and reports the lost connection after the budget", async () => {
    let requests = 0;
    const drop = drops["socket close"]("openai-completions");
    const config = await provider("openai-completions", (request, response) => {
      requests++;
      drop(request, response);
    });
    const directory = await mkdtemp(join(tmpdir(), "pi-connection-lost-"));
    onTestFinished(() => {
      return rm(directory, { recursive: true, force: true });
    });
    await writeFile(
      join(directory, "settings.json"),
      JSON.stringify({
        retry: { enabled: true, maxRetries: 2, baseDelayMs: 1 },
        compaction: { enabled: false },
      }),
    );
    const created = await createPiAgentSessionForRuntime({
      cwd: directory,
      agentDir: directory,
      sessionManager: SessionManager.inMemory(directory),
      model: config,
      appendSystemPrompt: null,
    });
    onTestFinished(() => {
      return created.session.dispose();
    });
    const retries: unknown[] = [];
    const failures: unknown[] = [];
    created.session.subscribe((event) => {
      if (event.type === "auto_retry_start") retries.push(event);
      if (
        event.type === "message_end" &&
        event.message.role === "assistant" &&
        event.message.stopReason === "error"
      )
        failures.push(event.message);
    });

    await created.session.prompt("hello");

    expect(requests).toBe(3);
    expect(retries).toMatchObject(
      [1, 2].map((attempt) => {
        return { attempt, maxAttempts: 2 };
      }),
    );
    expect(failures).toMatchObject(
      Array.from({ length: 3 }, () => {
        return autoStreamTerminated;
      }),
    );
    const final = created.session.messages.at(-1);
    if (!final || final.role !== "assistant")
      throw new Error("Missing assistant result");
    expect(final).toMatchObject(autoStreamTerminated);
    expect(piModelFailureReason(final)).toBe("response_connection_lost");
  });

  it("distinguishes a pre-response rejection and clears it on recovery and abort", async () => {
    let fail = true;
    const config = await provider("openai-responses", (request, response) => {
      request.resume();
      if (fail) {
        request.socket.destroy();
        return;
      }
      response.writeHead(200, { "content-type": "text/event-stream" });
      response.end(
        `data: ${JSON.stringify({
          type: "response.completed",
          response: {
            id: "recovered",
            status: "completed",
            output: [],
            usage: { input_tokens: 1, output_tokens: 0, total_tokens: 1 },
          },
        })}`,
      );
    });
    const failed = await stream(config).result();
    expect(failed.stopReason).toBe("error");
    expect(failed.diagnostics).toMatchObject([
      {
        details: {
          transportAttempts: 1,
          transportFailure: {
            phase: "request",
            signalAborted: false,
            errorName: "TypeError",
            causeCode: "UND_ERR_SOCKET",
          },
        },
      },
    ]);
    expect(failed.diagnostics?.[0]?.details?.httpStatus).toBeUndefined();
    fail = false;
    const recovered = await stream(config).result();
    expect(recovered.stopReason).toBe("stop");
    expect(recovered.diagnostics).toBeUndefined();
    const aborted = await stream(config, AbortSignal.abort()).result();
    expect(aborted.stopReason).toBe("aborted");
    expect(aborted.diagnostics).toBeUndefined();
  });

  it("bounds nested causes and strips private exception values at both projections", () => {
    const nested = Object.assign(new Error("private address"), {
      code: "ECONNRESET",
    });
    const error = Object.assign(
      new TypeError("private-token", {
        cause: new Error("private", { cause: nested }),
      }),
      { code: "private-code" },
    );
    const evidence = modelTransportFailure(error, "response_body", false);
    expect(evidence).toStrictEqual({
      phase: "response_body",
      signalAborted: false,
      errorName: "TypeError",
      causeCode: "ECONNRESET",
    });
    const cycle = Object.assign(new Error("private"), {
      code: "private",
      cause: {},
    });
    cycle.cause = cycle;
    expect(modelTransportFailure(cycle, "request", true)).toStrictEqual({
      phase: "request",
      signalAborted: true,
      errorName: "Error",
    });
    const message = {
      ...fauxAssistantMessage(""),
      stopReason: "error" as const,
      errorMessage: "terminated",
      diagnostics: [
        {
          type: "okou_model_request",
          timestamp: 1,
          details: {
            // 0.86 restricts diagnostic details to JsonObject, so the hostile
            // payload is JSON-shaped; the projection must still drop it.
            transportFailure: {
              ...evidence,
              errorName: "private-name",
              errorCode: "private-code",
              cause: { name: "private-name", message: "private" },
            },
          },
        },
      ],
    };
    const projected = piModelTransportFailure(message);
    expect(projected).toStrictEqual({
      phase: "response_body",
      signalAborted: false,
      causeCode: "ECONNRESET",
    });
    expect(JSON.stringify(projected)).not.toContain("private");
    expect(
      piModelTransportFailure({ ...message, stopReason: "aborted" }),
    ).toBeUndefined();
  });

  it("forwards bytes and the identical body error without reading ahead", async () => {
    const failure = new TypeError("terminated", {
      cause: { code: "UND_ERR_SOCKET" },
    });
    let pulls = 0;
    const original = new ReadableStream<Uint8Array>(
      {
        pull(controller) {
          pulls++;
          if (pulls === 1) controller.enqueue(new Uint8Array([1, 2, 3]));
          else controller.error(failure);
        },
      },
      { highWaterMark: 0 },
    );
    const observed: unknown[] = [];
    const response = observeModelResponseBody(
      new Response(original),
      (error) => {
        observed.push(error);
      },
    );
    expect(pulls).toBe(0);
    const reader = response.body!.getReader();
    expect(await reader.read()).toStrictEqual({
      done: false,
      value: new Uint8Array([1, 2, 3]),
    });
    expect(pulls).toBe(1);
    await expect(reader.read()).rejects.toBe(failure);
    expect(observed).toStrictEqual([failure]);
    expect(original.locked).toBe(false);
    reader.releaseLock();
  });

  it("cancels a pending body read without reporting a transport failure", async () => {
    const lifecycle = new EventEmitter();
    const started = once(lifecycle, "read");
    let cancellation: unknown;
    const original = new ReadableStream<Uint8Array>(
      {
        pull() {
          lifecycle.emit("read");
        },
        cancel(reason) {
          cancellation = reason;
        },
      },
      { highWaterMark: 0 },
    );
    const observed: unknown[] = [];
    const response = observeModelResponseBody(
      new Response(original),
      (error) => {
        observed.push(error);
      },
    );
    const reader = response.body!.getReader();
    const pending = reader.read();
    await started;
    const reason = new Error("consumer cancellation");
    await reader.cancel(reason);
    expect(await pending).toStrictEqual({ done: true, value: undefined });
    expect(cancellation).toBe(reason);
    expect(observed).toStrictEqual([]);
    expect(original.locked).toBe(false);
    reader.releaseLock();
  });
});
