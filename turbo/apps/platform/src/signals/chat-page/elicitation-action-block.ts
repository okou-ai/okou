import { mcpConnectorsContract } from "@okouai/api-contracts/client/mcp-connectors";
import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import {
  MCP_ELICITATION_PATH_PREFIX,
  formatElicitationIntentMessage,
  initialElicitationContent,
  parseElicitationActionUrlParts,
  validateElicitationContent,
  type ElicitationContentValidationResult,
  type McpElicitationAction,
  type McpElicitationContentValue,
  type McpElicitationPayload,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { command, computed, state, type Command, type Computed } from "ccstate";

import { accept } from "../../lib/accept.ts";
import { reverify$ } from "../reverification.ts";
import { apiClient$ } from "../api-client.ts";
import {
  type CardInputReceipts,
  runChatActionCallback$,
} from "./action-callback.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
  type ChatActionParseResult,
} from "./chat-action-context.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface ElicitationActionDescriptor {
  readonly requestId: string;
  readonly confirmation?: {
    readonly token: string;
    readonly source: "okou" | "provider";
  };
  readonly threadId: string;
  readonly payload: McpElicitationPayload;
  readonly encodedPayload: string;
  readonly originalUrl: string;
}

export type ElicitationCardReceiptState =
  "pending" | "submitted" | "unavailable";
export type ElicitationInFlightAction = McpElicitationAction | null;

export interface ElicitationActionSignals extends ElicitationActionDescriptor {
  readonly answeredInTranscript$: Computed<boolean>;
  readonly receipt$: Computed<Promise<ElicitationCardReceiptState>>;
  readonly draft$: Computed<
    Readonly<Record<string, McpElicitationContentValue | undefined>>
  >;
  readonly numericText$: Computed<Readonly<Record<string, string>>>;
  readonly validation$: Computed<ElicitationContentValidationResult>;
  readonly showValidation$: Computed<boolean>;
  readonly inFlightAction$: Computed<ElicitationInFlightAction>;
  readonly setFieldValue$: Command<
    void,
    [key: string, value: McpElicitationContentValue | undefined]
  >;
  readonly setNumericText$: Command<void, [key: string, text: string]>;
  readonly toggleMultiOption$: Command<
    void,
    [key: string, optionValue: string, checked: boolean]
  >;
  readonly respond$: Command<
    Promise<void>,
    [McpElicitationAction, AbortSignal]
  >;
}

type ElicitationActionCardSignalsRegistry = CardSignalsRegistry<
  ElicitationActionDescriptor,
  ElicitationActionSignals
>;

function elicitationActionResourceKey(
  descriptor: ElicitationActionDescriptor,
): string {
  return `${MCP_ELICITATION_PATH_PREFIX}/${descriptor.requestId}?payload=${descriptor.encodedPayload}&threadId=${descriptor.threadId}`;
}

export function parseElicitationActionUrl(
  { url, value }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): ChatActionParseResult<ElicitationActionDescriptor> {
  if (!value.includes(`${MCP_ELICITATION_PATH_PREFIX}/`)) {
    return { status: "unrelated" };
  }
  if (!url.pathname.startsWith(`${MCP_ELICITATION_PATH_PREFIX}/`)) {
    return { status: "unrelated" };
  }

  const parts = parseElicitationActionUrlParts(url, value);
  if (
    !parts ||
    !context ||
    !chatActionIdMatches(parts.threadId, context.threadId)
  ) {
    return { status: "invalid", originalUrl: value };
  }

  return {
    status: "valid",
    descriptor: {
      requestId: parts.requestId,
      threadId: context.threadId.toLowerCase(),
      payload: parts.payload,
      encodedPayload: parts.encodedPayload,
      originalUrl: value,
    },
  };
}

function initialNumericTexts(
  payload: McpElicitationPayload,
): Record<string, string> {
  const initial: Record<string, string> = {};
  for (const [key, field] of Object.entries(
    payload.requestedSchema.properties,
  )) {
    if (field.type === "number" || field.type === "integer") {
      initial[key] = field.default !== undefined ? String(field.default) : "";
    }
  }
  return initial;
}

function resolveNumericDraftValue(rawText: string): number | undefined {
  const trimmed = rawText.trim();
  if (trimmed === "") {
    return undefined;
  }
  const parsed = Number(trimmed);
  return Number.isFinite(parsed) ? parsed : Number.NaN;
}

function createElicitationDraftSignals(payload: McpElicitationPayload) {
  const schema = payload.requestedSchema;
  const draftState$ = state<
    Record<string, McpElicitationContentValue | undefined>
  >(initialElicitationContent(schema));
  const numericTextState$ = state<Record<string, string>>(
    initialNumericTexts(payload),
  );

  const effectiveContent$ = computed((get): Record<string, unknown> => {
    const draft = get(draftState$);
    const numericTexts = get(numericTextState$);
    const merged: Record<string, unknown> = { ...draft };
    for (const [key, field] of Object.entries(schema.properties)) {
      if (field.type === "number" || field.type === "integer") {
        merged[key] = resolveNumericDraftValue(numericTexts[key] ?? "");
      }
    }
    return merged;
  });

  const validation$ = computed((get): ElicitationContentValidationResult => {
    return validateElicitationContent(schema, get(effectiveContent$));
  });

  const setFieldValue$ = command(
    ({ set }, key: string, value: McpElicitationContentValue | undefined) => {
      set(draftState$, (current) => {
        return { ...current, [key]: value };
      });
    },
  );

  const setNumericText$ = command(({ set }, key: string, text: string) => {
    set(numericTextState$, (current) => {
      return { ...current, [key]: text };
    });
  });

  const toggleMultiOption$ = command(
    ({ set }, key: string, optionValue: string, checked: boolean) => {
      set(draftState$, (current) => {
        const existing = Array.isArray(current[key]) ? current[key] : [];
        const next = checked
          ? existing.includes(optionValue)
            ? existing
            : [...existing, optionValue]
          : existing.filter((item) => {
              return item !== optionValue;
            });
        return { ...current, [key]: next };
      });
    },
  );

  return {
    draft$: computed((get) => {
      return get(draftState$);
    }),
    numericText$: computed((get) => {
      return get(numericTextState$);
    }),
    validation$,
    setFieldValue$,
    setNumericText$,
    toggleMultiOption$,
  };
}

const elicitationCallbackPrompt$ = command(
  async (
    { get, set },
    descriptor: ElicitationActionDescriptor,
    result: McpElicitationResult,
    signal: AbortSignal,
  ) => {
    const { threadId, requestId, payload } = descriptor;
    if (
      descriptor.confirmation?.source === "okou" &&
      result.action === "accept"
    ) {
      await set(reverify$, signal);
      signal.throwIfAborted();
    }
    return descriptor.confirmation
      ? (
          await accept(
            get(apiClient$)(mcpConnectorsContract).answerToolForm({
              body: {
                requestId,
                threadId,
                token: descriptor.confirmation.token,
                answer: result,
              },
              fetchOptions: { signal },
            }),
            [200],
            signal,
          )
        ).body.message
      : formatElicitationIntentMessage({
          elicitationId: requestId,
          title: payload.title,
          source: payload.source,
          ...result,
          requestedSchema: payload.requestedSchema,
        });
  },
);

export function createElicitationActionSignals(
  descriptor: ElicitationActionDescriptor,
  receipts$?: CardInputReceipts,
): ElicitationActionSignals {
  const { threadId, requestId, payload } = descriptor;
  const answeredInTranscript$ = computed((get): boolean => {
    return receipts$ ? get(receipts$).has(requestId) : false;
  });
  const draftSignals = createElicitationDraftSignals(payload);
  const showValidationState$ = state(false);
  const inFlightActionState$ = state<ElicitationInFlightAction>(null);
  const submitted$ = state(false);
  const receipt$ = computed(
    async (get): Promise<ElicitationCardReceiptState> => {
      const answered = get(submitted$) || get(answeredInTranscript$);
      const client = get(apiClient$);
      if (answered) {
        return "submitted";
      }
      const result = await accept(
        client(chatInputStatusContract).get({
          params: { threadId, eventId: requestId },
        }),
        [200, 404],
      );
      if (result.status === 404) {
        return "unavailable";
      }
      return result.body.status === "unavailable" ? "pending" : "submitted";
    },
  );

  const performSendOutcome$ = command(
    async (
      { set },
      result: McpElicitationResult,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();

      const callbackPrompt = await set(
        elicitationCallbackPrompt$,
        descriptor,
        result,
        signal,
      );
      signal.throwIfAborted();
      await set(
        runChatActionCallback$,
        {
          threadId,
          callbackPrompt,
          callbackIds: {
            clientEventId: requestId,
            chatThreadSortEventId: requestId,
          },
        },
        signal,
      );
      // The send API also acknowledges duplicate event IDs. Only the chat
      // message records which answer won a race between tabs.
      set(submitted$, true);
    },
  );

  const respond$ = command(
    async (
      { get, set },
      action: McpElicitationAction,
      signal: AbortSignal,
    ): Promise<void> => {
      if (
        get(submitted$) ||
        get(inFlightActionState$) !== null ||
        get(answeredInTranscript$)
      ) {
        return;
      }

      let result: McpElicitationResult;
      if (action === "accept") {
        set(showValidationState$, true);
        const validation = get(draftSignals.validation$);
        if (!validation.valid) {
          return;
        }
        result = { action, content: validation.content };
      } else {
        set(showValidationState$, false);
        result = { action };
      }

      set(inFlightActionState$, action);
      await set(performSendOutcome$, result, signal).finally(() => {
        set(inFlightActionState$, null);
      });
    },
  );

  return {
    ...descriptor,
    answeredInTranscript$,
    receipt$,
    ...draftSignals,
    showValidation$: computed((get) => {
      return get(showValidationState$);
    }),
    inFlightAction$: computed((get) => {
      return get(inFlightActionState$);
    }),
    respond$,
  };
}

export function createElicitationActionCardSignalsRegistry(
  receipts$?: CardInputReceipts,
): ElicitationActionCardSignalsRegistry {
  return createCardSignalsRegistry(
    elicitationActionResourceKey,
    (descriptor) => {
      return createElicitationActionSignals(descriptor, receipts$);
    },
  );
}
