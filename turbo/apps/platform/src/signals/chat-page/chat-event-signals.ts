import type { SuggestionDirection } from "../../lib/posthog.ts";
import { command, type Command, type Computed } from "ccstate";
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
  readonly instant?: { readonly clientEventId: string; readonly text: string };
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
      const clientEventId = input.instant?.clientEventId ?? crypto.randomUUID();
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
              ...(input.instant ? { instantPreview: input.instant.text } : {}),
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

function createSendChatEvent(
  dependencies: SendChatEventDependencies,
): Command<Promise<void>, [SendChatEventInput, AbortSignal]> {
  const { threadId, appendOptimisticEvent$ } = dependencies;
  const sendInput$ = createSendInputChatEvent(dependencies);
  return command(
    async ({ get, set }, input: SendChatEventInput, signal: AbortSignal) => {
      if (input.kind === "input") {
        return await set(sendInput$, input, signal);
      }
      signal.throwIfAborted();
      const clientEventId = crypto.randomUUID();
      if (input.kind === "revoke") {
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
      await Promise.all([
        set(
          appendOptimisticEvent$,
          {
            threadId,
            event: {
              id: clientEventId,
              threadId,
              eventType: "control.interrupt",
              content: null,
              interruptsRunId: input.interruptsRunId,
              createdAt: nowDate().toISOString(),
            },
          },
          signal,
        ),
        sendChatEvent(
          get(apiClient$),
          {
            threadId,
            interruptsRunId: input.interruptsRunId,
            clientEventId,
          },
          signal,
        ),
      ]);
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
  const sendEvent$ = createSendChatEvent({
    threadId,
    appendOptimisticEvent$: events.appendOptimisticEvent$,
  });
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
