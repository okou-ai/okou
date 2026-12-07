import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import {
  MCP_ELICITATION_PATH_PREFIX,
  formatElicitationIntentMessage,
  initialElicitationContent,
  parseElicitationActionUrlParts,
  validateElicitationContent,
  type ElicitationContentValidationResult,
  type McpElicitationContent,
  type McpElicitationContentValue,
  type McpElicitationPayload,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { command, computed, state, type Command, type Computed } from "ccstate";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { runChatActionCallback$ } from "./action-callback.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
  type ChatActionParseResult,
} from "./chat-action-context.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { parseTrustedPlatformUrl } from "./trusted-platform-url.ts";

export interface ElicitationActionDescriptor {
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: McpElicitationPayload;
  readonly encodedPayload: string;
  readonly originalUrl: string;
}

export type ElicitationCardReceiptState = "pending" | "submitted";
export type ElicitationSubmittedOutcome =
  "accepted" | "declined" | "already_answered" | null;
export type ElicitationInFlightAction = "accept" | "decline" | null;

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
  readonly submittedOutcome$: Computed<ElicitationSubmittedOutcome>;
  readonly setFieldValue$: Command<
    void,
    [key: string, value: McpElicitationContentValue | undefined]
  >;
  readonly setNumericText$: Command<void, [key: string, text: string]>;
  readonly toggleMultiOption$: Command<
    void,
    [key: string, optionValue: string, checked: boolean]
  >;
  readonly submit$: Command<Promise<void>, [AbortSignal]>;
  readonly decline$: Command<Promise<void>, [AbortSignal]>;
}

type ElicitationActionCardSignalsRegistry = CardSignalsRegistry<
  ElicitationActionDescriptor,
  ElicitationActionSignals
>;

export function elicitationActionResourceKey(
  descriptor: ElicitationActionDescriptor,
): string {
  return `${MCP_ELICITATION_PATH_PREFIX}/${descriptor.requestId}?payload=${descriptor.encodedPayload}&threadId=${descriptor.threadId}`;
}

export function parseElicitationActionUrl(
  value: string,
  context: ChatActionContext | undefined,
): ChatActionParseResult<ElicitationActionDescriptor> {
  const url = parseTrustedPlatformUrl(value);
  if (!url) {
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

function createElicitationReceiptSignals(
  threadId: string,
  requestId: string,
  answeredInTranscript$: Computed<boolean>,
) {
  const receiptRevision$ = state(0);
  const receipt$ = computed(
    async (get): Promise<ElicitationCardReceiptState> => {
      if (get(answeredInTranscript$)) {
        return "submitted";
      }
      get(receiptRevision$);
      const client = get(apiClient$);
      const result = await accept(
        client(chatInputStatusContract).get({
          params: { threadId, eventId: requestId },
        }),
        [200],
      );
      return result.body.status === "unavailable" ? "pending" : "submitted";
    },
  );
  return { receiptRevision$, receipt$ };
}

export function createElicitationActionSignals(
  descriptor: ElicitationActionDescriptor,
  answeredEventIds$?: Computed<ReadonlySet<string>>,
): ElicitationActionSignals {
  const { threadId, requestId, payload } = descriptor;
  const schema = payload.requestedSchema;
  const answeredInTranscript$ = computed((get): boolean => {
    return answeredEventIds$ ? get(answeredEventIds$).has(requestId) : false;
  });
  const { receiptRevision$, receipt$ } = createElicitationReceiptSignals(
    threadId,
    requestId,
    answeredInTranscript$,
  );
  const draftSignals = createElicitationDraftSignals(payload);
  const showValidationState$ = state(false);
  const inFlightActionState$ = state<ElicitationInFlightAction>(null);
  const submittedOutcomeState$ = state<ElicitationSubmittedOutcome>(null);

  const performSendOutcome$ = command(
    async (
      { get, set },
      action: "accept" | "decline",
      validatedContent: McpElicitationContent | undefined,
      signal: AbortSignal,
    ): Promise<void> => {
      const client = get(apiClient$);
      const receipt = await accept(
        client(chatInputStatusContract).get({
          params: { threadId, eventId: requestId },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      if (receipt.body.status !== "unavailable") {
        set(submittedOutcomeState$, "already_answered");
        set(receiptRevision$, (revision) => {
          return revision + 1;
        });
        return;
      }

      const callbackPrompt = formatElicitationIntentMessage({
        elicitationId: requestId,
        title: payload.title,
        source: payload.source,
        action,
        content: validatedContent,
        requestedSchema: schema,
      });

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
      set(
        submittedOutcomeState$,
        action === "accept" ? "accepted" : "declined",
      );
      set(receiptRevision$, (revision) => {
        return revision + 1;
      });
    },
  );

  const sendOutcome$ = command(
    async (
      { get, set },
      action: "accept" | "decline",
      signal: AbortSignal,
    ): Promise<void> => {
      if (
        get(submittedOutcomeState$) !== null ||
        get(inFlightActionState$) !== null ||
        get(answeredInTranscript$)
      ) {
        return;
      }

      let validatedContent: McpElicitationContent | undefined;
      if (action === "accept") {
        set(showValidationState$, true);
        const validation = get(draftSignals.validation$);
        if (!validation.valid) {
          return;
        }
        validatedContent = validation.content;
      }

      set(inFlightActionState$, action);
      await set(performSendOutcome$, action, validatedContent, signal).finally(
        () => {
          set(inFlightActionState$, null);
        },
      );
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
    submittedOutcome$: computed((get) => {
      return get(submittedOutcomeState$);
    }),
    submit$: command(async ({ set }, signal: AbortSignal) => {
      await set(sendOutcome$, "accept", signal);
    }),
    decline$: command(async ({ set }, signal: AbortSignal) => {
      await set(sendOutcome$, "decline", signal);
    }),
  };
}

export function createElicitationActionCardSignalsRegistry(
  answeredEventIds$?: Computed<ReadonlySet<string>>,
): ElicitationActionCardSignalsRegistry {
  return createCardSignalsRegistry(
    elicitationActionResourceKey,
    (descriptor) => {
      return createElicitationActionSignals(descriptor, answeredEventIds$);
    },
  );
}
