import { command, computed, state } from "ccstate";
import { workflowsDetailContract } from "@okouai/api-contracts/client/workflows";
import type { WorkflowOwnerProfile } from "@okouai/api-contracts/contracts/workflows";

import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { clerk$, currentOrgInfo$, currentUserInfo$ } from "../auth.ts";
import { resetSignal } from "../utils.ts";

const MAX_PROFILES = 32;
const PROFILE_TTL_MS = 15 * 60 * 1000;
const UNAVAILABLE_TTL_MS = 60 * 1000;

interface ProfileEntry {
  readonly profile: WorkflowOwnerProfile;
  readonly expiresAt: number;
}

function scopeKey(userId?: string, orgId?: string): string {
  return JSON.stringify([userId, orgId]);
}

// A reactive identity guard hides a completed response immediately on account
// or organization changes, including a transition whose identity is pending.
export const workflowOwnerProfileIdentity$ = computed(async (get) => {
  const user = await get(currentUserInfo$);
  const org = await get(currentOrgInfo$);
  return scopeKey(user?.id, org?.id);
});

async function readOwnerProfile(
  createClient: ApiClientFactory,
  workflowId: string,
  signal: AbortSignal,
): Promise<WorkflowOwnerProfile> {
  // A failed profile read is retried on the next request; only 200 responses
  // enter the cache.
  const response = await accept(
    createClient(workflowsDetailContract).ownerProfile({
      params: { workflowId },
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  return response.body;
}

const resetProfileSignal$ = resetSignal();
const profileCache$ = state<{
  identity: string;
  profiles: Map<string, ProfileEntry>;
  signal: AbortSignal;
} | null>(null);

export const loadWorkflowOwnerProfile$ = command(
  async ({ get, set }, workflowId: string, signal: AbortSignal) => {
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const identity = scopeKey(clerk.user?.id, clerk.organization?.id);
    let cache = get(profileCache$);
    if (!cache || cache.identity !== identity) {
      const requestSignal = set(resetProfileSignal$, signal);
      cache = { identity, profiles: new Map(), signal: requestSignal };
      set(profileCache$, cache);
      const unsubscribe = clerk.addListener(() => {
        if (scopeKey(clerk.user?.id, clerk.organization?.id) !== identity) {
          set(resetProfileSignal$);
        }
      });
      requestSignal.addEventListener(
        "abort",
        () => {
          unsubscribe();
          set(profileCache$, null);
        },
        { once: true },
      );
    }
    const { profiles, signal: requestSignal } = cache;
    const scope = { scopeKey: identity, workflowId, owner: signal };
    for (const [id, entry] of profiles) {
      if (entry.expiresAt <= now()) {
        profiles.delete(id);
      }
    }
    const cached = profiles.get(workflowId);
    if (cached) {
      return { ...scope, profile: cached.profile };
    }
    const profile = await readOwnerProfile(
      get(apiClient$),
      workflowId,
      requestSignal,
    );
    signal.throwIfAborted();
    requestSignal.throwIfAborted();
    if (profiles.size >= MAX_PROFILES) {
      const oldest = profiles.keys().next().value;
      if (oldest !== undefined) {
        profiles.delete(oldest);
      }
    }
    profiles.set(workflowId, {
      profile,
      expiresAt:
        now() +
        (profile.displayName === null && profile.imageUrl === null
          ? UNAVAILABLE_TTL_MS
          : PROFILE_TTL_MS),
    });
    return { ...scope, profile };
  },
);
