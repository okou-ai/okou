import { workspacesContract } from "@okouai/api-contracts/client/workspaces";
import type { ChatThreadWorkspace } from "@okouai/api-contracts/contracts/chat-threads";
import {
  workspacesChangedEvent,
  workspaceSkillsChangedEvent,
} from "@okouai/api-contracts/validators/workspaces";
import type {
  WorkspaceSkill,
  WorkspaceSummary,
} from "@okouai/api-contracts/contracts/workspaces";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { setAblyInvalidationLoop$ } from "./realtime.ts";
import { rootVersion$ } from "./root-signal.ts";

const workspacesRevision$ = state(0);
const workspaceSkillsRevision$ = state(0);

export const invalidateWorkspaces$ = command(({ set }) => {
  set(workspacesRevision$, (current) => {
    return current + 1;
  });
});

export const invalidateWorkspaceSkills$ = command(({ set }) => {
  set(workspaceSkillsRevision$, (current) => {
    return current + 1;
  });
});

export const subscribeWorkspacesRealtime$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyInvalidationLoop$,
      {
        scope: "credential",
        topic: workspacesChangedEvent,
        invalidations: [invalidateWorkspaces$],
      },
      signal,
    );
    set(
      setAblyInvalidationLoop$,
      {
        scope: "credential",
        topic: workspaceSkillsChangedEvent,
        invalidations: [invalidateWorkspaceSkills$, invalidateWorkspaces$],
      },
      signal,
    );
  },
);

export const workspaces$ = computed(
  async (get): Promise<readonly WorkspaceSummary[]> => {
    const session = get(authenticatedSessionKey$);
    get(workspacesRevision$);
    if (!session) {
      return [];
    }
    const features = await get(featureSwitches$);
    if (!features[FeatureSwitchKey.RemoteDevices]) {
      return [];
    }
    const { body } = await accept(
      get(apiClient$)(workspacesContract).list(),
      [200],
    );
    return body.workspaces;
  },
);

export function resolveWorkspaceByBinding(
  list: readonly WorkspaceSummary[],
  binding: ChatThreadWorkspace | null,
): WorkspaceSummary | null {
  if (!binding) {
    return null;
  }
  return (
    list.find((item) => {
      return (
        item.connectionId === binding.connectionId && item.path === binding.path
      );
    }) ?? null
  );
}

const workspaceSkillsCache$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return new Map<string, Computed<Promise<readonly WorkspaceSkill[]>>>();
});

export function workspaceSkillsSignal(
  workspaceId: string,
): Computed<Promise<readonly WorkspaceSkill[]>> {
  return computed(async (get): Promise<readonly WorkspaceSkill[]> => {
    const cache = get(workspaceSkillsCache$);
    let entry = cache.get(workspaceId);
    if (!entry) {
      entry = computed(async (innerGet): Promise<readonly WorkspaceSkill[]> => {
        const session = innerGet(authenticatedSessionKey$);
        innerGet(workspaceSkillsRevision$);
        if (!session) {
          return [];
        }
        const response = await accept(
          innerGet(apiClient$)(workspacesContract).skills({
            params: { id: workspaceId },
          }),
          [200, 404],
          undefined,
          { showErrorToast: false },
        );
        if (response.status !== 200) {
          return [];
        }
        return response.body.skills;
      });
      cache.set(workspaceId, entry);
    }
    return await get(entry);
  });
}

export const upsertWorkspace$ = command(
  async (
    { get, set },
    body: {
      readonly connectionId: string;
      readonly path: string;
      readonly name?: string;
    },
    signal: AbortSignal,
  ): Promise<WorkspaceSummary | null> => {
    const response = await accept(
      get(apiClient$)(workspacesContract).upsert({
        body,
        fetchOptions: { signal },
      }),
      [200, 404],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    if (response.status !== 200) {
      return null;
    }
    set(invalidateWorkspaces$);
    return response.body.workspace;
  },
);
