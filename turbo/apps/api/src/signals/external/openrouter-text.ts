import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  onRejection,
  readBoundedResponseText,
  startUntrackedBestEffortCleanup,
} from "../utils";

import { deadlineAfter } from "../../lib/time";
import { providerTransportReason } from "./provider-transport";
import { readForbiddenDiagnostics } from "./openrouter-forbidden";
import {
  OPENROUTER_TEXT_MODEL,
  openRouterChatRequest,
  mediaPart,
  parseChatCompletion,
  type AuxiliaryModel,
} from "./openrouter-models";

/** Thinking and visible output share this budget. */
export const OPENROUTER_AUXILIARY_MAX_TOKENS = 2048;
const RESPONSE_MAX_BYTES = 256 * 1024;

export type OpenRouterTextMessage = {
  readonly content: string;
} & (
  | { readonly role: "system" | "assistant" }
  | {
      readonly role: "user";
      readonly media?: readonly {
        readonly mimeType: string;
        readonly data: string;
      }[];
    }
);

type OpenRouterTextFailureReason =
  | "rate_limited"
  | "upstream_timeout"
  | "network"
  | "provider_unavailable"
  | "invalid_request"
  | "auth"
  | "output_truncated"
  | "unexpected_tool_calls"
  | "invalid_output";

export class OpenRouterTextError extends Error {
  constructor(
    readonly reason: OpenRouterTextFailureReason,
    readonly status?: number,
    readonly forbidden?: Awaited<ReturnType<typeof readForbiddenDiagnostics>>,
  ) {
    super("OpenRouter text generation failed");
    this.name = "OpenRouterTextError";
  }
}

interface TextTarget {
  readonly key: string;
  readonly model: AuxiliaryModel;
}

interface OpenRouterTextOptions {
  readonly temperature?: number;
  readonly acceptTruncatedText?: boolean;
  readonly diagnoseForbidden?: boolean;
  /** The feature still validates the result. */
  readonly responseJsonSchema?: Readonly<Record<string, unknown>>;
  readonly timeoutMs?: number;
}

interface OpenRouterTextGeneration {
  readonly text: string;
  readonly truncated: boolean;
}

function parseGeneration(
  body: string,
  acceptTruncatedText: boolean,
): OpenRouterTextGeneration {
  const result = parseChatCompletion(body);
  if (!result) {
    throw new OpenRouterTextError("invalid_output");
  }
  if (result.tools) {
    throw new OpenRouterTextError("unexpected_tool_calls");
  }
  const truncated = result.finish === "length";
  if (truncated && !acceptTruncatedText) {
    throw new OpenRouterTextError("output_truncated");
  }
  if (result.refused || (!truncated && result.finish !== "stop")) {
    throw new OpenRouterTextError("invalid_output");
  }
  const text = result.text;
  if (!text) {
    throw new OpenRouterTextError(
      truncated ? "output_truncated" : "invalid_output",
    );
  }
  return { text, truncated };
}

function httpReason(status: number): OpenRouterTextFailureReason {
  if (status === 401 || status === 403) {
    return "auth";
  }
  if (status === 429) {
    return "rate_limited";
  }
  if (status === 408 || status === 504) {
    return "upstream_timeout";
  }
  if (status >= 500) {
    return "provider_unavailable";
  }
  return "invalid_request";
}

function createOpenRouterRequestSignal(
  signal: AbortSignal | undefined,
  timeoutMs: number | undefined,
) {
  const timeoutSignal =
    timeoutMs !== undefined ? deadlineAfter(timeoutMs) : undefined;
  const requestSignal =
    signal && timeoutSignal
      ? AbortSignal.any([signal, timeoutSignal])
      : (signal ?? timeoutSignal ?? new AbortController().signal);
  const throwIfAborted = (body?: ReadableStream<Uint8Array> | null) => {
    if (!signal?.aborted && !timeoutSignal?.aborted) {
      return;
    }
    if (body) {
      startUntrackedBestEffortCleanup(body.cancel());
    }
    signal?.throwIfAborted();
    throw new OpenRouterTextError("upstream_timeout");
  };
  return { requestSignal, throwIfAborted };
}

export async function generateOpenRouterTextResult(
  { key, model }: TextTarget,
  messages: readonly OpenRouterTextMessage[],
  maxTokens: number,
  options: OpenRouterTextOptions | undefined,
  signal?: AbortSignal,
): Promise<OpenRouterTextGeneration> {
  signal?.throwIfAborted();
  const { requestSignal, throwIfAborted } = createOpenRouterRequestSignal(
    signal,
    options?.timeoutMs,
  );
  const lite = model === OPENROUTER_TEXT_MODEL;
  const bodyJson = JSON.stringify({
    model,
    messages: messages.map((message) => {
      if (message.role !== "user" || !message.media?.length) {
        return { role: message.role, content: message.content };
      }
      return {
        role: message.role,
        content: [
          { type: "text", text: message.content },
          ...message.media.map(mediaPart),
        ],
      };
    }),
    max_tokens: maxTokens,
    reasoning: { effort: lite ? "minimal" : "low", exclude: true },
    ...(lite ? { temperature: options?.temperature ?? 0.3 } : {}),
    ...(options?.responseJsonSchema
      ? {
          response_format: {
            type: "json_schema",
            json_schema: { name: "result", schema: options.responseJsonSchema },
          },
        }
      : {}),
  });
  const request = openRouterChatRequest(key, bodyJson, requestSignal);
  if (options?.diagnoseForbidden) {
    request.headers.set("X-OpenRouter-Metadata", "enabled");
  }
  const response = await onRejection(
    accept(fetch(request), options?.diagnoseForbidden ? [200, 403] : [200]),
    (error) => {
      if (error instanceof HttpStatusError && error.response.body) {
        startUntrackedBestEffortCleanup(error.response.body.cancel());
      }
      throwIfAborted();
      if (error instanceof HttpStatusError) {
        throw new OpenRouterTextError(httpReason(error.status), error.status);
      }
      const reason = providerTransportReason(error);
      if (reason) {
        throw new OpenRouterTextError(reason);
      }
    },
  );
  throwIfAborted(response.body);
  if (response.status === 403) {
    const forbidden = await readForbiddenDiagnostics(response, requestSignal);
    // Caller cancellation wins, but a diagnostic timeout cannot erase a known 403.
    signal?.throwIfAborted();
    throw new OpenRouterTextError(
      httpReason(response.status),
      response.status,
      forbidden,
    );
  }
  const body = await onRejection(
    readBoundedResponseText(response, RESPONSE_MAX_BYTES, requestSignal),
    (error) => {
      throwIfAborted();
      const reason = providerTransportReason(error);
      if (reason) {
        throw new OpenRouterTextError(reason);
      }
    },
  );
  throwIfAborted();
  if (body.kind !== "text") {
    throw new OpenRouterTextError("invalid_output");
  }
  return parseGeneration(body.text, options?.acceptTruncatedText === true);
}

export async function generateOpenRouterText(
  target: TextTarget,
  messages: readonly OpenRouterTextMessage[],
  maxTokens: number,
  options: OpenRouterTextOptions | undefined,
  signal?: AbortSignal,
): Promise<string> {
  return (
    await generateOpenRouterTextResult(
      target,
      messages,
      maxTokens,
      options,
      signal,
    )
  ).text;
}
