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
  loadModelRouting$,
  defaultModelSelectionPin,
  type ModelRouting,
} from "./model-selection.service";

type ThreadPreferences = Pick<
  ExecutionMemberPreferences,
  "selectedModel" | "serviceTier" | "modelSettings"
>;

/** Only a new thread without an explicit model inherits the member’s selection and tier. */
export function newChatThreadDefaults(
  routing: ModelRouting,
  preference: ThreadPreferences | null | undefined,
) {
  const selection = defaultModelSelectionPin(
    routing,
    preference?.selectedModel ?? null,
  );
  return {
    pin: selection,
    selectedModel: selection.selectedModel,
    codexServiceTier:
      selection.kind === "personal" &&
      selection.serviceTier === "priority" &&
      preference?.serviceTier === "priority"
        ? ("fast" as const)
        : null,
    modelSettings: visibleModelSettings(
      routing.catalog,
      preference?.modelSettings,
    ),
  };
}

export type NewChatThreadDefaults = ReturnType<typeof newChatThreadDefaults>;

export const loadNewChatThreadContext$ = command(
  async (
    { get, set },
    owner: ExecutionMemberIdentity & { readonly model?: string | null },
    signal: AbortSignal,
  ) => {
    const [preference] = await get(db$)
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
      .limit(1);
    signal.throwIfAborted();
    const routing = await set(
      loadModelRouting$,
      {
        ...owner,
        model:
          owner.model === undefined
            ? (preference?.selectedModel ?? null)
            : owner.model,
      },
      signal,
    );
    return { routing, preference };
  },
);

export const loadNewChatThreadDefaults$ = command(
  async ({ set }, owner: ExecutionMemberIdentity, signal: AbortSignal) => {
    const { routing, preference } = await set(
      loadNewChatThreadContext$,
      owner,
      signal,
    );
    signal.throwIfAborted();
    return newChatThreadDefaults(routing, preference);
  },
);
