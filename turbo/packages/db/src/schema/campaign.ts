import { sql } from "drizzle-orm";
import {
  boolean,
  check,
  foreignKey,
  index,
  integer,
  jsonb,
  pgTable,
  primaryKey,
  text,
  timestamp,
  unique,
  uniqueIndex,
  uuid,
} from "drizzle-orm/pg-core";
import type {
  CampaignContactProfile,
  CampaignEmailTemplates,
  CampaignFollowUpDays,
  CampaignPersona,
  PeopleFormFields,
  PeopleFormValues,
} from "../jsonb-contracts/campaign";
import { chatThreads } from "./chat-thread";
import { connectors } from "./connector";
import { mailDrafts } from "./mail-draft";

export const CAMPAIGN_STATUSES = [
  "sourcing",
  "draft",
  "running",
  "paused",
  "completed",
] as const;
export type CampaignStatus = (typeof CAMPAIGN_STATUSES)[number];

export const CAMPAIGN_CONTACT_STATUSES = [
  "ready",
  "contacted",
  "replied",
  "meeting",
  "on_hold",
  "paused",
  "closed",
] as const;
export type CampaignContactStatus = (typeof CAMPAIGN_CONTACT_STATUSES)[number];

/**
 * Interactive criteria clarification form rendered in a chat thread when the
 * user's search intent needs structured confirmation. Decoupled from campaigns.
 */
export const peopleForms = pgTable(
  "people_forms",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    chatThreadId: uuid("chat_thread_id")
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    title: text("title").notNull(),
    confirmLabel: text("confirm_label"),
    fields: jsonb("fields").$type<PeopleFormFields>().default([]).notNull(),
    values: jsonb("values").$type<PeopleFormValues>(),
    isConfirmed: boolean("is_confirmed").default(false).notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("idx_people_forms_chat_thread").on(
        table.chatThreadId,
        table.createdAt,
      ),
      index("idx_people_forms_org_user").on(
        table.orgId,
        table.userId,
        table.createdAt,
      ),
    ];
  },
);

/**
 * Outreach email strategy, follow-up cadence, sender connector binding, and
 * candidate templates for a campaign. Display name and email address are read
 * from the referenced `connectors` row instead of duplicated here.
 */
export const campaignEmailStrategies = pgTable(
  "campaign_email_strategies",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    strategy: text("strategy").notNull(),
    followUpDays: jsonb("follow_up_days")
      .$type<CampaignFollowUpDays>()
      .default([])
      .notNull(),
    senderConnectorId: uuid("sender_connector_id").references(
      () => {
        return connectors.id;
      },
      { onDelete: "set null" },
    ),
    templates: jsonb("templates")
      .$type<CampaignEmailTemplates>()
      .default([])
      .notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("idx_campaign_email_strategies_org_user").on(
        table.orgId,
        table.userId,
        table.createdAt,
      ),
    ];
  },
);

/**
 * Top-level people search & outreach campaign owned by `(org_id, user_id)`.
 * Created silently as `sourcing` when finding people begins, promoted to
 * `draft` when the user clicks Create campaign, and switched to `running` on
 * Launch campaign. Linked to chat threads via `campaign_chat_threads` so
 * deleting a thread never deletes a campaign.
 */
export const campaigns = pgTable(
  "campaigns",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    title: text("title").notNull(),
    status: text("status")
      .$type<CampaignStatus>()
      .default("sourcing")
      .notNull(),
    persona: jsonb("persona").$type<CampaignPersona>(),
    emailStrategyId: uuid("email_strategy_id").references(
      () => {
        return campaignEmailStrategies.id;
      },
      { onDelete: "set null" },
    ),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("idx_campaigns_org_user_updated").on(
        table.orgId,
        table.userId,
        table.updatedAt.desc(),
      ),
      check(
        "chk_campaigns_status",
        sql`${table.status} IN ('sourcing', 'draft', 'running', 'paused', 'completed')`,
      ),
    ];
  },
);

/**
 * Many-to-many join linking campaigns with the chat threads in which they were
 * created or revisited.
 */
export const campaignChatThreads = pgTable(
  "campaign_chat_threads",
  {
    campaignId: uuid("campaign_id")
      .references(
        () => {
          return campaigns.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    chatThreadId: uuid("chat_thread_id")
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      primaryKey({ columns: [table.campaignId, table.chatThreadId] }),
      index("idx_campaign_chat_threads_thread").on(
        table.chatThreadId,
        table.createdAt.desc(),
      ),
    ];
  },
);

/**
 * Contacts sourced into a campaign. Keeps queryable core columns flat and
 * stores scenario-specific profile details in `profile` jsonb. Semantic dedupe
 * is handled by the agent across sourcing waves; the partial unique email index
 * prevents duplicate sends to the same email address within a campaign.
 */
export const campaignContacts = pgTable(
  "campaign_contacts",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    campaignId: uuid("campaign_id")
      .references(
        () => {
          return campaigns.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    name: text("name").notNull(),
    email: text("email"),
    status: text("status")
      .$type<CampaignContactStatus>()
      .default("ready")
      .notNull(),
    profile: jsonb("profile")
      .$type<CampaignContactProfile>()
      .default([])
      .notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      unique("uq_campaign_contacts_campaign_id_id").on(
        table.campaignId,
        table.id,
      ),
      uniqueIndex("uq_campaign_contacts_email")
        .on(table.campaignId, sql`lower(${table.email})`)
        .where(sql`${table.email} IS NOT NULL`),
      index("idx_campaign_contacts_campaign_status").on(
        table.campaignId,
        table.status,
      ),
      index("idx_campaign_contacts_campaign_created").on(
        table.campaignId,
        table.createdAt,
      ),
      check(
        "chk_campaign_contacts_status",
        sql`${table.status} IN ('ready', 'contacted', 'replied', 'meeting', 'on_hold', 'paused', 'closed')`,
      ),
    ];
  },
);

/**
 * Campaign email schedule & step bridge to `mail_drafts`. Delivery status,
 * `sent_at`, thread IDs, and bounces stay on `mail_drafts` as the single source
 * of truth; follow-up steps (`sequence_step > 0`) hold pre-generated `subject`
 * and `body` for user review until step 0 sends and supplies a thread ID.
 */
export const campaignEmails = pgTable(
  "campaign_emails",
  {
    id: uuid("id").defaultRandom().primaryKey(),
    campaignId: uuid("campaign_id")
      .references(
        () => {
          return campaigns.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    contactId: uuid("contact_id").notNull(),
    mailDraftId: uuid("mail_draft_id").references(
      () => {
        return mailDrafts.id;
      },
      { onDelete: "set null" },
    ),
    sequenceStep: integer("sequence_step").default(0).notNull(),
    delayDays: integer("delay_days").default(0).notNull(),
    subject: text("subject"),
    body: text("body"),
    scheduledAt: timestamp("scheduled_at"),
    repliedAt: timestamp("replied_at"),
    skippedAt: timestamp("skipped_at"),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      foreignKey({
        name: "campaign_emails_campaign_contact_fk",
        columns: [table.campaignId, table.contactId],
        foreignColumns: [campaignContacts.campaignId, campaignContacts.id],
      }).onDelete("cascade"),
      uniqueIndex("uq_campaign_emails_step").on(
        table.campaignId,
        table.contactId,
        table.sequenceStep,
      ),
      index("idx_campaign_emails_campaign").on(table.campaignId),
      index("idx_campaign_emails_scheduled")
        .on(table.scheduledAt)
        .where(
          sql`${table.scheduledAt} IS NOT NULL AND ${table.mailDraftId} IS NULL AND ${table.skippedAt} IS NULL`,
        ),
      check(
        "chk_campaign_emails_sequence_step_nonneg",
        sql`${table.sequenceStep} >= 0`,
      ),
      check(
        "chk_campaign_emails_delay_days_nonneg",
        sql`${table.delayDays} >= 0`,
      ),
    ];
  },
);
