import type { SuggestionDirection } from "../../lib/posthog.ts";
import { command, type Command, type Computed } from "ccstate";
import { chatEventsContract } from "@okouai/api-contracts/client/chat-event-send";
import type {
  ChatRunOptionsRequest,
  UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import type { ChatEvent } from "./chat-event-types.ts";
import {
  createChatEventProjectionSignals,
  type ChatEventProjectionSignals,
} from "./chat-event-projection-signals.ts";
import {
  createChatEventStorageSignals,
  type AppendOptimisticEventCommand,
} from "./chat-event-storage-signals.ts";
import { accept } from "../../lib/accept.ts";
import { nowDate } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { sendRawEvent$ } from "./send-raw-event.ts";
import { sendChatEvent } from "./chat-event-api.ts";
import {
  optimisticChatThreadCreateUnsettled,
  registerOptimisticChatThreadEvent$,
} from "./chat-thread-event-sourcing.ts";
import { registerActiveChatEventSignals$ } from "./chat-event-signal-registry.ts";
import { withSelectedModelAnnotation } from "./model-selection-request.ts";

export interface ChatRunSource {
  readonly runId: string;
  readonly threadId: string;
  readonly titleSnapshot: string;
}

export interface SendInputChatEvent {
  readonly suggestionDirection?: SuggestionDirection;
  readonly kind: "input";
  readonly delivery: "run" | "queue";
  readonly prompt: string;
  readonly hasTextContent: boolean;
  readonly userMessage: UserMessageInputDocument;
  readonly selectedModel?: string | null;
  readonly runOptions?: ChatRunOptionsRequest;
  readonly realAgentInPreview?: boolean;
  readonly onOptimisticSend?: () => void;
}

export interface SendRevokeChatEvent {
  readonly kind: "revoke";
  readonly revokesEventId: string;
}

export interface SendInterruptChatEvent {
  readonly kind: "interrupt";
  readonly interruptsRunId: string;
}

export type SendChatEventInput =
  SendInputChatEvent | SendRevokeChatEvent | SendInterruptChatEvent;

interface SendChatEventDependencies {
  readonly threadId: string;
  readonly appendOptimisticEvent$: AppendOptimisticEventCommand;
}

function createSendInputChatEvent({
  threadId,
  appendOptimisticEvent$,
}: SendChatEventDependencies): Command<
  Promise<void>,
  [SendInputChatEvent, AbortSignal]
> {
  return command(
    async ({ set }, input: SendInputChatEvent, signal: AbortSignal) => {
      signal.throwIfAborted();
      const clientEventId = crypto.randomUUID();
      const createdAt = nowDate().toISOString();
      const chatThreadSortEventId = crypto.randomUUID();
      const userMessage =
        input.delivery === "run"
          ? withSelectedModelAnnotation(
              input.userMessage,
              input.selectedModel,
              input.runOptions?.codexServiceTier === "fast"
                ? "priority"
                : input.runOptions?.codexServiceTier,
            )
          : input.userMessage;
      set(registerOptimisticChatThreadEvent$, {
        id: chatThreadSortEventId,
        kind: "sort_touched",
        chatThreadId: threadId,
        createdAt,
      });
      const optimisticEventChanged = set(
        appendOptimisticEvent$,
        {
          threadId,
          optimisticUserMessageAssociation: input.delivery,
          event: {
            id: clientEventId,
            threadId,
            eventType: "input.prompt",
            content: null,
            userMessage,
            createdAt,
          },
        },
        signal,
      );
      await Promise.all([
        optimisticEventChanged,
        set(
          sendRawEvent$,
          {
            direction: input.suggestionDirection,
            body: {
              prompt: input.prompt,
              threadId,
              hasTextContent: input.hasTextContent,
              clientEventId,
              chatThreadSortEventId,
              ...(input.runOptions === undefined
                ? {}
                : { runOptions: input.runOptions }),
              ...(input.realAgentInPreview === true
                ? { realAgentInPreview: true }
                : {}),
              userMessage,
            },
          },
          signal,
        ),
        (async () => {
          await Promise.resolve(input.onOptimisticSend?.());
        })(),
      ]);
    },
  );
}

function createSendInterruptChatEvent(
  threadId: string,
  events: ReturnType<typeof createChatEventStorageSignals>,
) {
  return command(
    async ({ get, set }, interruptsRunId: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      // A rejected Stop never produces a matching event to settle an
      // optimistic pause. Let the persistent history own interruption.
      const clientEventId = crypto.randomUUID();
      const response = await accept(
        get(apiClient$)(chatEventsContract).send({
          body: { threadId, interruptsRunId, clientEventId },
          fetchOptions: { signal },
        }),
        [201, 400],
        signal,
      );
      signal.throwIfAborted();
      if (response.status === 201) {
        // Realtime can precede the POST response. An idempotent success
        // can also refer to an interrupt with a different client event ID.
        if (!get(events.persistedIds$).has(clientEventId)) {
          await set(events.syncRemoteEvents$, undefined, signal);
        }
        return;
      }
      if (
        response.body.error.code === "BAD_REQUEST" &&
        response.body.error.message ===
          "Only active chat runs can be interrupted"
      ) {
        if (!get(events.terminatedRunIds$).has(interruptsRunId)) {
          await set(events.syncRemoteEvents$, undefined, signal);
          signal.throwIfAborted();
        }
        // A conflicting interrupt shares the eligibility error, even if
        // the target has since terminated. Keep that rejection visible.
        if (
          get(events.terminatedRunIds$).has(interruptsRunId) &&
          !get(events.persistentChatEvents$).some((event) => {
            return (
              event.eventType === "control.interrupt" &&
              event.interruptsRunId === interruptsRunId
            );
          })
        ) {
          return;
        }
      }
      await accept(Promise.resolve(response), [201], signal);
    },
  );
}

function createSendChatEvent(
  threadId: string,
  events: ReturnType<typeof createChatEventStorageSignals>,
): Command<Promise<void>, [SendChatEventInput, AbortSignal]> {
  const { appendOptimisticEvent$ } = events;
  const sendInput$ = createSendInputChatEvent({
    threadId,
    appendOptimisticEvent$,
  });
  const sendInterrupt$ = createSendInterruptChatEvent(threadId, events);
  return command(
    async ({ get, set }, input: SendChatEventInput, signal: AbortSignal) => {
      if (input.kind === "input") {
        return await set(sendInput$, input, signal);
      }
      if (input.kind === "revoke") {
        signal.throwIfAborted();
        const clientEventId = crypto.randomUUID();
        await Promise.all([
          set(
            appendOptimisticEvent$,
            {
              threadId,
              event: {
                id: clientEventId,
                threadId,
                eventType: "control.revoke",
                content: null,
                revokesEventId: input.revokesEventId,
                createdAt: nowDate().toISOString(),
              },
            },
            signal,
          ),
          sendChatEvent(
            get(apiClient$),
            {
              threadId,
              revokesEventId: input.revokesEventId,
              clientEventId,
            },
            signal,
          ),
        ]);
        signal.throwIfAborted();
        return;
      }
      await set(sendInterrupt$, input.interruptsRunId, signal);
    },
  );
}

export interface ChatEventSignals extends ChatEventProjectionSignals {
  readonly threadId: string;
  readonly chatEvents$: Computed<ChatEvent[]>;
  readonly newResponseRunIds$: Computed<ReadonlySet<string>>;
  readonly terminatedRunIds$: Computed<ReadonlySet<string>>;
  readonly hasOptimisticUserMessage$: Computed<boolean>;
  readonly persistedIds$: Computed<ReadonlySet<string>>;
  readonly setup$: Command<Promise<void>, [AbortSignal]>;
  readonly catchUp$: Command<Promise<void>, [AbortSignal]>;
  readonly sendEvent$: Command<
    Promise<void>,
    [SendChatEventInput, AbortSignal]
  >;
}

export function createChatEventSignals(threadId: string): ChatEventSignals {
  const events = createChatEventStorageSignals({ threadId });
  const sendEvent$ = createSendChatEvent(threadId, events);
  const optimisticCreateUnsettled$ =
    optimisticChatThreadCreateUnsettled(threadId);
  const setup$ = command(
    async ({ set }, signal: AbortSignal): Promise<void> => {
      set(
        registerActiveChatEventSignals$,
        threadId,
        events.syncRemoteEvents$,
        signal,
      );
      await set(events.initializeIndexedDbEvents$, signal);
      signal.throwIfAborted();
    },
  );
  const catchUp$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      if (get(optimisticCreateUnsettled$)) {
        return;
      }
      await set(events.syncRemoteEvents$, undefined, signal);
    },
  );
  return {
    threadId,
    chatEvents$: events.chatEvents$,
    newResponseRunIds$: events.newResponseRunIds$,
    terminatedRunIds$: events.terminatedRunIds$,
    ...createChatEventProjectionSignals(
      events.chatEvents$,
      events.persistentChatEvents$,
    ),
    hasOptimisticUserMessage$: events.hasOptimisticUserMessage$,
    persistedIds$: events.persistedIds$,
    setup$,
    catchUp$,
    sendEvent$,
  };
}
