import type {
  Api,
  AssistantMessageEventStream,
  Model,
  TranscriptContext,
} from "@earendil-works/pi-ai";
import { clampThinkingLevel } from "@earendil-works/pi-ai";
import { streamSimple as streamSimpleCompletions } from "@earendil-works/pi-ai/api/openai-completions";
import {
  stream as streamResponses,
  streamSimple as streamSimpleResponses,
} from "@earendil-works/pi-ai/api/openai-responses";
import { buildBaseOptions } from "@earendil-works/pi-ai/api/simple-options";
import { isCompletionsModel, isResponsesModel } from "./model-catalog";
import { streamWithModelRequestDiagnostics } from "./model-request-diagnostics";
import { PiImageHistory } from "./image-history";
import {
  observePiResponseStatus,
  type PiAgentStreamOptions,
} from "./stream-options";
import type { PiAgentStreamConfig } from "./types";

const PI_AGENT_USER_AGENT = "okou-pi-agent/1.0";

function streamSimpleResponsesWithPolicy(
  model: Model<"openai-responses">,
  context: TranscriptContext,
  options?: PiAgentStreamOptions,
): AssistantMessageEventStream {
  const serviceTier = options?.serviceTier;
  if (serviceTier !== undefined && serviceTier !== "priority") {
    throw new Error("Pi public Responses service tier only accepts priority");
  }
  const base = buildBaseOptions(model, context, options, options?.apiKey);
  const clampedReasoning =
    options?.reasoning === undefined
      ? undefined
      : clampThinkingLevel(model, options.reasoning);
  return streamResponses(model, context, {
    ...base,
    reasoningEffort: clampedReasoning === "off" ? undefined : clampedReasoning,
    serviceTier,
  });
}

const piAgentStream = (
  model: Model<"openai-responses">,
  context: TranscriptContext,
  options?: PiAgentStreamOptions,
): AssistantMessageEventStream => {
  if (options?.serviceTier === undefined) {
    return streamSimpleResponses(model, context, options);
  }
  return streamSimpleResponsesWithPolicy(model, context, options);
};

/** Type bridge for Pi's API-generic provider registration callback. */
export const piAgentRegisteredStream = (
  model: Model<Api>,
  context: TranscriptContext,
  options?: PiAgentStreamOptions,
): AssistantMessageEventStream => {
  if (isCompletionsModel(model)) {
    return streamSimpleCompletions(model, context, options);
  }
  if (!isResponsesModel(model)) {
    throw new Error(
      `Pi runtime requires openai-responses or openai-completions, got ${model.api}`,
    );
  }
  return piAgentStream(model, context, options);
};

/** Apply API-owned per-request policy to Sandbox turns. */
export function piAgentStreamForConfig(
  config: PiAgentStreamConfig,
  imageHistory = new PiImageHistory(),
): typeof piAgentRegisteredStream {
  return (model, context, options) => {
    const boundedContext = imageHistory.boundContext(context);
    const configuredOptions = {
      ...options,
      headers: {
        ...options?.headers,
        "User-Agent": PI_AGENT_USER_AGENT,
      },
      // The immutable route owns tier even when standard omits it.
      serviceTier: config.serviceTier,
    };
    const start = (
      fetch: NonNullable<PiAgentStreamOptions["fetch"]>,
      observeResponsesEvent: (event: unknown) => void,
    ) => {
      // Observe transport evidence before a body guard can consume or reject it.
      // Every public route still drops markup and bounds opaque upstream errors.
      const responseOptions = {
        ...configuredOptions,
        fetch,
      };
      if (config.dialect === "openai-completions") {
        if (!isCompletionsModel(model)) {
          throw new Error(
            `Pi Chat Completions route received unexpected ${model.api} model`,
          );
        }
        return streamSimpleCompletions(model, boundedContext, {
          ...responseOptions,
          ...(config.sessionAffinityKey === undefined
            ? {}
            : { sessionId: config.sessionAffinityKey }),
        });
      }
      if (!isResponsesModel(model)) {
        throw new Error(
          `Pi public Responses route received unexpected ${model.api} model`,
        );
      }
      return piAgentStream(model, boundedContext, {
        ...responseOptions,
        // Chain after the caller's hook: an event it rejects never reaches Pi,
        // so it is not classified either.
        onProviderStreamEvent: async (event, eventModel) => {
          await configuredOptions.onProviderStreamEvent?.(event, eventModel);
          observeResponsesEvent(event);
        },
      });
    };
    const fetch = observePiResponseStatus(
      configuredOptions.fetch ?? globalThis.fetch,
      configuredOptions.onObservedResponseStatus,
    );
    return streamWithModelRequestDiagnostics(
      start,
      fetch,
      configuredOptions.signal,
      model.provider,
    );
  };
}
