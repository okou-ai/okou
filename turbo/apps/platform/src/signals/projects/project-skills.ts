import { projectsContract } from "@okouai/api-contracts/client/projects";
import { workspaceSkillsChangedEvent } from "@okouai/api-contracts/validators/workspaces";
import type { WorkspaceSkill } from "@okouai/api-contracts/contracts/workspaces";
import { command, computed, state } from "ccstate";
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

// Each composer reads its current project only. Navigation drops the old
// dependency, and realtime invalidations still refresh every mounted reader.
export const projectSkills$ = computed((get) => {
  const session = get(authenticatedSessionKey$);
  get(rootVersion$);
  get(projectSkillsRevision$);
  const client = get(apiClient$)(projectsContract);
  return async (projectId: string): Promise<readonly WorkspaceSkill[]> => {
    if (!session) {
      return [];
    }
    const response = await accept(
      client.skills({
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
  };
});
