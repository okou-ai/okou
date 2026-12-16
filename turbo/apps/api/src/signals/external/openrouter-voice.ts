import { logger } from "../../lib/log";
import {
  onRejection,
  readBoundedResponseText,
  safeSync,
  startUntrackedBestEffortCleanup,
} from "../utils";

import {
  providerTransportReason,
  type ProviderTransportReason,
} from "./provider-transport";
import type { VoiceCompletionRequest } from "./voice-completion-types";
import { requestVoiceProvider } from "./voice-provider-request";
import {
  openRouterChat,
  mediaPart,
  parseChatCompletion,
  OPENROUTER_TEXT_MODEL,
  type AuxiliaryModel,
} from "./openrouter-models";

const L = logger("OpenRouterVoice");
export const OPENROUTER_VOICE_MAX_OUTPUT_TOKENS = 65_536;
export const VOICE_INPUT_MODEL = OPENROUTER_TEXT_MODEL;
type OpenRouterVoiceFailureReason =
  | ProviderTransportReason
  | "http"
  | "response_too_large"
  | "invalid_response"
  | "blocked"
  | "output_truncated"
  | "non_stop"
  | "empty_output"
  | "invalid_output";

type OpenRouterVoiceDiagnosticOwner = "provider" | "segment";

interface OpenRouterVoiceDiagnostics {
  readonly operation?: string;
  readonly promptTokens?: number;
  readonly candidateTokens?: number;
  readonly thoughtTokens?: number;
  readonly cachedContentTokens?: number;
  readonly totalTokens?: number;
  readonly candidateCharacters?: number;
  readonly providerModelVersion?: string;
}

export class OpenRouterVoiceError extends Error {
  constructor(
    readonly status: number,
    readonly reason: OpenRouterVoiceFailureReason,
    readonly diagnostics: OpenRouterVoiceDiagnostics = {},
    readonly diagnosticOwner: OpenRouterVoiceDiagnosticOwner = "provider",
  ) {
    super("OpenRouter voice request failed");
    this.name = "OpenRouterVoiceError";
  }

  get temporary(): boolean {
    return this.reason === "network" || this.reason === "upstream_timeout";
  }
}

export function openRouterVoiceDiagnosticFields(error: OpenRouterVoiceError) {
  const diagnostics = error.diagnostics;
  return {
    ...(diagnostics.operation === undefined
      ? {}
      : { operation: diagnostics.operation }),
    ...(diagnostics.promptTokens === undefined
      ? {}
      : { prompt_tokens: diagnostics.promptTokens }),
    ...(diagnostics.candidateTokens === undefined
      ? {}
      : { candidate_tokens: diagnostics.candidateTokens }),
    ...(diagnostics.thoughtTokens === undefined
      ? {}
      : { thought_tokens: diagnostics.thoughtTokens }),
    ...(diagnostics.cachedContentTokens === undefined
      ? {}
      : { cached_content_tokens: diagnostics.cachedContentTokens }),
    ...(diagnostics.totalTokens === undefined
      ? {}
      : { total_tokens: diagnostics.totalTokens }),
    ...(diagnostics.candidateCharacters === undefined
      ? {}
      : { candidate_chars: diagnostics.candidateCharacters }),
    ...(diagnostics.providerModelVersion === undefined
      ? {}
      : { provider_model_version: diagnostics.providerModelVersion }),
  };
}

async function openRouterIo<T>(
  pending: Promise<T>,
  signal: AbortSignal,
): Promise<T> {
  return await onRejection(pending, (error) => {
    signal.throwIfAborted();
    const reason = providerTransportReason(error);
    if (reason) {
      throw new OpenRouterVoiceError(503, reason);
    }
  });
}

function safeTokenCount(value: unknown): number | undefined {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0
    ? value
    : undefined;
}

function property(value: unknown, key: string): unknown {
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? Reflect.get(value, key)
    : undefined;
}

function safeModelVersion(value: unknown): string | undefined {
  return typeof value === "string" &&
    /^[A-Za-z0-9][A-Za-z0-9._/-]{0,127}$/u.test(value)
    ? value
    : undefined;
}

function parseVoiceResponse<T>(
  body: string,
  parseResponse: (content: string, usage: unknown) => T,
): T {
  const response = parseChatCompletion(body);
  if (!response) {
    throw new OpenRouterVoiceError(502, "invalid_response");
  }
  const { usage, text, finish } = response;
  const diagnostics: OpenRouterVoiceDiagnostics = {
    promptTokens: safeTokenCount(property(usage, "prompt_tokens")),
    candidateTokens: safeTokenCount(property(usage, "completion_tokens")),
    thoughtTokens: safeTokenCount(
      property(
        property(usage, "completion_tokens_details"),
        "reasoning_tokens",
      ),
    ),
    cachedContentTokens: safeTokenCount(
      property(property(usage, "prompt_tokens_details"), "cached_tokens"),
    ),
    totalTokens: safeTokenCount(property(usage, "total_tokens")),
    candidateCharacters: text?.length,
    providerModelVersion: safeModelVersion(response.model),
  };
  if (response.refused) {
    throw new OpenRouterVoiceError(502, "blocked", diagnostics);
  }
  if (response.tools || finish !== "stop") {
    throw new OpenRouterVoiceError(
      502,
      finish === "length" ? "output_truncated" : "non_stop",
      diagnostics,
    );
  }
  if (!text) {
    throw new OpenRouterVoiceError(502, "empty_output", diagnostics);
  }
  const result = safeSync(() => {
    return parseResponse(text, usage);
  });
  if (!("ok" in result)) {
    throw new OpenRouterVoiceError(502, "invalid_output", diagnostics);
  }
  return result.ok;
}

export async function generateOpenRouterVoice<T>(
  key: string,
  args: VoiceCompletionRequest & {
    readonly model: AuxiliaryModel;
    /** Bounds generation time as well as size; a looping model runs to this cap. */
    readonly maxOutputTokens: number;
    readonly singleAttempt?: boolean;
    readonly diagnosticOwner?: OpenRouterVoiceDiagnosticOwner;
  },
  parseResponse: (content: string, usage: unknown) => T,
  signal: AbortSignal,
): Promise<T> {
  const content =
    typeof args.content === "string"
      ? args.content
      : args.content.map((part) => {
          return part.type === "audio"
            ? mediaPart({
                mimeType: part.audio.mimeType ?? "audio/wav",
                data: part.audio.data,
              })
            : part;
        });
  const schema = args.jsonSchema;
  const body = JSON.stringify({
    model: args.model,
    messages: [
      { role: "system", content: args.systemPrompt },
      { role: "user", content },
    ],
    max_tokens: args.maxOutputTokens,
    temperature: 0,
    reasoning: { effort: "minimal", exclude: true },
    ...(schema && {
      response_format: {
        type: "json_schema",
        json_schema: {
          name: schema.name,
          strict: true,
          schema: {
            type: "object",
            additionalProperties: false,
            properties: Object.fromEntries(
              Object.entries(schema.properties).map(([key, property]) => {
                return [
                  key,
                  { type: "string", description: property.description },
                ];
              }),
            ),
            required: schema.required,
          },
        },
      },
    }),
  });
  return await onRejection(
    requestVoiceProvider(
      (requestSignal) => {
        return openRouterIo(
          openRouterChat(key, body, requestSignal),
          requestSignal,
        );
      },
      async (response) => {
        signal.throwIfAborted();
        if (!response.ok) {
          if (response.body) {
            startUntrackedBestEffortCleanup(response.body.cancel());
          }
          throw new OpenRouterVoiceError(response.status, "http");
        }
        const body = await openRouterIo(
          readBoundedResponseText(
            response,
            args.jsonSchema ? 1024 * 1024 : 2 * 1024 * 1024,
          ),
          signal,
        );
        signal.throwIfAborted();
        if (body.kind !== "text") {
          throw new OpenRouterVoiceError(502, "response_too_large");
        }
        return parseVoiceResponse(body.text, parseResponse);
      },
      {
        model: args.model,
        responseSchema: args.jsonSchema?.name,
        singleAttempt: args.singleAttempt,
      },
      signal,
    ),
    (error) => {
      signal.throwIfAborted();
      if (error instanceof OpenRouterVoiceError) {
        const ownedError = new OpenRouterVoiceError(
          error.status,
          error.reason,
          {
            ...error.diagnostics,
            operation: args.jsonSchema?.name ?? "plain_text_polish",
          },
          args.diagnosticOwner ?? "provider",
        );
        if (ownedError.diagnosticOwner === "provider") {
          L.warn("OpenRouter voice request rejected", {
            model: args.model,
            status: ownedError.status,
            reason: ownedError.reason,
            ...openRouterVoiceDiagnosticFields(ownedError),
          });
        }
        throw ownedError;
      }
    },
  );
}
