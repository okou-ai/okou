import type { ModelSettings } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { and, eq } from "drizzle-orm";

import { command } from "ccstate";
import { writeDb$ } from "../external/db";
import { modelCatalog$, visibleModelSettings } from "./model-catalog.service";

interface NewChatThreadDefaults {
  readonly modelSettings: ModelSettings;
}

export const loadNewChatThreadDefaults$ = command(
  async (
    { get, set },
    args: { readonly orgId: string; readonly userId: string },
    signal?: AbortSignal,
  ): Promise<NewChatThreadDefaults> => {
    const db = set(writeDb$);
    const [catalog, [member]] = await Promise.all([
      get(modelCatalog$),
      db
        .select({ modelSettings: orgMembersMetadata.modelSettings })
        .from(orgMembersMetadata)
        .where(
          and(
            eq(orgMembersMetadata.orgId, args.orgId),
            eq(orgMembersMetadata.userId, args.userId),
          ),
        )
        .limit(1),
    ]);
    signal?.throwIfAborted();
    return {
      modelSettings: visibleModelSettings(catalog, member?.modelSettings),
    };
  },
);
