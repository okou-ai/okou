import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { db$ } from "../external/db";
import type {
  ExecutionMemberIdentity,
  ExecutionMemberPreferences,
} from "./execution-member-metadata.service";
import { visibleModelSettings } from "./model-catalog.service";
import {
  defaultModelFirstPin,
  loadModelRouting$,
  type ModelRouting,
} from "./model-selection.service";

type ThreadPreferences = Pick<
  ExecutionMemberPreferences,
  "selectedModel" | "serviceTier" | "modelSettings"
>;

/** The saved choice may be unavailable. Keep its identity for admission while
 * projecting only visible effort settings into a new thread. */
export function newChatThreadDefaults(
  routing: ModelRouting,
  preference: ThreadPreferences | null | undefined,
) {
  return {
    ...defaultModelFirstPin(routing, preference),
    modelSettings: visibleModelSettings(
      routing.catalog,
      preference?.modelSettings,
    ),
  };
}

export type NewChatThreadDefaults = ReturnType<typeof newChatThreadDefaults>;

export const loadNewChatThreadDefaults$ = command(
  async (
    { get, set },
    owner: ExecutionMemberIdentity & { readonly model?: string | null },
    signal: AbortSignal,
  ) => {
    const [routing, [preference]] = await Promise.all([
      set(loadModelRouting$, owner, signal),
      get(db$)
        .select({
          selectedModel: orgMembersMetadata.selectedModel,
          serviceTier: orgMembersMetadata.serviceTier,
          modelSettings: orgMembersMetadata.modelSettings,
        })
        .from(orgMembersMetadata)
        .where(
          and(
            eq(orgMembersMetadata.orgId, owner.orgId),
            eq(orgMembersMetadata.userId, owner.userId),
          ),
        )
        .limit(1),
    ]);
    signal.throwIfAborted();
    return { routing, defaults: newChatThreadDefaults(routing, preference) };
  },
);
