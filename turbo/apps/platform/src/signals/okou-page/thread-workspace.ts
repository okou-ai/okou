import { chatThreadWorkspaceContract } from "@okouai/api-contracts/client/chat-threads";
import type { ChatThreadWorkspace } from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";

export type WorkspacePopoverStep = "bound" | "devices" | "folders" | "path";

export interface ComposerWorkspaceUiSignals {
  readonly open$: Computed<boolean>;
  readonly step$: Computed<WorkspacePopoverStep>;
  readonly selectedConnectionId$: Computed<string | null>;
  readonly pathDraft$: Computed<string>;
  readonly setOpen$: Command<void, [boolean, ChatThreadWorkspace | null]>;
  readonly setStep$: Command<void, [WorkspacePopoverStep]>;
  readonly selectDevice$: Command<void, [string]>;
  readonly openPathInput$: Command<void, [string]>;
  readonly setPathDraft$: Command<void, [string]>;
}

export interface ComposerWorkspaceSignals {
  readonly workspace$: Computed<Promise<ChatThreadWorkspace | null>>;
  readonly setWorkspace$: Command<
    Promise<void>,
    [ChatThreadWorkspace | null, AbortSignal]
  >;
  readonly resetDraft$?: Command<void, []>;
  readonly ui: ComposerWorkspaceUiSignals;
}

export const threadWorkspaceEnabled$ = computed(async (get) => {
  const features = await get(featureSwitches$);
  return (
    features[FeatureSwitchKey.ThreadWorkspace] &&
    features[FeatureSwitchKey.RemoteDevices]
  );
});

const recentRevision$ = state(0);

const invalidateRecentWorkspaces$ = command(({ set }) => {
  set(recentRevision$, (current) => {
    return current + 1;
  });
});

export const recentWorkspaces$ = computed(
  async (get): Promise<readonly ChatThreadWorkspace[]> => {
    const session = get(authenticatedSessionKey$);
    get(recentRevision$);
    if (!session || !(await get(threadWorkspaceEnabled$))) {
      return [];
    }
    const { body } = await accept(
      get(apiClient$)(chatThreadWorkspaceContract).recent(),
      [200],
    );
    return body.workspaces;
  },
);

function createWorkspaceUiSignals(): ComposerWorkspaceUiSignals {
  const openState$ = state(false);
  const stepState$ = state<WorkspacePopoverStep>("devices");
  const selectedConnectionState$ = state<string | null>(null);
  const pathDraftState$ = state("");

  return {
    open$: computed((get) => {
      return get(openState$);
    }),
    step$: computed((get) => {
      return get(stepState$);
    }),
    selectedConnectionId$: computed((get) => {
      return get(selectedConnectionState$);
    }),
    pathDraft$: computed((get) => {
      return get(pathDraftState$);
    }),
    setOpen$: command(
      ({ set }, nextOpen: boolean, current: ChatThreadWorkspace | null) => {
        set(openState$, nextOpen);
        if (nextOpen) {
          set(selectedConnectionState$, current?.connectionId ?? null);
          set(stepState$, current ? "bound" : "devices");
          set(pathDraftState$, "");
        }
      },
    ),
    setStep$: command(({ set }, nextStep: WorkspacePopoverStep) => {
      set(stepState$, nextStep);
    }),
    selectDevice$: command(({ set }, connectionId: string) => {
      set(selectedConnectionState$, connectionId);
      set(stepState$, "folders");
    }),
    openPathInput$: command(({ set }, initialPath: string) => {
      set(pathDraftState$, initialPath);
      set(stepState$, "path");
    }),
    setPathDraft$: command(({ set }, nextPath: string) => {
      set(pathDraftState$, nextPath);
    }),
  };
}

export function createNewThreadWorkspaceSignals(): ComposerWorkspaceSignals {
  const draft$ = state<ChatThreadWorkspace | null>(null);
  const ui = createWorkspaceUiSignals();
  const workspace$ = computed((get): Promise<ChatThreadWorkspace | null> => {
    return Promise.resolve(get(draft$));
  });
  const setWorkspace$ = command(
    (
      { set },
      workspace: ChatThreadWorkspace | null,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      set(draft$, workspace);
      return Promise.resolve();
    },
  );
  const resetDraft$ = command(({ set }) => {
    set(draft$, null);
  });
  return {
    workspace$,
    setWorkspace$,
    resetDraft$,
    ui,
  };
}

export function createThreadWorkspaceSignals(
  threadId: string,
): ComposerWorkspaceSignals {
  const revision$ = state(0);
  const ui = createWorkspaceUiSignals();
  const optimistic$ = state<{
    readonly active: boolean;
    readonly value: ChatThreadWorkspace | null;
  }>({ active: false, value: null });

  const remoteWorkspace$ = computed(
    async (get): Promise<ChatThreadWorkspace | null> => {
      const session = get(authenticatedSessionKey$);
      get(revision$);
      if (!session || !(await get(threadWorkspaceEnabled$))) {
        return null;
      }
      const { body } = await accept(
        get(apiClient$)(chatThreadWorkspaceContract).get({
          params: { id: threadId },
        }),
        [200],
      );
      return body.workspace;
    },
  );

  const workspace$ = computed(
    async (get): Promise<ChatThreadWorkspace | null> => {
      const optimistic = get(optimistic$);
      if (optimistic.active) {
        return optimistic.value;
      }
      return await get(remoteWorkspace$);
    },
  );

  const setWorkspace$ = command(
    async (
      { get, set },
      workspace: ChatThreadWorkspace | null,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      const { body } = await accept(
        get(apiClient$)(chatThreadWorkspaceContract).update({
          params: { id: threadId },
          body: { workspace },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      );
      signal.throwIfAborted();
      set(optimistic$, { active: true, value: body.workspace });
      set(revision$, (current) => {
        return current + 1;
      });
      set(invalidateRecentWorkspaces$);
    },
  );

  return {
    workspace$,
    setWorkspace$,
    ui,
  };
}
