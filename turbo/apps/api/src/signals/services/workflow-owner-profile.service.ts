import type { WorkflowOwnerProfile } from "@okouai/api-contracts/contracts/workflows";
import { userCache } from "@okouai/db/schema/user-cache";
import { workflowOwnerProfileCache } from "@okouai/db/schema/workflow-owner-profile-cache";
import { and, eq, gt } from "drizzle-orm";
import { command } from "ccstate";

import { now, nowDate } from "../../lib/time";
import { clerk$, isClerkResourceNotFound } from "../external/clerk";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";

const POSITIVE_TTL_MS = 15 * 60 * 1000;

const MISSING_TTL_MS = 60 * 1000;

const storeOwnerProfile$ = command(
  async (
    { set },
    userId: string,
    profile: WorkflowOwnerProfile | null,
    signal: AbortSignal,
  ): Promise<void> => {
    const row = {
      found: profile !== null,
      displayName: profile?.displayName ?? null,
      imageUrl: profile?.imageUrl ?? null,
      expiresAt: new Date(now() + (profile ? POSITIVE_TTL_MS : MISSING_TTL_MS)),
    };
    await set(writeDb$)
      .insert(workflowOwnerProfileCache)
      .values({ userId, ...row })
      .onConflictDoUpdate({
        target: workflowOwnerProfileCache.userId,
        set: row,
      });
    signal.throwIfAborted();
  },
);

/** Call only after workflow visibility is authorized. Null means no such user. */
export const loadWorkflowOwnerProfile$ = command(
  async (
    { get, set },
    ownerUserId: string,
    signal: AbortSignal,
  ): Promise<WorkflowOwnerProfile | null> => {
    const [cached] = await get(db$)
      .select({
        name: userCache.name,
        email: userCache.email,
        imageUrl: userCache.imageUrl,
        cachedAt: userCache.cachedAt,
      })
      .from(userCache)
      .where(eq(userCache.userId, ownerUserId))
      .limit(1);
    signal.throwIfAborted();
    if (cached && now() - cached.cachedAt.getTime() < POSITIVE_TTL_MS) {
      return {
        displayName: cached.name ?? cached.email,
        imageUrl: cached.imageUrl,
      };
    }

    const [stored] = await get(db$)
      .select()
      .from(workflowOwnerProfileCache)
      .where(
        and(
          eq(workflowOwnerProfileCache.userId, ownerUserId),
          gt(workflowOwnerProfileCache.expiresAt, nowDate()),
        ),
      );
    signal.throwIfAborted();
    if (stored) {
      return stored.found
        ? { displayName: stored.displayName, imageUrl: stored.imageUrl }
        : null;
    }

    // The direct lookup has an authoritative 404 and no list/count pagination.
    const result = await settle(
      get(clerk$).users.getUser(ownerUserId, undefined, signal),
      signal,
    );
    if (!result.ok && !isClerkResourceNotFound(result.error)) {
      throw result.error;
    }
    const user = result.ok ? result.value : null;
    if (!user) {
      await set(storeOwnerProfile$, ownerUserId, null, signal);
      return null;
    }

    const email =
      user.emailAddresses.find((entry) => {
        return entry.id === user.primaryEmailAddressId;
      })?.emailAddress ??
      user.emailAddresses[0]?.emailAddress ??
      null;
    const name =
      [user.firstName, user.lastName].filter(Boolean).join(" ") || null;
    const imageUrl = user.imageUrl || null;
    // An existing user without email still has a display profile. Do not invent
    // an address to satisfy user_cache's NOT NULL identity-storage contract.
    if (email) {
      const cachedAt = nowDate();
      await set(writeDb$)
        .insert(userCache)
        .values({ userId: user.id, email, name, imageUrl, cachedAt })
        .onConflictDoUpdate({
          target: userCache.userId,
          set: { email, name, imageUrl, cachedAt },
        });
      signal.throwIfAborted();
      return { displayName: name ?? email, imageUrl };
    }
    const profile = { displayName: name, imageUrl };
    await set(storeOwnerProfile$, ownerUserId, profile, signal);
    return profile;
  },
);
