import { chatActionsContract } from "@okouai/api-contracts/client/chat-actions";

import type { ToolConfirmation } from "@okouai/api-contracts/contracts/mcp-connectors";
import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import {
  MCP_ELICITATION_PATH_PREFIX,
  formatElicitationIntentMessage,
  initialElicitationContent,
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  parseElicitationActionUrlParts,
  isChatQuestion,
  type ElicitationActionPayload,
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

import { accept } from "../../lib/accept.ts";
import { reverify$ } from "../reverification.ts";
import {
  createWorkspaceApproval,
  type WorkspaceApproval,
} from "./workspace-approval.ts";
import { apiClient$ } from "../api-client.ts";
import {
  type CardInputReceipts,
  type CardReceipt,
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
import {
  permissionGrantsForConnectors,
  permissionMetadataForApproval,
} from "../permission-allow/permission-allow-signals.ts";

import { questionAnswerDocument } from "./chat-question-answer.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface ElicitationActionDescriptor extends Omit<
  ParsedElicitationActionUrl,
  "payload"
> {
  readonly payload: ElicitationActionPayload;
  readonly actionId?: string;
  readonly originalUrl: string;
}

interface ElicitationForm {
  readonly actionId?: string;
  readonly threadId: string;
  readonly requestId: string;
  readonly payload: McpElicitationPayload;
  readonly confirmation?: ToolConfirmation;
}

interface GrantStatus {
  readonly locked: boolean;
  readonly decided: boolean;
  readonly approved: boolean;
}

export const idleGrantStatus$ = computed((): GrantStatus | null => {
  return null;
});

function createGrant(target: ToolGrant) {
  const grants$ = permissionGrantsForConnectors([target.slug]);
  const expiresAt$ = computed(async (get) => {
    const grants = await get(grants$);
    return grants.find((grant) => {
      return grant.permission === target.toolName && grant.action === "allow";
    })?.expiresAt;
  });
  return {
    target,
    expiresAt$,
    metadata$: permissionMetadataForApproval(target.slug),
  };
}

type FormResult = ElicitationFormSignals | null;

export interface ElicitationActionSignals {
  readonly questionDescriptor?: ElicitationActionDescriptor;
  readonly member: boolean;
  readonly followup$: Computed<CardReceipt | null>;
  readonly providerMetadata$: ReturnType<typeof permissionMetadataForApproval>;
  readonly grant?: ReturnType<typeof createGrant>;
  readonly form$: Computed<FormResult | Promise<FormResult> | undefined>;
  readonly answeredInTranscript$: Computed<boolean>;
  readonly load$: Command<void, [AbortSignal]>;
}

export type ElicitationCardReceiptState =
  "pending" | "submitted" | "unavailable";
export type ElicitationResponseAction = McpElicitationAction;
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
  readonly grantStatus$: Computed<GrantStatus>;
  readonly workspaceApproval: WorkspaceApproval | undefined;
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
  if (!parts) {
    return { status: "unrelated" };
  }
  if (!context || !chatActionIdMatches(parts.threadId, context.threadId)) {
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

export function createElicitationActionSignals(
  descriptor: ElicitationActionDescriptor,
  receipts$?: CardInputReceipts,
): ElicitationActionSignals {
  const { threadId, requestId } = descriptor;
  const followup$ = computed((get) => {
    return receipts$ ? (get(receipts$).get(requestId) ?? null) : null;
  });
  const answeredInTranscript$ = computed((get) => {
    return get(followup$) !== null;
  });
  const { payload } = descriptor;
  const member = "confirmation" in payload;
  const target = member ? payload.grant : undefined;
  const formState$ = state<FormResult | Promise<FormResult> | undefined>(
    member
      ? undefined
      : createElicitationFormSignals(
          { requestId, threadId, payload, actionId: descriptor.actionId },
          answeredInTranscript$,
        ),
  );
  const grant = target ? createGrant(target) : undefined;
  const providerMetadata$ = computed(async (get) => {
    const form = await get(formState$);
    const slug = form?.payload.source;
    return slug ? get(permissionMetadataForApproval(slug)) : null;
  });
  const readConfirmation$ = command(
    async ({ get }, signal: AbortSignal): Promise<ToolConfirmation | null> => {
      if (!descriptor.actionId) {
        return null;
      }
      const response = await accept(
        get(apiClient$)(chatActionsContract).toolConfirmation({
          params: { actionId: descriptor.actionId },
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
        (confirmation.source === "okou") !== Boolean(grant)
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
          actionId: descriptor.actionId,
          payload: confirmation.payload,
          confirmation,
        },
        answeredInTranscript$,
      )
    );
  }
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
    followup$,
    providerMetadata$,
    questionDescriptor: !descriptor.actionId ? descriptor : undefined,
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
      if (get(locked$)) {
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
    showValidation$: computed((get) => {
      return get(showValidationState$);
    }),
    clearValidation$: command(({ set }) => {
      set(showValidationState$, false);
    }),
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
    if (descriptor.actionId) {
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

const sendActionAnswer$ = command(
  async (
    { get, set },
    descriptor: ElicitationForm,
    actionId: string,
    result: McpElicitationResult,
    signal: AbortSignal,
  ) => {
    const form = descriptor.confirmation;
    if (form && form.source === "okou" && result.action === "accept") {
      if (!(await set(reverify$, signal))) {
        return false;
      }
      signal.throwIfAborted();
    }
    const receipt = await accept(
      get(apiClient$)(chatActionsContract).decide({
        params: { actionId },
        body: {
          choice: "respond",
          answer: result,
          token: form?.token,
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    const view = receipt.body;
    if (
      view.actionId !== actionId ||
      view.threadId !== descriptor.threadId ||
      view.request.actionType !== "mcp.elicitation" ||
      view.request.arguments.elicitationId !== descriptor.requestId ||
      (view.status !== "approved" && view.status !== "denied")
    ) {
      throw new Error("Unexpected tool decision receipt");
    }
    return view.status === "approved"
      ? ("approved" as const)
      : ("refused" as const);
  },
);

type Submission = boolean | "approved" | "refused";
function sendOutcome(
  descriptor: ElicitationForm,
  submitted$: ReturnType<typeof state<Submission>>,
) {
  const { requestId, threadId } = descriptor;
  const performSendOutcome$ = command(
    async (
      { set },
      result: McpElicitationResult,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();

      if (descriptor.actionId) {
        const sent = await set(
          sendActionAnswer$,
          descriptor,
          descriptor.actionId,
          result,
          signal,
        );
        signal.throwIfAborted();
        if (sent) {
          set(submitted$, sent);
        }
        return;
      }
      if (descriptor.confirmation || !isChatQuestion(descriptor.payload)) {
        return;
      }
      const { payload } = descriptor;
      await set(
        runChatActionCallback$,
        {
          threadId,
          callbackPrompt: formatElicitationIntentMessage({
            elicitationId: requestId,
            title: payload.title,
            source: payload.source,
            ...result,
            requestedSchema: payload.requestedSchema,
          }),
          userMessage: questionAnswerDocument(requestId, payload, result),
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

  return performSendOutcome$;
}
function createElicitationFormSignals(
  descriptor: ElicitationForm,
  answeredInTranscript$: Computed<boolean>,
): ElicitationFormSignals {
  const { threadId, payload } = descriptor;
  const chatQuestion = !descriptor.confirmation && isChatQuestion(payload);
  const draft = createElicitationDraftSignals(payload, chatQuestion);
  const { setFieldValue$, ...draftSignals } = draft;
  const inFlightActionState$ = state<ElicitationInFlightAction>(null);
  const submitted$ = state<Submission>(false);
  const savedDecision$ = computed((get) => {
    const receipt = get(submitted$);
    return typeof receipt === "string" ? receipt : null;
  });
  const answered$ = computed((get) => {
    return Boolean(get(submitted$)) || get(answeredInTranscript$);
  });
  const locked$ = computed((get) => {
    return get(answered$) || get(inFlightActionState$) !== null;
  });
  const { validateSubmission$, clearValidation$, ...steps } =
    createQuestionSignals(payload, draft, locked$);
  const receipt$ = createReceiptSignal(descriptor, answered$);

  const performSendOutcome$ = sendOutcome(descriptor, submitted$);

  const respond$ = command(
    async (
      { get, set },
      response: ElicitationResponse,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      const { action } = response;
      if (get(locked$)) {
        return;
      }

      let result: McpElicitationResult;
      if (action === "accept") {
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
        set(clearValidation$);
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
    workspaceApproval: descriptor.confirmation?.payload.toolContext
      ? createWorkspaceApproval(payload)
      : undefined,
    grantStatus$: computed((get): GrantStatus => {
      const locked = get(locked$);
      const decision = get(savedDecision$);
      const decided = get(answered$);
      return {
        locked,
        decided,
        approved: decided && decision === "approved",
      };
    }),
    savedDecision$,
    ...draftSignals,
    ...steps,
    inFlightAction$: computed((get) => {
      return get(inFlightActionState$);
    }),
    respond$,
  };
}

export function createElicitationActionCardSignalsRegistry(
  receipts$: CardInputReceipts,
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
