import type { ChatOptionsFeedbackContext } from "@okouai/api-contracts/validators/chat-options";
import { command, computed, state, type Command, type Computed } from "ccstate";

export interface ComposerOptionsFeedbackSignals {
  readonly context$: Computed<ChatOptionsFeedbackContext | null>;
  readonly attach$: Command<void, [ChatOptionsFeedbackContext]>;
  readonly syncOption$: Command<
    void,
    [
      {
        readonly requestId: string;
        readonly optionId: string;
        readonly optionLabel: string;
      },
    ]
  >;
  readonly clear$: Command<void, [requestId?: string]>;
}

export function createComposerOptionsFeedbackSignals(
  focusEditor$: Command<void, []>,
): ComposerOptionsFeedbackSignals {
  const contextState$ = state<ChatOptionsFeedbackContext | null>(null);
  const context$ = computed((get) => {
    return get(contextState$);
  });

  const attach$ = command(({ set }, context: ChatOptionsFeedbackContext) => {
    set(contextState$, context);
    set(focusEditor$);
  });

  const syncOption$ = command(
    (
      { get, set },
      update: {
        readonly requestId: string;
        readonly optionId: string;
        readonly optionLabel: string;
      },
    ) => {
      const current = get(contextState$);
      if (!current || current.requestId !== update.requestId) {
        return;
      }
      set(contextState$, {
        ...current,
        optionId: update.optionId,
        optionLabel: update.optionLabel,
      });
    },
  );

  const clear$ = command(({ get, set }, requestId?: string) => {
    const current = get(contextState$);
    if (!current) {
      return;
    }
    if (requestId !== undefined && current.requestId !== requestId) {
      return;
    }
    set(contextState$, null);
  });

  return {
    context$,
    attach$,
    syncOption$,
    clear$,
  };
}
