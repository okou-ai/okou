import { sideChatId$ } from "./panel-location.ts";
import { command, computed, state } from "ccstate";

import type { ChatPanelSignals } from "./chat-panel-signals.ts";

export type ChatThreadPaneState =
  | {
      readonly kind: "thread";
      readonly thread: ChatPanelSignals;
    }
  | {
      readonly kind: "not-found";
      readonly threadId: string;
    }
  | null;

const internalLeftPane$ = state<ChatThreadPaneState>(null);
const internalRightPane$ = state<ChatThreadPaneState>(null);

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.thread.responseFeedback.draft$
export const currentLeftPane$ = computed((get): ChatThreadPaneState => {
  return get(internalLeftPane$);
});

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.thread.responseFeedback.draft$
export const currentRightPane$ = computed((get): ChatThreadPaneState => {
  return get(internalRightPane$);
});

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.responseFeedback.draft$
export const currentLeftThread$ = computed((get): ChatPanelSignals | null => {
  const pane = get(internalLeftPane$);
  return pane?.kind === "thread" ? pane.thread : null;
});

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.responseFeedback.draft$
export const currentRightThread$ = computed((get): ChatPanelSignals | null => {
  const pane = get(internalRightPane$);
  return pane?.kind === "thread" ? pane.thread : null;
});

export const setCurrentLeftPane$ = command(
  ({ set }, pane: ChatThreadPaneState) => {
    set(internalLeftPane$, pane);
  },
);

export const setCurrentRightPane$ = command(
  ({ set }, pane: ChatThreadPaneState) => {
    set(internalRightPane$, pane);
  },
);

export const sideChatVisible$ = computed((get) => {
  const id = get(sideChatId$);
  const pane = get(currentRightPane$);
  return (
    id !== null &&
    id === (pane?.kind === "thread" ? pane.thread.threadId : pane?.threadId)
  );
});
