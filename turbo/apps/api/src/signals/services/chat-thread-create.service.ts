import { readWorkspace, storeWorkspace } from "./thread-workspace-storage";
import {
  AUTO_SELECTED_MODEL,
  isAutoSelectedModel,
  explicitModelSettings,
} from "@okouai/core/auto-run-model";
import type {
  ChatThreadWorkspace,
  CodexServiceTier,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  modelSettingsSchema,
  type ModelSettings,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { and, eq, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";

interface NewChatThreadArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly id?: string;
  readonly title?: string | null;
  readonly projectId?: string | null;
  readonly selectedModel: string | null;
  readonly hidden?: boolean;
  readonly modelSettings?: ModelSettings;
  readonly codexServiceTier: CodexServiceTier | null;
  readonly workspace?: ChatThreadWorkspace | null;
  readonly workspaceId?: string | null;
  readonly lastReadAt?: Date | SQL;
  readonly lastMessageAt?: Date;
  readonly createdAt?: Date;
  readonly updatedAt?: Date;
}

type CreatedThread = Pick<
  typeof chatThreads.$inferSelect,
  | "id"
  | "userId"
  | "title"
  | "selectedModel"
  | "hidden"
  | "modelSettings"
  | "codexServiceTier"
  | "createdAt"
> & {
  readonly projectId?: string | null;
  readonly workspace: ChatThreadWorkspace | null;
};

/** Pure INSERT plan. The owning command executes it in its own statement. */
export function prepareChatThreadInsert(args: NewChatThreadArgs) {
  const builder = new QueryBuilder();
  const defaults = builder.$with("new_chat_thread_defaults").as(
    builder
      .select({
        modelSettings: sql`COALESCE((
          SELECT jsonb_object_agg(key, value)
          FROM jsonb_each(${orgMembersMetadata.modelSettings})
          WHERE key NOT IN ('auto', 'okou-1.0', 'okou-1.0-pro', 'okou-1.0-max') AND key NOT LIKE '@preset/%'
        ), '{}'::jsonb)`
          .mapWith(orgMembersMetadata.modelSettings)
          .as("model_settings"),
      })
      .from(orgMembersMetadata)
      .where(
        and(
          eq(orgMembersMetadata.orgId, args.orgId),
          eq(orgMembersMetadata.userId, args.userId),
        ),
      )
      .limit(1),
  );
  return {
    // Omit the member lookup entirely when the owner supplied modelSettings.
    // Standalone creation can still resolve omitted preferences atomically.
    defaults: args.modelSettings !== undefined ? [] : [defaults],
    values: {
      ...args,
      hidden: args.hidden ?? false,
      selectedModel:
        args.selectedModel === null || isAutoSelectedModel(args.selectedModel)
          ? AUTO_SELECTED_MODEL
          : args.selectedModel,
      modelSettings:
        args.modelSettings === undefined
          ? sql`COALESCE((SELECT ${defaults.modelSettings} FROM ${defaults}), '{}'::jsonb)`
          : explicitModelSettings(args.modelSettings),
      workspace: storeWorkspace(args.workspace),
      workspaceId: args.workspaceId ?? null,
    },
  };
}

/** Validate the stored preferences before the creation owner may commit. */
export function createdChatThreadFromRow(
  row: Omit<CreatedThread, "hidden" | "workspace"> & {
    readonly hidden?: boolean;
    readonly workspace?: (typeof chatThreads.$inferSelect)["workspace"];
    readonly workspaceId?: string | null;
  },
): CreatedThread {
  return {
    ...row,
    hidden: row.hidden ?? false,
    modelSettings: modelSettingsSchema.parse(row.modelSettings),
    workspace: readWorkspace(row.workspace ?? null),
  };
}
