import { projectsContract } from "@okouai/api-contracts/client/projects";
import { workspaceSkillsChangedEvent } from "@okouai/api-contracts/validators/workspaces";
import type { WorkspaceSkill } from "@okouai/api-contracts/contracts/workspaces";
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { rootVersion$ } from "../root-signal.ts";

const projectSkillsRevision$ = state(0);

export const invalidateProjectSkills$ = command(({ set }) => {
  set(projectSkillsRevision$, (current) => {
    return current + 1;
  });
});

export const subscribeProjectSkillsRealtime$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyInvalidationLoop$,
      {
        scope: "credential",
        topic: workspaceSkillsChangedEvent,
        invalidations: [invalidateProjectSkills$],
      },
      signal,
    );
  },
);

const projectSkillsCache$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return new Map<string, Computed<Promise<readonly WorkspaceSkill[]>>>();
});

export function projectSkillsSignal(
  projectId: string,
): Computed<Promise<readonly WorkspaceSkill[]>> {
  return computed(async (get): Promise<readonly WorkspaceSkill[]> => {
    const cache = get(projectSkillsCache$);
    let entry = cache.get(projectId);
    if (!entry) {
      entry = computed(async (innerGet): Promise<readonly WorkspaceSkill[]> => {
        const session = innerGet(authenticatedSessionKey$);
        innerGet(projectSkillsRevision$);
        if (!session) {
          return [];
        }
        const response = await accept(
          innerGet(apiClient$)(projectsContract).skills({
            params: { id: projectId },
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
      cache.set(projectId, entry);
    }
    return await get(entry);
  });
}
