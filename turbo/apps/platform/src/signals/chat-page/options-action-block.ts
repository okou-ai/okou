import { chatInputStatusContract } from "@okouai/api-contracts/client/chat-input-status";
import {
  CHAT_OPTIONS_PATH_PREFIX,
  chatOptionsSpecSchema,
  formatChatOptionsSelectionMessage,
  parseChatOptionsActionUrlParts,
  resolveChatOptionsPrefillText,
  type ChatOptionsOption,
  type ChatOptionsPayload,
  type ChatOptionsSelection,
} from "@okouai/api-contracts/validators/chat-options";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";

import { optionsRequestId } from "./card-callback-ids.ts";
import { jsonParseOr } from "../utils.ts";
import { accept } from "../../lib/accept.ts";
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

export interface OptionsActionDescriptor {
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: ChatOptionsPayload;
  /** Only legacy link cards have a destination. */
  readonly originalUrl?: string;
  readonly encodedPayload?: string;
}

export type OptionsCardReceiptState = "pending" | "submitted" | "unavailable";

export type OptionsSelectionReceipts = Computed<
  ReadonlyMap<string, ChatOptionsSelection>
>;

export interface OptionsActionSignals {
  readonly requestId: string;
  readonly threadId: string;
  readonly payload: ChatOptionsPayload;
  readonly selectedId$: Computed<string>;
  readonly selectedOption$: Computed<ChatOptionsOption>;
  readonly confirmedLabel$: Computed<string | null>;
  readonly answeredInTranscript$: Computed<boolean>;
  readonly receipt$: Computed<Promise<OptionsCardReceiptState>>;
  readonly inFlight$: Computed<boolean>;
  readonly selectOption$: Command<void, [string]>;
  readonly prefill$: Command<void, []>;
  readonly confirm$: Command<Promise<void>, [AbortSignal]>;
}

type OptionsActionCardSignalsRegistry = CardSignalsRegistry<
  OptionsActionDescriptor,
  OptionsActionSignals
>;

function optionsActionResourceKey(descriptor: OptionsActionDescriptor): string {
  if (!descriptor.encodedPayload) {
    return descriptor.requestId;
  }
  return [
    descriptor.requestId,
    descriptor.threadId,
    descriptor.encodedPayload,
  ].join("/");
}

export function parseOptionsFence(
  json: string,
  index: number,
  context: ChatActionContext,
): OptionsActionDescriptor | undefined {
  if (!context.eventId || json.length > 64 * 1024) {
    return undefined;
  }
  const spec = chatOptionsSpecSchema.safeParse(
    jsonParseOr<unknown>(json, null),
  );
  if (!spec.success) {
    return undefined;
  }
  return {
    threadId: context.threadId,
    requestId: optionsRequestId(context.threadId, context.eventId, index, json),
    payload: { v: 1, ...spec.data },
  };
}

export function parseOptionsActionUrl(
  { url, value }: TrustedPlatformLink,
  context: ChatActionContext | undefined,
): ChatActionParseResult<OptionsActionDescriptor> {
  if (!value.includes(`${CHAT_OPTIONS_PATH_PREFIX}/`)) {
    return { status: "unrelated" };
  }
  if (!url.pathname.startsWith(`${CHAT_OPTIONS_PATH_PREFIX}/`)) {
    return { status: "unrelated" };
  }

  const parts = parseChatOptionsActionUrlParts(url, value);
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

export interface CreateOptionsActionSignalsDeps {
  readonly receipts$?: CardInputReceipts;
  readonly selections$?: OptionsSelectionReceipts;
  readonly prefillComposer$?: Command<void, [string]>;
}

function createOptionsReceiptSignal(
  threadId: string,
  requestId: string,
  submitted$: State<boolean>,
  answeredInTranscript$: Computed<boolean>,
): Computed<Promise<OptionsCardReceiptState>> {
  return computed(async (get): Promise<OptionsCardReceiptState> => {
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
  });
}

function createOptionsSelectionSignals(
  descriptor: OptionsActionDescriptor,
  selections$: OptionsSelectionReceipts | undefined,
  localConfirmed$: State<ChatOptionsSelection | null>,
  selectedIdState$: State<string>,
) {
  const { requestId, payload } = descriptor;
  const defaultOption = payload.options[0]!;
  const confirmedSelection$ = computed((get): ChatOptionsSelection | null => {
    return (
      get(localConfirmed$) ??
      (selections$ ? (get(selections$).get(requestId) ?? null) : null)
    );
  });
  const confirmedLabel$ = computed((get): string | null => {
    return get(confirmedSelection$)?.optionLabel ?? null;
  });
  const selectedOption$ = computed((get): ChatOptionsOption => {
    const confirmedId = get(confirmedSelection$)?.optionId;
    const targetId = confirmedId ?? get(selectedIdState$);
    return (
      payload.options.find((option) => {
        return option.id === targetId;
      }) ?? defaultOption
    );
  });
  const selectedId$ = computed((get): string => {
    return get(selectedOption$).id;
  });
  return { confirmedLabel$, selectedOption$, selectedId$ };
}

export function createOptionsActionSignals(
  descriptor: OptionsActionDescriptor,
  deps: CreateOptionsActionSignalsDeps = {},
): OptionsActionSignals {
  const { threadId, requestId, payload } = descriptor;
  const { receipts$, selections$, prefillComposer$ } = deps;

  const selectedIdState$ = state<string>(payload.options[0]!.id);
  const inFlightState$ = state(false);
  const submitted$ = state(false);
  const localConfirmed$ = state<ChatOptionsSelection | null>(null);

  const answeredInTranscript$ = computed((get): boolean => {
    return receipts$ ? get(receipts$).has(requestId) : false;
  });
  const isLocked$ = computed((get): boolean => {
    return get(submitted$) || get(inFlightState$) || get(answeredInTranscript$);
  });
  const { confirmedLabel$, selectedOption$, selectedId$ } =
    createOptionsSelectionSignals(
      descriptor,
      selections$,
      localConfirmed$,
      selectedIdState$,
    );

  const receipt$ = createOptionsReceiptSignal(
    threadId,
    requestId,
    submitted$,
    answeredInTranscript$,
  );

  const selectOption$ = command(({ get, set }, optionId: string) => {
    if (get(isLocked$)) {
      return;
    }
    const option = payload.options.find((candidate) => {
      return candidate.id === optionId;
    });
    if (!option) {
      return;
    }
    set(selectedIdState$, option.id);
  });

  const prefill$ = command(({ get, set }) => {
    if (get(isLocked$) || !prefillComposer$) {
      return;
    }
    const prefillAction = payload.actions.find((action) => {
      return action.type === "prefill";
    });
    if (!prefillAction) {
      return;
    }
    const option = get(selectedOption$);
    set(
      prefillComposer$,
      resolveChatOptionsPrefillText(prefillAction.text, option.label),
    );
  });

  const performConfirm$ = command(
    async ({ set }, option: ChatOptionsOption, signal: AbortSignal) => {
      signal.throwIfAborted();
      const selection = {
        requestId,
        optionId: option.id,
        optionLabel: option.label,
      };
      const callbackPrompt = formatChatOptionsSelectionMessage({
        ...selection,
        title: payload.title,
      });
      await set(
        runChatActionCallback$,
        {
          threadId,
          callbackPrompt,
          userMessage: {
            version: 1,
            parts: [
              { type: "additional_info", text: callbackPrompt },
              { type: "text", text: `${payload.title}\n${option.label}` },
            ],
          },
          callbackIds: {
            clientEventId: requestId,
            chatThreadSortEventId: requestId,
          },
        },
        signal,
      );
      set(localConfirmed$, selection);
      set(submitted$, true);
    },
  );

  const confirm$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (get(isLocked$)) {
      return;
    }
    const option = get(selectedOption$);
    set(inFlightState$, true);
    await set(performConfirm$, option, signal).finally(() => {
      set(inFlightState$, false);
    });
  });

  return {
    requestId,
    threadId,
    payload,
    selectedId$,
    selectedOption$,
    confirmedLabel$,
    answeredInTranscript$,
    receipt$,
    inFlight$: computed((get) => {
      return get(inFlightState$);
    }),
    selectOption$,
    prefill$,
    confirm$,
  };
}

export function createOptionsActionCardSignalsRegistry(
  deps: CreateOptionsActionSignalsDeps = {},
): OptionsActionCardSignalsRegistry {
  return createCardSignalsRegistry(optionsActionResourceKey, (descriptor) => {
    return createOptionsActionSignals(descriptor, deps);
  });
}
