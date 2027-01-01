import { readWorkspace, storeWorkspace } from "./thread-workspace-storage";
import { explicitModelSettings } from "@okouai/core/auto-run-model";
import type {
  ChatThreadWorkspace,
  CodexServiceTier,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  modelSettingsSchema,
  type ModelSettings,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import type { SQL } from "drizzle-orm";

interface NewChatThreadArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly id?: string;
  readonly title?: string | null;
  readonly projectId?: string | null;
  readonly selectedModel: string;
  readonly hidden?: boolean;
  readonly modelSettings: ModelSettings;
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

/** The caller has already resolved the model and inherited settings. */
export function prepareChatThreadInsert(args: NewChatThreadArgs) {
  return {
    ...args,
    hidden: args.hidden ?? false,
    modelSettings: explicitModelSettings(args.modelSettings),
    workspace: storeWorkspace(args.workspace),
    workspaceId: args.workspaceId ?? null,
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
