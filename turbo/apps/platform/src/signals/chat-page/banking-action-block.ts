import { chatActionsContract } from "@okouai/api-contracts/client/chat-actions";
import { reverify$ } from "../reverification.ts";
import { bankingWorkspaceContract } from "@okouai/api-contracts/client/banking";
import type {
  BankingWorkspaceStatus,
  WorkspaceBankingConnectSessionRequest,
  BankingGrantDuration,
} from "@okouai/api-contracts/contracts/banking";
import { command, computed, state, type Command, type Computed } from "ccstate";

import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { setAblyLoop$ } from "../realtime.ts";
import {
  recordedCardCallback$,
  runChatActionCallback$,
  type ChatActionCallback,
} from "./action-callback.ts";

export interface BankingActionDescriptor extends ChatActionCallback {
  readonly actionId?: string;
  readonly reason: string;
  readonly originalUrl: string;
  readonly callbackPrompt: string;
  readonly threadId: string;
}

type BankingCardAction =
  | {
      readonly type: "connect";
      readonly mode: WorkspaceBankingConnectSessionRequest["mode"];
      readonly institutionLoginId?: string;
    }
  | {
      readonly type: "save";
      readonly accountIds: readonly string[];
      readonly duration: BankingGrantDuration;
    }
  | { readonly type: "revoke" };

export interface BankingCardUiState {
  readonly selectedAccountIds: readonly string[] | null;
  readonly duration: BankingGrantDuration;
  readonly editing: boolean | null;
  readonly confirmingRevoke: boolean;
}

export interface BankingSignals extends BankingActionDescriptor {
  readonly queued$: Computed<boolean>;
  readonly status$: Computed<Promise<BankingWorkspaceStatus>>;
  readonly subscribe$: Command<void, [AbortSignal]>;
  readonly uiState$: Computed<BankingCardUiState>;
  readonly continue$: Command<Promise<void>, [AbortSignal]>;
  readonly runAction$: Command<Promise<void>, [BankingCardAction, AbortSignal]>;
  readonly updateUiState$: Command<void, [Partial<BankingCardUiState>]>;
}

function createBankingStatusSignals(actionId?: string) {
  const reload$ = state(0);
  const status$ = computed(async (get) => {
    get(reload$);
    const client = get(apiClient$)(bankingWorkspaceContract);
    const result = await accept(
      client.accessRequestStatus({ query: { actionId } }),
      [200],
    );
    return result.body;
  });
  const refresh$ = command(({ set }) => {
    set(reload$, (version) => {
      return version + 1;
    });
  });
  return { status$, refresh$ };
}

function createBankingMutationSignals(
  descriptor: BankingActionDescriptor,
  refresh$: ReturnType<typeof createBankingStatusSignals>["refresh$"],
) {
  const startSession$ = command(
    async (
      { get, set },
      args: {
        readonly mode: WorkspaceBankingConnectSessionRequest["mode"];
        readonly institutionLoginId?: string;
      },
      signal: AbortSignal,
    ): Promise<string> => {
      const client = get(apiClient$)(bankingWorkspaceContract);
      const result = await accept(
        client.createConnectSession({
          body: {
            mode: args.mode,
            ...(args.institutionLoginId
              ? { institutionLoginId: args.institutionLoginId }
              : {}),
          },
          fetchOptions: { signal },
        }),
        [200],
      );
      signal.throwIfAborted();
      set(refresh$);
      return result.body.url;
    },
  );
  const saveGrant$ = command(
    async (
      { get, set },
      args: {
        readonly accountIds: readonly string[];
        readonly duration: BankingGrantDuration;
      },
      signal: AbortSignal,
    ): Promise<BankingWorkspaceStatus | null> => {
      const client = get(apiClient$)(bankingWorkspaceContract);
      if (!(await set(reverify$, signal))) {
        return null;
      }
      const result = await accept(
        client.saveGrant({
          body: {
            accountIds: [...args.accountIds],
            duration: args.duration,
            purpose: descriptor.reason,
          },
          fetchOptions: { signal },
        }),
        [200],
      );
      signal.throwIfAborted();
      set(refresh$);
      return result.body;
    },
  );
  const revokeGrant$ = command(
    async (
      { get, set },
      signal: AbortSignal,
    ): Promise<BankingWorkspaceStatus> => {
      const client = get(apiClient$)(bankingWorkspaceContract);
      const result = await accept(
        client.revokeGrant({
          body: {},
          fetchOptions: { signal },
        }),
        [200],
      );
      signal.throwIfAborted();
      set(refresh$);
      return result.body;
    },
  );
  return { startSession$, saveGrant$, revokeGrant$ };
}

function createBankingContinueSignal(
  descriptor: BankingActionDescriptor,
  queued$: ReturnType<typeof state<boolean>>,
) {
  const actionId = descriptor.actionId;
  if (actionId) {
    return command(async ({ get, set }, signal: AbortSignal) => {
      if (get(queued$)) {
        return;
      }
      const result = await accept(
        get(apiClient$)(chatActionsContract).decide({
          params: { actionId },
          body: { choice: "continue" },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      if (
        result.body.actionId !== actionId ||
        result.body.threadId !== descriptor.threadId ||
        result.body.status !== "approved" ||
        !result.body.continued
      ) {
        throw new Error("Bank access was not confirmed");
      }
      set(queued$, true);
    });
  }
  const callbackIds = descriptor.callbackIds ?? {
    clientEventId: crypto.randomUUID(),
    chatThreadSortEventId: crypto.randomUUID(),
  };
  return command(async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (await set(recordedCardCallback$, descriptor, signal)) {
      return;
    }
    await set(
      runChatActionCallback$,
      {
        threadId: descriptor.threadId,
        callbackPrompt: descriptor.callbackPrompt,
        callbackIds,
      },
      signal,
    );
  });
}

function createBankingSubscription(
  refresh$: ReturnType<typeof createBankingStatusSignals>["refresh$"],
): BankingSignals["subscribe$"] {
  const invalidate$ = command(({ set }) => {
    set(refresh$);
    return false;
  });
  return command(({ set }, signal: AbortSignal) => {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "bankingAccessChanged",
        loopCommand$: invalidate$,
      },
      signal,
    );
  });
}

function initialBankingCardUiState(): BankingCardUiState {
  return {
    selectedAccountIds: null,
    duration: "7d",
    editing: null,
    confirmingRevoke: false,
  };
}

function createBankingUiSignals(): Pick<
  BankingSignals,
  "uiState$" | "updateUiState$"
> {
  const internalUiState$ = state(initialBankingCardUiState());
  const uiState$ = computed((get): BankingCardUiState => {
    return get(internalUiState$);
  });
  const updateUiState$ = command(
    ({ set }, patch: Partial<BankingCardUiState>): void => {
      set(internalUiState$, (current) => {
        return { ...current, ...patch };
      });
    },
  );
  return { uiState$, updateUiState$ };
}

export function createBankingSignals(
  descriptor: BankingActionDescriptor,
  sharedStatusSignals?: ReturnType<typeof createBankingStatusSignals>,
): BankingSignals {
  const statusSignals =
    sharedStatusSignals ?? createBankingStatusSignals(descriptor.actionId);
  const mutationSignals = createBankingMutationSignals(
    descriptor,
    statusSignals.refresh$,
  );
  const uiSignals = createBankingUiSignals();
  const queued$ = state(false);
  const continue$ = createBankingContinueSignal(descriptor, queued$);
  const performAction$ = command(
    async ({ set }, action: BankingCardAction, signal: AbortSignal) => {
      signal.throwIfAborted();
      switch (action.type) {
        case "connect": {
          const popup = window.open("about:blank", "_blank");
          if (!popup) {
            throw new Error(
              i18n.t(($) => {
                return $.chat.banking.popupBlocked;
              }),
            );
          }
          popup.opener = null;
          const url = await set(mutationSignals.startSession$, action, signal);
          signal.throwIfAborted();
          popup.location.replace(url);
          return;
        }
        case "save": {
          const saved = await set(mutationSignals.saveGrant$, action, signal);
          signal.throwIfAborted();
          if (saved) {
            set(uiSignals.updateUiState$, { editing: false });
          }
          return;
        }
        case "revoke": {
          await set(mutationSignals.revokeGrant$, signal);
          signal.throwIfAborted();
          set(uiSignals.updateUiState$, {
            confirmingRevoke: false,
            editing: true,
            selectedAccountIds: [],
          });
          return;
        }
      }
    },
  );
  return {
    ...descriptor,
    queued$: computed((get) => {
      return get(queued$);
    }),
    status$: statusSignals.status$,
    ...uiSignals,
    subscribe$: createBankingSubscription(statusSignals.refresh$),
    continue$,
    runAction$: performAction$,
  };
}
