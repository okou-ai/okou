import { sql } from "drizzle-orm";
import {
  check,
  foreignKey,
  index,
  pgTable,
  unique,
  uuid,
  varchar,
} from "drizzle-orm/pg-core";
import { computerUseHosts } from "./computer-use-host";
import { projects } from "./project";
import { chatThreadColumns } from "../columns/chat-thread";

/**
 * Chat Threads table
 * User-facing conversation thread identity, created before any run starts.
 * Event sequence positions are allocated in `chat_event_sequences`.
 */
export const chatThreads = pgTable(
  "chat_threads",
  {
    ...chatThreadColumns(),
    // #56988 retired these runtime fields. Keep the physical columns until
    // the separate rollback and drain checks in #57068 permit contraction.
    framework: varchar("framework", { length: 64 }),
    frameworkSessionId: varchar("framework_session_id", { length: 255 }),
    frameworkSessionRunId: uuid("framework_session_run_id"),
    // Keep the physical FK until API builds selecting the old column drain
    // and are excluded from rollback. #55727 removed its last reader.
    computerUseHostId: uuid("computer_use_host_id").references(
      () => {
        return computerUseHosts.id;
      },
      { onDelete: "set null" },
    ),
  },
  (table) => {
    return [
      unique("uq_chat_threads_id_user").on(table.id, table.userId),
      foreignKey({
        columns: [table.projectId, table.userId],
        foreignColumns: [projects.id, projects.userId],
        name: "chat_threads_project_owner_fk",
      }).onDelete("no action"),
      index("chat_threads_user_project_activity_idx")
        .on(
          table.userId,
          table.projectId,
          table.lastMessageAt.desc(),
          table.id.desc(),
        )
        .where(sql`${table.projectId} IS NOT NULL`),
      check(
        "chat_threads_canonical_selection_check",
        sql`${table.selectedModel} NOT IN ('okou-1.0', 'okou-1.0-pro', 'okou-1.0-max') AND ${table.selectedModel} NOT LIKE '@preset/%'`,
      ),
      check(
        "chat_threads_selected_model_check",
        sql`char_length(${table.selectedModel}) > 0`,
      ),
      check(
        "chat_threads_explicit_model_settings_check",
        sql`jsonb_typeof(${table.modelSettings}) = 'object' AND NOT jsonb_path_exists(${table.modelSettings}, '$.keyvalue() ? (@.key == "auto" || @.key == "okou-1.0" || @.key == "okou-1.0-pro" || @.key == "okou-1.0-max" || @.key starts with "@preset/")')`,
      ),
      check(
        "chk_chat_threads_codex_service_tier",
        sql`${table.codexServiceTier} IS NULL OR ${table.codexServiceTier} IN ('fast', 'ultrafast')`,
      ),
      index("idx_chat_threads_user_last_message_id").on(
        table.userId,
        table.lastMessageAt.desc(),
        table.id.desc(),
      ),
      index("idx_chat_threads_user_org_last_terminal_id")
        .on(
          table.userId,
          table.orgId,
          table.lastTerminalAt.desc(),
          table.id.desc(),
        )
        .where(
          sql`${table.hidden} = false AND ${table.muted} = false AND ${table.lastTerminalAt} IS NOT NULL`,
        ),
      check(
        "chat_threads_workspace_check",
        sql`${table.workspace} IS NULL OR (jsonb_typeof(${table.workspace}) = 'object' AND jsonb_typeof(${table.workspace} -> 'connectionId') = 'string' AND jsonb_typeof(${table.workspace} -> 'path') = 'string' AND char_length(${table.workspace} ->> 'path') > 0)`,
      ),
      index("chat_threads_user_workspace_jsonb_idx")
        .on(table.userId, table.orgId, table.updatedAt.desc())
        .where(sql`${table.workspace} IS NOT NULL`),
      index("idx_chat_threads_workspace_id")
        .on(table.workspaceId)
        .where(sql`${table.workspaceId} IS NOT NULL`),
    ];
  },
);
