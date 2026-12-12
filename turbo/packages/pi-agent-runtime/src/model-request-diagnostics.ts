import type {
  AssistantMessage,
  SimpleStreamOptions,
} from "@earendil-works/pi-ai";
import { AssistantMessageEventStream } from "@earendil-works/pi-ai/utils/event-stream";
import {
  classifyProviderFailure,
  classifyProviderHttpFailure,
} from "@okouai/api-contracts/contracts/provider-failure";
import {
  knownRunFailureReasonSchema,
  type KnownRunFailureReason,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { preserveProviderErrorStatus } from "./provider-error-body";
import { guardPiUpstreamErrorBody } from "./upstream-error-body";
import {
  applyFirewallAuthFailure,
  parseFirewallAuthFailure,
} from "./firewall-auth-failure";
import {
  modelTransportFailure,
  observeModelResponseBody,
  parseModelTransportFailure,
  type PiModelTransportFailure,
} from "./model-transport-diagnostics";

export type ModelRequestObservation = {
  httpStatus?: number;
  transportAttempts: number;
  failureReason?: KnownRunFailureReason;
  transportFailure?: PiModelTransportFailure;
  firewallAuthFailure?: ReturnType<typeof parseFirewallAuthFailure>;
};

function record(value: unknown): Record<string, unknown> | undefined {
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : undefined;
}

/** The error object of a failed Responses stream event, before Pi renders it as prose. */
function responsesStreamError(
  event: unknown,
): Record<string, unknown> | undefined {
  const value = record(event);
  if (value?.type === "error") return value;
  return value?.type === "response.failed"
    ? record(record(value.response)?.error)
    : undefined;
}

/** Inspect the actual response before SDKs can turn a nested message into prose. */
function observedRejectionReason(
  errorBody: string,
  httpStatus: number,
  provider: string,
): KnownRunFailureReason | undefined {
  if (httpStatus !== 400 && httpStatus !== 401) return undefined;
  try {
    const body = record(JSON.parse(errorBody) as unknown);
    if (!body) return undefined;
    if (httpStatus === 401) {
      // OpenRouter's numeric rejection identifies neither a member account nor a local auth failure.
      const error = record(body.error);
      return provider === "openrouter" &&
        error?.code === 401 &&
        error.message === "User not found."
        ? "provider_auth_failed"
        : undefined;
    }
    if (Object.keys(body).length === 1 && body.detail === "Bad Request") {
      return "provider_bad_request";
    }
  } catch {
    return undefined;
  }
  return undefined;
}

/** Decorate both native consumption paths without starting another stream pump. */
export class ModelRequestEventStream extends AssistantMessageEventStream {
  private diagnosed = false;

  constructor(
    private readonly source: AssistantMessageEventStream,
    private readonly observation: ModelRequestObservation,
  ) {
    super();
  }

  private diagnose(message: AssistantMessage): AssistantMessage {
    if (!this.diagnosed && message.stopReason === "error") {
      this.diagnosed = true;
      const { failureReason: responseReason, ...requestObservation } =
        this.observation;
      const terminalReason = classifyProviderFailure(
        message.errorMessage ?? "",
        this.observation.httpStatus,
      );
      // Opaque request rejection must not outrank any semantic failure evidence.
      const observedReason =
        responseReason === "provider_bad_request" ? undefined : responseReason;
      const failureReason =
        terminalReason === "provider_queue_timeout" &&
        (observedReason === undefined ||
          observedReason === "provider_server_error" ||
          observedReason === "provider_overloaded")
          ? terminalReason
          : (observedReason ?? terminalReason);
      applyFirewallAuthFailure(message, this.observation.firewallAuthFailure);
      message.diagnostics = [
        ...(message.diagnostics ?? []),
        {
          type: "okou_model_request",
          timestamp: Date.now(),
          details: {
            ...requestObservation,
            ...(failureReason ? { failureReason } : {}),
          },
        },
      ];
    }
    return message;
  }

  override async *[Symbol.asyncIterator]() {
    for await (const event of this.source) {
      if (event.type === "error") this.diagnose(event.error);
      yield event;
    }
  }

  override async result(): Promise<AssistantMessage> {
    return this.diagnose(await this.source.result());
  }
}

/** Retain content-free provider and transport evidence before SDK normalization. */
export function streamWithModelRequestDiagnostics(
  start: (
    fetch: NonNullable<SimpleStreamOptions["fetch"]>,
    observeResponsesEvent: (event: unknown) => void,
  ) => AssistantMessageEventStream,
  fetchImpl: NonNullable<SimpleStreamOptions["fetch"]>,
  signal: AbortSignal | undefined,
  provider: string,
): AssistantMessageEventStream {
  const observation: ModelRequestObservation = { transportAttempts: 0 };
  const observedFetch: NonNullable<SimpleStreamOptions["fetch"]> = async (
    input,
    init,
  ) => {
    observation.transportAttempts++;
    // A later network failure must not inherit an earlier response's status.
    observation.httpStatus = undefined;
    observation.failureReason = undefined;
    observation.transportFailure = undefined;
    observation.firewallAuthFailure = undefined;
    let response: Response;
    try {
      response = await fetchImpl(input, init);
    } catch (error) {
      observation.transportFailure = modelTransportFailure(
        error,
        "request",
        signal?.aborted === true,
      );
      throw error;
    }
    observation.httpStatus = response.status;
    observation.failureReason = classifyProviderHttpFailure(response.status);
    return observeModelResponseBody(response, (error) => {
      observation.transportFailure = modelTransportFailure(
        error,
        "response_body",
        signal?.aborted === true,
      );
    });
  };
  // Pi renders a failed Responses event as `<code>: <message>` prose. Classify
  // its error object the way Chat Completions keeps an HTTP 200 stream error.
  const observeResponsesEvent = (event: unknown) => {
    const error = responsesStreamError(event);
    if (!error) return;
    observation.failureReason = classifyProviderFailure(
      JSON.stringify({ error: { code: error.code, message: error.message } }),
      observation.httpStatus,
    );
  };
  const source = start(
    preserveProviderErrorStatus(
      guardPiUpstreamErrorBody(observedFetch),
      (status, body) => {
        observation.firewallAuthFailure = parseFirewallAuthFailure(
          status,
          body,
        );
        observation.failureReason = observation.firewallAuthFailure
          ? "firewall_auth_failed"
          : (classifyProviderFailure(body, status) ??
            observedRejectionReason(body, status, provider));
      },
    ),
    observeResponsesEvent,
  );
  return new ModelRequestEventStream(source, observation);
}

/** Transport evidence belongs only to the selected failed model message. */
export function piModelTransportFailure(
  message: AssistantMessage,
): PiModelTransportFailure | undefined {
  if (message.stopReason !== "error") return undefined;
  const diagnostic = message.diagnostics
    ?.slice()
    .reverse()
    .find((item) => {
      return item.type === "okou_model_request";
    });
  return parseModelTransportFailure(diagnostic?.details?.transportFailure);
}

/** Read only our bounded runtime diagnostic; provider prose is never a reason token. */
export function piModelFailureReason(
  message: AssistantMessage,
): KnownRunFailureReason | undefined {
  if (message.stopReason === "length") return "output_token_limit";
  if (message.stopReason !== "error") return undefined;
  const diagnostic = message.diagnostics
    ?.slice()
    .reverse()
    .find((item) => {
      return item.type === "okou_model_request";
    });
  const reason = knownRunFailureReasonSchema.safeParse(
    diagnostic?.details?.failureReason,
  );
  return reason.success
    ? reason.data
    : classifyProviderFailure(message.errorMessage ?? "");
}
