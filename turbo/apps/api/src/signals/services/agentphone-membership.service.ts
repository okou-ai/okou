import { command, computed } from "ccstate";
import { sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { clerk$, isClerkResourceNotFound } from "../external/clerk";
import { listAllUserOrganizationMemberships } from "../external/clerk-organization-lists";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";
import { phoneRevocationCtes, type PhoneOwner } from "./agentphone-revocation";

/** Phone messages have no browser session. Read current membership, bypassing
 * the role cache, and only accept links issued during this membership. */
export function createPhoneMembershipStart(
  owner: PhoneOwner,
  signal?: AbortSignal,
) {
  return computed(async (get) => {
    const result = await settle(
      listAllUserOrganizationMemberships(
        get(clerk$).users,
        owner.userId,
        undefined,
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      if (isClerkResourceNotFound(result.error)) {
        return null;
      }
      throw result.error;
    }
    const membership = result.value.find((entry) => {
      return entry.organization.id === owner.orgId;
    });
    if (!membership) {
      return null;
    }
    if (!Number.isFinite(membership.createdAt)) {
      throw new Error("Missing phone owner membership creation time");
    }
    return new Date(membership.createdAt);
  });
}

export const validatePhoneMembership$ = command(
  async (
    { get, set },
    credential: PhoneOwner & { readonly createdAt: Date },
    signal: AbortSignal,
  ) => {
    const checkedAt = nowDate();
    const joinedAt = await get(createPhoneMembershipStart(credential, signal));
    signal.throwIfAborted();
    if (joinedAt && credential.createdAt >= joinedAt) {
      return true;
    }
    // Old bindings can predate membership cleanup. Only a definitive miss or
    // a newer membership can retire them, never a failed directory request.
    const revoke = phoneRevocationCtes(credential, joinedAt ?? checkedAt);
    await set(writeDb$).execute(sql`WITH ${revoke} SELECT 1`);
    signal.throwIfAborted();
    return false;
  },
);
