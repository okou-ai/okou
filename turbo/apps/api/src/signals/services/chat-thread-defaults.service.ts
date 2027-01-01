import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { badRequestMessage } from "../../lib/error";
import { db$ } from "../external/db";
import type {
  ExecutionMemberIdentity,
  ExecutionMemberPreferences,
} from "./execution-member-metadata.service";
import { visibleModelSettings } from "./model-catalog.service";
import {
  loadModelRouting$,
  resolveModelSelectionPin,
  type ModelRouting,
} from "./model-selection.service";

type ThreadPreferences = Pick<
  ExecutionMemberPreferences,
  "selectedModel" | "serviceTier" | "modelSettings"
>;

/** Only a new thread inherits the saved selection. An explicit model also resets its tier. */
export function newChatThreadDefaults(
  routing: ModelRouting,
  preference: ThreadPreferences | null | undefined,
  model?: string | null,
) {
  const selection =
    model === undefined
      ? resolveModelSelectionPin(
          routing,
          preference?.selectedModel ?? null,
          "default",
        )
      : resolveModelSelectionPin(routing, model, "configure");
  if ("status" in selection) {
    return selection;
  }
  if (selection.kind === "unavailable") {
    return badRequestMessage(
      "The selected personal subscription model is unavailable",
    );
  }
  return {
    pin: selection,
    selectedModel: selection.selectedModel,
    codexServiceTier:
      model === undefined &&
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

export type NewChatThreadDefaults = Exclude<
  ReturnType<typeof newChatThreadDefaults>,
  { status: number }
>;

export const loadNewChatThreadDefaults$ = command(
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
    return {
      catalog: routing.catalog,
      defaults: newChatThreadDefaults(routing, preference, owner.model),
    };
  },
);
