import type { ShortcutPreferences } from "@okouai/db/jsonb-contracts/keyboard-shortcuts";
import {
  boolean,
  jsonb,
  smallint,
  text,
  timestamp,
  varchar,
} from "drizzle-orm/pg-core";
import type { ModelSettings } from "@okouai/db/jsonb-contracts/chat-model-settings";
import type { RecentWorkflowIds } from "@okouai/db/jsonb-contracts/workflow";
import type { ChatThreadServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import type { PresentationOutputFormat } from "@okouai/api-contracts/validators/presentation-output-format";
import type {
  ColorTheme,
  ImagePreviewMode,
  ThemePreference,
} from "@okouai/api-contracts/contracts/user-preferences";

/** Member preference columns shared by the runtime and migration-owned tables. */
export function orgMembersMetadataColumns() {
  return {
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    timezone: text("timezone"),
    /** User intent; execution availability never overwrites this preference. */
    proactiveSuggestionsEnabled: boolean("proactive_suggestions_enabled"),
    proactiveLearningEnabled: boolean("proactive_learning_enabled"),
    locale: text("locale"),
    /** Null is eligible for legacy import; an empty array is already initialized. */
    recentWorkflowIds: jsonb("recent_workflow_ids").$type<RecentWorkflowIds>(),
    onboardingRole: text("onboarding_role"),
    shortcuts: jsonb("shortcuts")
      .$type<ShortcutPreferences>()
      .notNull()
      .default({}),
    sendMode: text("send_mode").notNull().default("enter"),
    imagePreviewMode: text("image_preview_mode")
      .$type<ImagePreviewMode>()
      .notNull()
      .default("sidebar"),
    theme: text("theme").$type<ThemePreference>(),
    colorTheme: text("color_theme").$type<ColorTheme>(),
    /** Null uses the default For you cover. */
    forYouCoverId: text("for_you_cover_id"),
    threadRecentsCollapsed: boolean("thread_recents_collapsed")
      .notNull()
      .default(true),
    threadRecentsExpandedRows: smallint("thread_recents_expanded_rows")
      .notNull()
      .default(3),
    selectedModel: varchar("selected_model", { length: 255 })
      .default("auto")
      .notNull(),
    /** Sparse defaults keyed by run model. */
    modelSettings: jsonb("model_settings")
      .$type<ModelSettings>()
      .default({})
      .notNull(),
    serviceTier: varchar("service_tier", {
      length: 32,
    }).$type<ChatThreadServiceTier>(),
    /** Member setting for built-in image generation; null uses the default. */
    selectedImageModel: varchar("selected_image_model", { length: 255 }),
    /** Workspace member's presentation preference; null means unselected. */
    presentationFormat: text(
      "presentation_format",
    ).$type<PresentationOutputFormat>(),
    onboardingDone: boolean("onboarding_done").notNull().default(false),
    /**
     * When this member finished the source-first onboarding in this org.
     *
     * Only a non-admin member's own completion writes it; an admin's completion
     * stays organization-wide in `org_metadata.onboarding_complete`. Null means
     * this member has not finished it, not that they must: members who already
     * use the workspace are never sent through onboarding.
     */
    onboardingCompletedAt: timestamp("onboarding_completed_at"),
    debugRunUntil: timestamp("debug_run_until"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  };
}
