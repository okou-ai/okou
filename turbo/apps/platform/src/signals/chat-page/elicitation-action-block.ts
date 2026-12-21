import { mcpConnectorsContract } from "@okouai/api-contracts/client/mcp-connectors";
import type { ToolConfirmation } from "@okouai/api-contracts/contracts/mcp-connectors";
import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import {
  MCP_ELICITATION_PATH_PREFIX,
  formatElicitationIntentMessage,
  initialElicitationContent,
  isSingleSelectEnumField,
  parseElicitationActionUrlParts,
  validateElicitationContent,
  type ElicitationContentValidationResult,
  type McpElicitationAction,
  type McpElicitationContentValue,
  type McpElicitationPayload,
  type McpElicitationResult,
  type ParsedElicitationActionUrl,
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
import { questionAnswerDocument } from "./chat-question-answer.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface ElicitationActionDescriptor extends ParsedElicitationActionUrl {
  readonly originalUrl: string;
}

interface ElicitationForm extends ElicitationActionDescriptor {
  readonly confirmation?: ToolConfirmation;
}

export interface ElicitationActionSignals {
  readonly questionDescriptor?: ElicitationActionDescriptor;
  readonly form$: Computed<ElicitationFormSignals | null | undefined>;
  readonly answeredInTranscript$: Computed<boolean>;
  readonly load$: Command<Promise<boolean>, [AbortSignal]>;
}

export type ElicitationCardReceiptState =
  "pending" | "submitted" | "unavailable";
export type ElicitationResponseAction = McpElicitationAction | "notify";
export type ElicitationInFlightAction = ElicitationResponseAction | null;
type ElicitationResponse = { readonly question?: boolean } & (
  | { readonly action: "accept"; readonly approvalChoice?: string }
  | { readonly action: Exclude<ElicitationResponseAction, "accept"> }
);

export interface ElicitationFormSignals {
  readonly threadId: string;
  readonly payload: McpElicitationPayload;
  readonly toolContext?: string;
  readonly currentStep$: Computed<number>;
  readonly setPointerInput$: Command<void, [boolean]>;
  readonly moveStep$: Command<boolean, ["previous" | "next" | "auto"]>;
  readonly answeredInTranscript$: Computed<boolean>;
  readonly receipt$: Computed<Promise<ElicitationCardReceiptState>>;
  readonly savedDecision$: Computed<"approved" | "refused" | null>;
  readonly draft$: Computed<
    Readonly<Record<string, McpElicitationContentValue | undefined>>
  >;
  readonly numericText$: Computed<Readonly<Record<string, string>>>;
  readonly validation$: Computed<ElicitationContentValidationResult>;
  readonly showValidation$: Computed<boolean>;
  readonly inFlightAction$: Computed<ElicitationInFlightAction>;
  readonly updateFieldValue$: Command<
    void,
    [
      key: string,
      value: McpElicitationContentValue | undefined,
      autoAdvance: boolean,
    ]
  >;
  readonly setNumericText$: Command<void, [key: string, text: string]>;
  readonly toggleMultiOption$: Command<
    void,
    [key: string, optionValue: string, checked: boolean]
  >;
  readonly respond$: Command<Promise<void>, [ElicitationResponse, AbortSignal]>;
}

type ElicitationActionCardSignalsRegistry = CardSignalsRegistry<
  ElicitationActionDescriptor,
  ElicitationActionSignals
>;

function elicitationActionResourceKey(
  descriptor: ElicitationActionDescriptor,
): string {
  // Only ordinary forms take their identity from the link's field definitions.
  const payload = descriptor.payload.confirmation ?? descriptor.encodedPayload;
  return [descriptor.requestId, descriptor.threadId, payload].join("/");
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
      ...parts,
      threadId: context.threadId.toLowerCase(),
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

function createElicitationCallbackSignals(descriptor: ElicitationForm) {
  const { threadId, requestId, payload } = descriptor;
  const confirmation$ = state(descriptor.confirmation);
  const answerUnconfirmed$ = state(false);
  const savedDecision$ = computed((get) => {
    const form = get(confirmation$);
    if (!form || !("callback" in form)) {
      return null;
    }
    return form.callback.refused ? ("refused" as const) : ("approved" as const);
  });

  const prepareCallback$ = command(
    async (
      { get, set },
      result: McpElicitationResult | "notify",
      signal: AbortSignal,
    ) => {
      const form = get(confirmation$);
      if (result === "notify") {
        return form && "callback" in form ? form.callback.message : null;
      }
      if (!form) {
        return formatElicitationIntentMessage({
          elicitationId: requestId,
          title: payload.title,
          source: payload.source,
          ...result,
          requestedSchema: payload.requestedSchema,
        });
      }
      if ("callback" in form) {
        return null;
      }
      // A lost POST response can hide a committed answer. Reconcile it before
      // another attempt, and let the user explicitly notify Chat if it won.
      if (get(answerUnconfirmed$)) {
        const current = await accept(
          get(apiClient$)(mcpConnectorsContract).toolForm({
            query: { requestId, threadId },
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
        signal.throwIfAborted();
        if ("callback" in current.body) {
          set(confirmation$, current.body);
          return null;
        }
      }
      if (form.source === "okou" && result.action === "accept") {
        if (!(await set(reverify$, signal))) {
          return null;
        }
        signal.throwIfAborted();
      }
      set(answerUnconfirmed$, true);
      const response = await accept(
        get(apiClient$)(mcpConnectorsContract).answerToolForm({
          body: { requestId, threadId, token: form.token, answer: result },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(confirmation$, { payload, callback: response.body });
      return response.body.message;
    },
  );

  return { savedDecision$, prepareCallback$ };
}

export const WORKSPACE_SOURCE =
  /^(?:gmail|google-(?:workspace|drive|calendar|contacts|docs|sheets|forms|meet|slides|tasks|chat|people))$/u;

function isChatQuestion(
  payload: ElicitationActionDescriptor["payload"],
): boolean {
  const { properties } = payload.requestedSchema;
  return (
    !payload.confirmation &&
    Object.keys(properties).length > 0 &&
    !(
      payload.source &&
      WORKSPACE_SOURCE.test(payload.source) &&
      ("decision" in properties || "approval_choice" in properties)
    )
  );
}

export function createElicitationActionSignals(
  descriptor: ElicitationActionDescriptor,
  receipts$?: CardInputReceipts,
): ElicitationActionSignals {
  const { threadId, requestId } = descriptor;
  const answeredInTranscript$ = computed((get): boolean => {
    return receipts$ ? get(receipts$).has(requestId) : false;
  });
  // Member links are references. Never build an editable form from their URL.
  const formState$ = state<ElicitationFormSignals | null | undefined>(
    descriptor.payload.confirmation === "member"
      ? undefined
      : createElicitationFormSignals(descriptor, answeredInTranscript$),
  );
  const load$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(formState$) === undefined) {
      const response = await accept(
        get(apiClient$)(mcpConnectorsContract).toolForm({
          query: { threadId, requestId },
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
      );
      signal.throwIfAborted();
      if (get(formState$) === undefined) {
        set(
          formState$,
          response.status === 404
            ? null
            : createElicitationFormSignals(
                {
                  ...descriptor,
                  payload: response.body.payload,
                  confirmation: response.body,
                },
                answeredInTranscript$,
              ),
        );
      }
    }
    return get(formState$) !== null;
  });
  return {
    questionDescriptor: isChatQuestion(descriptor.payload)
      ? descriptor
      : undefined,
    form$: computed((get) => {
      return get(formState$);
    }),
    answeredInTranscript$,
    load$,
  };
}

function createQuestionSignals(
  payload: McpElicitationPayload,
  draft: ReturnType<typeof createElicitationDraftSignals>,
  locked$: Computed<boolean>,
  savedDecision$: ElicitationFormSignals["savedDecision$"],
) {
  const { validation$ } = draft;
  const showValidationState$ = state(false);
  const keys = Object.keys(payload.requestedSchema.properties);
  const step$ = state(0);
  // Arrow keys also change the selected radio. Only pointer choices advance.
  const pointerInput$ = state(false);
  const moveStep$ = command(
    ({ get, set }, direction: "previous" | "next" | "auto") => {
      const index = get(step$);
      const next = direction === "previous" ? index - 1 : index + 1;
      if (
        next < 0 ||
        next >= keys.length ||
        (direction === "auto" && !get(pointerInput$)) ||
        get(locked$)
      ) {
        return false;
      }
      if (direction !== "previous") {
        const validation = get(validation$);
        if (
          !validation.valid &&
          Object.hasOwn(validation.fieldIssues, keys[index]!)
        ) {
          set(showValidationState$, true);
          return false;
        }
      }
      set(showValidationState$, false);
      set(pointerInput$, false);
      set(step$, next);
      return true;
    },
  );
  const updateFieldValue$ = command(
    (
      { get, set },
      key: string,
      value: McpElicitationContentValue | undefined,
      autoAdvance: boolean,
    ) => {
      if (get(locked$) || get(savedDecision$) !== null) {
        return;
      }
      set(draft.setFieldValue$, key, value);
      if (
        autoAdvance &&
        typeof value === "string" &&
        isSingleSelectEnumField(payload.requestedSchema.properties[key]!)
      ) {
        set(moveStep$, "auto");
      }
    },
  );
  const validateSubmission$ = command(({ get, set }) => {
    const validation = get(validation$);
    set(showValidationState$, true);
    if (!validation.valid) {
      const firstInvalid = keys.findIndex((key) => {
        return Object.hasOwn(validation.fieldIssues, key);
      });
      if (firstInvalid !== -1) {
        set(step$, firstInvalid);
      }
    }
    return validation;
  });
  return {
    updateFieldValue$,
    validateSubmission$,
    showValidationState$,
    currentStep$: computed((get) => {
      return get(step$);
    }),
    setPointerInput$: command(({ set }, pointer: boolean) => {
      set(pointerInput$, pointer);
    }),
    moveStep$,
  };
}

function createElicitationFormSignals(
  descriptor: ElicitationForm,
  answeredInTranscript$: Computed<boolean>,
): ElicitationFormSignals {
  const { threadId, requestId, payload } = descriptor;
  const draft = createElicitationDraftSignals(payload);
  const { setFieldValue$, ...draftSignals } = draft;
  const inFlightActionState$ = state<ElicitationInFlightAction>(null);
  const { savedDecision$, prepareCallback$ } =
    createElicitationCallbackSignals(descriptor);
  const submitted$ = state(false);
  const locked$ = computed((get) => {
    return (
      get(submitted$) ||
      get(inFlightActionState$) !== null ||
      get(answeredInTranscript$)
    );
  });
  const { validateSubmission$, showValidationState$, ...steps } =
    createQuestionSignals(payload, draft, locked$, savedDecision$);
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
      result: McpElicitationResult | "notify",
      question: boolean,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();

      const callbackPrompt = await set(prepareCallback$, result, signal);
      signal.throwIfAborted();
      if (callbackPrompt === null) {
        return;
      }
      await set(
        runChatActionCallback$,
        {
          threadId,
          callbackPrompt,
          userMessage:
            question && result !== "notify"
              ? questionAnswerDocument(requestId, payload, result)
              : undefined,
          callbackIds: {
            clientEventId: requestId,
            chatThreadSortEventId: requestId,
          },
        },
        signal,
      );
      // The same event ID deduplicates callback delivery across tabs and retries.
      set(submitted$, true);
    },
  );

  const respond$ = command(
    async (
      { get, set },
      response: ElicitationResponse,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      const { action } = response;
      if (
        get(locked$) ||
        (action !== "notify" && get(savedDecision$) !== null)
      ) {
        return;
      }

      let result: McpElicitationResult | "notify";
      if (action === "notify") {
        result = action;
      } else if (action === "accept") {
        if (response.approvalChoice !== undefined) {
          set(setFieldValue$, "approval_choice", response.approvalChoice);
        }
        const validation = set(validateSubmission$);
        if (!validation.valid) {
          return;
        }
        result = { action, content: validation.content };
      } else {
        set(showValidationState$, false);
        result = { action };
      }

      set(inFlightActionState$, action);
      const question = response.question === true;
      await set(performSendOutcome$, result, question, signal).finally(() => {
        set(inFlightActionState$, null);
      });
    },
  );

  return {
    threadId,
    payload,
    toolContext: descriptor.confirmation?.payload.toolContext,
    answeredInTranscript$,
    receipt$,
    savedDecision$,
    ...draftSignals,
    ...steps,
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
