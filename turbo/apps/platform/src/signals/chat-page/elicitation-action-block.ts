import { mcpConnectorsContract } from "@okouai/api-contracts/client/mcp-connectors";
import type { UserMessageInputDocument } from "@okouai/api-contracts/contracts/chat-threads";
import type { ToolConfirmation } from "@okouai/api-contracts/contracts/mcp-connectors";
import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import {
  MCP_ELICITATION_PATH_PREFIX,
  formatElicitationIntentMessage,
  initialElicitationContent,
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  parseElicitationActionUrlParts,
  validateElicitationContent,
  type ElicitationContentValidationResult,
  type McpElicitationAction,
  type McpElicitationContentValue,
  type McpElicitationPayload,
  type McpElicitationResult,
  type ParsedElicitationActionUrl,
  type ToolGrant,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { command, computed, state, type Command, type Computed } from "ccstate";

import type { UserPermissionGrantExpiresIn } from "@okouai/api-contracts/validators/user-permission-grants";
import { detach, Reason } from "../utils.ts";
import { DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN } from "../permission-allow/permission-grant-expiration.ts";
import { i18n } from "../../i18n/index.ts";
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

interface ElicitationForm {
  readonly threadId: string;
  readonly requestId: string;
  readonly payload: McpElicitationPayload;
  readonly confirmation?: ToolConfirmation & {
    readonly reconcile$: Command<
      Promise<boolean>,
      [string | undefined, AbortSignal]
    >;
  };
}

function createGrant(target: ToolGrant) {
  const duration$ = state<UserPermissionGrantExpiresIn>(
    DEFAULT_USER_PERMISSION_GRANT_EXPIRES_IN,
  );
  return { target, duration$ };
}

type FormResult = ElicitationFormSignals | null;

export interface ElicitationActionSignals {
  readonly questionDescriptor?: ElicitationActionDescriptor;
  readonly member: boolean;
  readonly grant?: ReturnType<typeof createGrant>;
  readonly form$: Computed<FormResult | Promise<FormResult> | undefined>;
  readonly answeredInTranscript$: Computed<boolean>;
  readonly load$: Command<void, [AbortSignal]>;
}

export type ElicitationCardReceiptState =
  "pending" | "submitted" | "unavailable";
export type ElicitationResponseAction = McpElicitationAction | "notify";
export type ElicitationInFlightAction = ElicitationResponseAction | null;
type ElicitationResponse =
  | {
      readonly action: "accept";
      readonly approvalChoice?: string;
      readonly duration?: UserPermissionGrantExpiresIn;
    }
  | { readonly action: Exclude<ElicitationResponseAction, "accept"> };

export interface ElicitationFormSignals {
  readonly threadId: string;
  readonly payload: McpElicitationPayload;
  readonly toolContext?: string;
  readonly currentStep$: Computed<number>;
  readonly setPointerInput$: Command<void, [boolean]>;
  readonly moveStep$: Command<boolean, ["previous" | "next" | "auto" | "skip"]>;
  readonly answeredInTranscript$: Computed<boolean>;
  readonly receipt$: Computed<Promise<ElicitationCardReceiptState>>;
  readonly locked$: Computed<boolean>;
  readonly decided$: Computed<boolean>;
  readonly savedDecision$: Computed<"approved" | "refused" | null>;
  readonly draft$: Computed<
    Readonly<Record<string, McpElicitationContentValue | undefined>>
  >;
  readonly numericText$: Computed<Readonly<Record<string, string>>>;
  readonly customText$: Computed<Readonly<Record<string, string>>>;
  readonly setCustomText$: Command<void, [key: string, text: string]>;
  readonly answeredKeys$: Computed<ReadonlySet<string>>;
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
  const { requestId, threadId, payload, encodedPayload } = descriptor;
  if ("confirmation" in payload) {
    const { grant } = payload;
    return [requestId, threadId, "member", grant?.slug, grant?.toolName].join(
      "/",
    );
  }
  return [requestId, threadId, encodedPayload].join("/");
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

function applyWriteIns(
  properties: McpElicitationPayload["requestedSchema"]["properties"],
  merged: Record<string, McpElicitationContentValue | undefined>,
  custom: Readonly<Record<string, string>>,
) {
  // Only paged chat questions offer write-ins. Keep the original options for
  // display, and validate counts against the combined answer without changing
  // the schema used by tool confirmations or other cards.
  for (const [key, text] of Object.entries(custom)) {
    const extra = text.trim();
    if (!extra) {
      continue;
    }
    const field = properties[key]!;
    const options = mcpElicitationFieldOptions(field)!;
    const value =
      options.find((option) => {
        return option.label === extra;
      })?.value ?? extra;
    if (field.type === "array") {
      const selected = merged[key];
      merged[key] = [
        ...new Set([...(Array.isArray(selected) ? selected : []), value]),
      ];
      const allowed = options.map((option) => {
        return option.value;
      });
      properties[key] = {
        ...field,
        items: { type: "string", enum: [...allowed, value] },
      };
    } else {
      merged[key] = value;
      properties[key] = { type: "string" };
    }
  }
}

function createElicitationDraftSignals(
  payload: McpElicitationPayload,
  chatQuestion: boolean,
) {
  const schema = payload.requestedSchema;
  const draftState$ = state<
    Record<string, McpElicitationContentValue | undefined>
  >(initialElicitationContent(schema));
  const numericTextState$ = state<Record<string, string>>(
    initialNumericTexts(payload),
  );

  const customText$ = state<Record<string, string>>({});
  const effectiveContent$ = computed((get) => {
    const draft = get(draftState$);
    const numericTexts = get(numericTextState$);
    const custom = get(customText$);
    const merged = { ...draft };
    const properties = { ...schema.properties };
    for (const [key, field] of Object.entries(schema.properties)) {
      if (field.type === "number" || field.type === "integer") {
        merged[key] = resolveNumericDraftValue(numericTexts[key] ?? "");
      }
    }
    applyWriteIns(properties, merged, custom);
    return { merged, properties };
  });

  const answeredKeys$ = computed((get) => {
    const keys = new Set<string>();
    for (const [key, value] of Object.entries(get(effectiveContent$).merged)) {
      if (
        value !== undefined &&
        value !== "" &&
        !(Array.isArray(value) && value.length === 0)
      ) {
        keys.add(key);
      }
    }
    return keys;
  });

  const validation$ = computed((get): ElicitationContentValidationResult => {
    const { merged, properties } = get(effectiveContent$);
    return validateElicitationContent({ ...schema, properties }, merged);
  });

  const setFieldValue$ = command(
    ({ set }, key: string, value: McpElicitationContentValue | undefined) => {
      set(draftState$, (current) => {
        return { ...current, [key]: value };
      });
    },
  );

  const setCustomText$ = command(({ set }, key: string, text: string) => {
    const field = schema.properties[key]!;
    if (!chatQuestion || !mcpElicitationFieldOptions(field)) {
      return;
    }
    if (text.trim() && field.type === "string") {
      set(setFieldValue$, key, undefined);
    }
    set(customText$, (current) => {
      return { ...current, [key]: text };
    });
  });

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
    answeredKeys$,
    customText$: computed((get) => {
      return get(customText$);
    }),
    setCustomText$,
    setFieldValue$,
    setNumericText$,
    toggleMultiOption$,
  };
}

function createElicitationCallbackSignals(descriptor: ElicitationForm) {
  const { threadId, requestId, payload, confirmation: form } = descriptor;
  const callback$ = state(
    form && "callback" in form ? form.callback : undefined,
  );
  const answerUnconfirmed$ = state(false);
  const savedDecision$ = computed((get) => {
    const callback = get(callback$);
    if (!callback) {
      return null;
    }
    return callback.refused ? ("refused" as const) : ("approved" as const);
  });

  const prepareCallback$ = command(
    async (
      { get, set },
      result: McpElicitationResult | "notify",
      signal: AbortSignal,
    ) => {
      if (result === "notify") {
        return get(callback$)?.message ?? null;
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
      if (
        get(answerUnconfirmed$) &&
        !(await set(form.reconcile$, form.token, signal))
      ) {
        return null;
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
          body: {
            requestId,
            threadId,
            token: form.token,
            grant: form.payload.grant,
            answer: result,
          },
          fetchOptions: { signal },
        }),
        [200, 404, 409],
        signal,
      );
      signal.throwIfAborted();
      if (response.status !== 200) {
        await set(form.reconcile$, undefined, signal);
        return null;
      }
      set(callback$, response.body);
      return response.body.message;
    },
  );

  return { savedDecision$, prepareCallback$ };
}

export const WORKSPACE_SOURCE =
  /^(?:gmail|google-(?:gmail-mcp|workspace|drive|calendar|contacts|docs|sheets|forms|meet|slides|tasks|chat|people))$/u;

function isChatQuestion(payload: McpElicitationPayload): boolean {
  const { properties } = payload.requestedSchema;
  return (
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
  const { payload } = descriptor;
  const member = "confirmation" in payload;
  const grant =
    member && payload.grant ? createGrant(payload.grant) : undefined;
  const formState$ = state<FormResult | Promise<FormResult> | undefined>(
    member
      ? undefined
      : createElicitationFormSignals(
          { requestId, threadId, payload },
          answeredInTranscript$,
        ),
  );
  const readConfirmation$ = command(
    async ({ get }, signal: AbortSignal): Promise<ToolConfirmation | null> => {
      const response = await accept(
        get(apiClient$)(mcpConnectorsContract).toolForm({
          query: { threadId, requestId },
          fetchOptions: { signal },
        }),
        [200, 404],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (response.status === 404) {
        return null;
      }
      const confirmation = response.body;
      const actual = confirmation.payload.grant;
      if (
        actual?.slug !== grant?.target.slug ||
        actual?.toolName !== grant?.target.toolName ||
        ("source" in confirmation &&
          (confirmation.source === "okou") !== Boolean(grant))
      ) {
        return null;
      }
      return confirmation;
    },
  );
  function memberForm(confirmation: ToolConfirmation | null): FormResult {
    return (
      confirmation &&
      createElicitationFormSignals(
        {
          threadId,
          requestId,
          payload: confirmation.payload,
          confirmation: { ...confirmation, reconcile$ },
        },
        answeredInTranscript$,
      )
    );
  }
  const reconcile$ = command(
    async (
      { get, set },
      retryToken: string | undefined,
      signal: AbortSignal,
    ): Promise<boolean> => {
      const current = await set(readConfirmation$, signal);
      if (get(answeredInTranscript$)) {
        return false;
      }
      // Only an ambiguous write with the same pending token can be retried.
      // A rejected decision may have lost to another tab. Check its receipt
      // through the same saved-form path as a newly opened card.
      if (current && "token" in current && current.token === retryToken) {
        return true;
      }
      set(
        formState$,
        current && "callback" in current ? memberForm(current) : null,
      );
      return false;
    },
  );
  const read$ = command(async ({ set }, signal: AbortSignal) => {
    return memberForm(await set(readConfirmation$, signal));
  });
  // The thread starts one read per prepared resource. Keep retries on the
  // same signal so all occurrences observe the same request and draft.
  const load$ = command(({ get, set }, signal: AbortSignal) => {
    if (!member || get(answeredInTranscript$)) {
      return;
    }
    const request = set(read$, signal);
    set(formState$, request);
    detach(request, Reason.Deferred);
  });
  return {
    member,
    grant,
    questionDescriptor:
      !member && isChatQuestion(payload) ? descriptor : undefined,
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
    ({ get, set }, direction: "previous" | "next" | "auto" | "skip") => {
      const index = get(step$);
      if (get(locked$)) {
        return false;
      }
      const key = keys[index]!;
      if (direction === "skip") {
        if (payload.requestedSchema.required?.includes(key)) {
          return false;
        }
        set(draft.setFieldValue$, key, undefined);
        set(draft.setCustomText$, key, "");
        set(draft.setNumericText$, key, "");
        set(showValidationState$, false);
      }
      const next = direction === "previous" ? index - 1 : index + 1;
      if (
        next < 0 ||
        next >= keys.length ||
        (direction === "auto" && !get(pointerInput$))
      ) {
        return false;
      }
      if (direction !== "previous") {
        const validation = get(validation$);
        if (!validation.valid && Object.hasOwn(validation.fieldIssues, key)) {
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
      if (isSingleSelectEnumField(payload.requestedSchema.properties[key]!)) {
        set(draft.setCustomText$, key, "");
        if (autoAdvance && typeof value === "string") {
          set(moveStep$, "auto");
        }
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

function createReceiptSignal(
  descriptor: ElicitationForm,
  answered$: Computed<boolean>,
) {
  const { threadId, requestId } = descriptor;
  return computed(async (get): Promise<ElicitationCardReceiptState> => {
    const answered = get(answered$);
    const client = get(apiClient$);
    if (answered) {
      return "submitted";
    }
    // Only an already saved member decision could have a Chat callback.
    if (descriptor.confirmation && "token" in descriptor.confirmation) {
      return "pending";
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
  });
}

function memberDecisionDocument(
  prompt: string,
  decision: "approved" | "refused",
): UserMessageInputDocument {
  const text =
    decision === "refused"
      ? i18n.t(($) => {
          return $.chat.elicitation.decisionDeclined;
        })
      : i18n.t(($) => {
          return $.chat.elicitation.decisionApproved;
        });
  return {
    version: 1,
    parts: [
      { type: "additional_info", text: prompt },
      { type: "text", text },
    ],
  };
}

function createElicitationFormSignals(
  descriptor: ElicitationForm,
  answeredInTranscript$: Computed<boolean>,
): ElicitationFormSignals {
  const { threadId, requestId, payload } = descriptor;
  const chatQuestion = !descriptor.confirmation && isChatQuestion(payload);
  const draft = createElicitationDraftSignals(payload, chatQuestion);
  const { setFieldValue$, ...draftSignals } = draft;
  const inFlightActionState$ = state<ElicitationInFlightAction>(null);
  const { savedDecision$, prepareCallback$ } =
    createElicitationCallbackSignals(descriptor);
  const submitted$ = state(false);
  const answered$ = computed((get) => {
    return get(submitted$) || get(answeredInTranscript$);
  });
  const locked$ = computed((get) => {
    return get(answered$) || get(inFlightActionState$) !== null;
  });
  const { validateSubmission$, showValidationState$, ...steps } =
    createQuestionSignals(payload, draft, locked$, savedDecision$);
  const receipt$ = createReceiptSignal(descriptor, answered$);

  const performSendOutcome$ = command(
    async (
      { get, set },
      result: McpElicitationResult | "notify",
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();

      const callbackPrompt = await set(prepareCallback$, result, signal);
      signal.throwIfAborted();
      if (callbackPrompt === null) {
        return;
      }
      // A provider refusal can arrive as an accepted DENY_ONCE. Use the
      // saved server decision for both first delivery and notification retries.
      const decision = get(savedDecision$);
      const userMessage = decision
        ? memberDecisionDocument(callbackPrompt, decision)
        : result !== "notify" && chatQuestion
          ? questionAnswerDocument(requestId, payload, result)
          : undefined;
      await set(
        runChatActionCallback$,
        {
          threadId,
          callbackPrompt,
          userMessage,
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
        if (response.duration !== undefined) {
          set(setFieldValue$, "duration", response.duration);
        }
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
      await set(performSendOutcome$, result, signal).finally(() => {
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
    locked$,
    decided$: computed((get) => {
      return get(answered$) || get(savedDecision$) !== null;
    }),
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
    (signals) => {
      return signals.load$;
    },
  );
}
