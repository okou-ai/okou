import { command } from "ccstate";
import type {
  AddCampaignContactsInput,
  AddCampaignContactsResponse,
  CampaignContact,
  CampaignCounts,
  CampaignDetail,
  CampaignEmail,
  CampaignEmailCounts,
  CampaignEmailDeliveryState,
  CampaignEmailDraftInfo,
  CampaignEmailStrategy,
  CampaignEmailTab,
  CampaignEmailTemplate,
  CampaignPersona,
  CampaignSenderConnector,
  CampaignStatus,
  CampaignSummary,
  ConfirmPeopleFormInput,
  CreateCampaignEmailStrategyInput,
  CreateCampaignInput,
  CreatePeopleFormInput,
  ListCampaignEmailsQuery,
  ListCampaignEmailsResponse,
  ListCampaignSenderConnectorsResponse,
  ListCampaignsQuery,
  MergeCampaignInput,
  PeopleForm,
  PeopleFormField,
  PeopleFormValue,
  PeopleFormValues,
  UpdateCampaignContactInput,
  UpdateCampaignEmailInput,
  UpdateCampaignEmailStrategyInput,
  UpdateCampaignInput,
  UpsertCampaignEmailsInput,
} from "@okouai/api-contracts/contracts/campaign";
import { campaignRefUrl } from "@okouai/core/campaign-workspace";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { connectors } from "@okouai/db/runtime/connector";
import {
  campaignChatThreads,
  campaignContacts,
  campaignEmailStrategies,
  campaignEmails,
  campaigns,
  peopleForms,
} from "@okouai/db/schema/campaign";
import { mailDrafts } from "@okouai/db/schema/mail-draft";
import { and, asc, desc, eq, inArray, or } from "drizzle-orm";

import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { db$, writeDb$, type Db, type ReadonlyDb } from "../external/db";

export type CampaignMutationResult<T> =
  | { readonly kind: "ok"; readonly data: T }
  | { readonly kind: "bad_request"; readonly message: string }
  | { readonly kind: "not_found"; readonly message: string }
  | { readonly kind: "conflict"; readonly message: string };

const MAIL_CONNECTOR_SLUGS = ["gmail", "outlook-mail"] as const;

const ALLOWED_STATUS_TRANSITIONS: Readonly<
  Record<CampaignStatus, readonly CampaignStatus[]>
> = {
  sourcing: ["draft"],
  draft: ["running", "paused", "completed"],
  running: ["paused", "completed"],
  paused: ["running", "completed"],
  completed: [],
};

// ---------------------------------------------------------------------------
// Pure Validation & Derivation Helpers
// ---------------------------------------------------------------------------

function validateCampaignStatusTransition(
  from: CampaignStatus,
  to: CampaignStatus,
): string | null {
  if (from === to) {
    return null;
  }
  const allowed = ALLOWED_STATUS_TRANSITIONS[from];
  if (!allowed.includes(to)) {
    return `Cannot transition campaign status from "${from}" to "${to}"`;
  }
  return null;
}

function isNonEmptyValue(value: PeopleFormValue | undefined): boolean {
  if (value === undefined) {
    return false;
  }
  if (typeof value === "string") {
    return value.trim().length > 0;
  }
  if (typeof value === "number") {
    return Number.isFinite(value);
  }
  return value.length > 0;
}

function validateFieldValue(
  field: PeopleFormField,
  value: PeopleFormValue,
  contextLabel: string,
): string | null {
  switch (field.type) {
    case "text": {
      if (typeof value !== "string") {
        return `${contextLabel} for "${field.key}" must be a string`;
      }
      return null;
    }
    case "number": {
      if (typeof value !== "number" || !Number.isFinite(value)) {
        return `${contextLabel} for "${field.key}" must be a finite number`;
      }
      return null;
    }
    case "single_select": {
      if (typeof value !== "string") {
        return `${contextLabel} for "${field.key}" must be a string`;
      }
      if (!field.allowCustom && value.trim().length > 0) {
        const allowed = new Set(
          (field.options ?? []).map((opt) => {
            return opt.value;
          }),
        );
        if (!allowed.has(value)) {
          return `${contextLabel} for "${field.key}" must match one of the declared options`;
        }
      }
      return null;
    }
    case "multi_select": {
      if (!Array.isArray(value)) {
        return `${contextLabel} for "${field.key}" must be an array of strings`;
      }
      if (!field.allowCustom) {
        const allowed = new Set(
          (field.options ?? []).map((opt) => {
            return opt.value;
          }),
        );
        for (const item of value) {
          if (!allowed.has(item)) {
            return `${contextLabel} for "${field.key}" contains an undeclared option "${item}"`;
          }
        }
      }
      return null;
    }
    case "tags": {
      if (!Array.isArray(value)) {
        return `${contextLabel} for "${field.key}" must be an array of strings`;
      }
      return null;
    }
  }
}

function validatePeopleFormFields(
  fields: readonly PeopleFormField[],
): string | null {
  const seenKeys = new Set<string>();
  for (const field of fields) {
    if (seenKeys.has(field.key)) {
      return `Duplicate form field key "${field.key}"`;
    }
    seenKeys.add(field.key);

    if (field.type === "single_select" || field.type === "multi_select") {
      if (!field.options || field.options.length === 0) {
        return `Field "${field.key}" of type "${field.type}" requires at least one option`;
      }
      const seenValues = new Set<string>();
      for (const option of field.options) {
        if (seenValues.has(option.value)) {
          return `Field "${field.key}" has duplicate option value "${option.value}"`;
        }
        seenValues.add(option.value);
      }
    }

    if (field.defaultValue !== undefined) {
      const error = validateFieldValue(
        field,
        field.defaultValue,
        "Default value",
      );
      if (error) {
        return error;
      }
    }
  }
  return null;
}

function validatePeopleFormValues(
  fields: readonly PeopleFormField[],
  values: PeopleFormValues,
): string | null {
  const fieldByKey = new Map(
    fields.map((field) => {
      return [field.key, field] as const;
    }),
  );

  for (const key of Object.keys(values)) {
    if (!fieldByKey.has(key)) {
      return `Unknown form field key "${key}"`;
    }
  }

  for (const field of fields) {
    const value = values[field.key];
    if (field.required && !isNonEmptyValue(value)) {
      return `Field "${field.label}" (${field.key}) is required`;
    }
    if (value !== undefined) {
      const error = validateFieldValue(field, value, "Value");
      if (error) {
        return error;
      }
    }
  }

  return null;
}

function validateEmailStrategyTemplates(
  strategy: string,
  templates: readonly CampaignEmailTemplate[],
): string | null {
  const keys = new Set<string>();
  for (const template of templates) {
    if (keys.has(template.key)) {
      return `Duplicate email template key "${template.key}"`;
    }
    keys.add(template.key);
  }
  if (!keys.has(strategy)) {
    return `Active strategy "${strategy}" must match one of the template keys`;
  }
  return null;
}

function normalizeFollowUpDays(days: readonly number[]): number[] {
  return [...new Set(days)].sort((a, b) => {
    return a - b;
  });
}

function normalizeContactEmail(raw: string | null | undefined): string | null {
  if (!raw) {
    return null;
  }
  const trimmed = raw.trim();
  return trimmed.length > 0 ? trimmed : null;
}

function emailKey(raw: string): string {
  return raw.trim().toLowerCase();
}

function deriveCampaignEmailDeliveryState(input: {
  readonly repliedAt: Date | null;
  readonly skippedAt: Date | null;
  readonly mailDraftId: string | null;
  readonly scheduledAt: Date | null;
  readonly draftStatus: CampaignEmailDraftInfo["status"];
}): CampaignEmailDeliveryState {
  if (input.repliedAt !== null) {
    return "replied";
  }
  if (input.skippedAt !== null) {
    return "skipped";
  }
  if (input.draftStatus === "sent") {
    return "sent";
  }
  if (
    input.draftStatus === "queued" ||
    input.draftStatus === "sending" ||
    (input.mailDraftId === null && input.scheduledAt !== null)
  ) {
    return "queued";
  }
  return "draft";
}

function selectDefaultSenderConnector(
  list: readonly CampaignSenderConnector[],
): CampaignSenderConnector | null {
  if (list.length === 0) {
    return null;
  }
  const sorted = [...list].sort((a, b) => {
    if (a.isDefault !== b.isDefault) {
      return a.isDefault ? -1 : 1;
    }
    if (a.needsReconnect !== b.needsReconnect) {
      return a.needsReconnect ? 1 : -1;
    }
    if (a.connectorSlug !== b.connectorSlug) {
      return a.connectorSlug === "gmail" ? -1 : 1;
    }
    return a.id.localeCompare(b.id);
  });
  return sorted[0] ?? null;
}

function computeCampaignEmailCounts(
  emails: readonly Pick<CampaignEmail, "deliveryState">[],
): CampaignEmailCounts {
  let drafts = 0;
  let queued = 0;
  let sent = 0;
  let replied = 0;
  let skipped = 0;
  for (const item of emails) {
    switch (item.deliveryState) {
      case "draft": {
        drafts += 1;
        break;
      }
      case "queued": {
        queued += 1;
        break;
      }
      case "sent": {
        sent += 1;
        break;
      }
      case "replied": {
        replied += 1;
        break;
      }
      case "skipped": {
        skipped += 1;
        break;
      }
    }
  }
  return {
    all: emails.length,
    drafts,
    queued,
    sent,
    replied,
    skipped,
  };
}

function computeCampaignCounts(
  contacts: readonly Pick<CampaignContact, "status">[],
  emails: readonly Pick<CampaignEmail, "deliveryState">[],
): CampaignCounts {
  let readyContacts = 0;
  let contactedContacts = 0;
  let repliedContacts = 0;
  let meetingContacts = 0;
  for (const contact of contacts) {
    switch (contact.status) {
      case "ready": {
        readyContacts += 1;
        break;
      }
      case "contacted": {
        contactedContacts += 1;
        break;
      }
      case "replied": {
        repliedContacts += 1;
        break;
      }
      case "meeting": {
        meetingContacts += 1;
        break;
      }
      case "on_hold":
      case "paused":
      case "closed": {
        break;
      }
    }
  }
  const emailCounts = computeCampaignEmailCounts(emails);
  return {
    totalContacts: contacts.length,
    readyContacts,
    contactedContacts,
    repliedContacts,
    meetingContacts,
    draftEmails: emailCounts.drafts,
    queuedEmails: emailCounts.queued,
    sentEmails: emailCounts.sent,
    repliedEmails: emailCounts.replied,
  };
}

function matchesEmailTab(
  state: CampaignEmailDeliveryState,
  tab: CampaignEmailTab | undefined,
): boolean {
  if (!tab || tab === "all") {
    return true;
  }
  switch (tab) {
    case "drafts": {
      return state === "draft";
    }
    case "queued": {
      return state === "queued";
    }
    case "sent": {
      return state === "sent";
    }
    case "replied": {
      return state === "replied";
    }
  }
}

// ---------------------------------------------------------------------------
// Row Serializers & DB Helpers
// ---------------------------------------------------------------------------

function cloneFormValue(
  value: string | number | readonly string[],
): PeopleFormValue {
  return Array.isArray(value) ? [...value] : (value as string | number);
}

function serializePeopleFormFields(
  fields: typeof peopleForms.$inferSelect.fields,
): PeopleFormField[] {
  return fields.map((field): PeopleFormField => {
    return {
      key: field.key,
      label: field.label,
      type: field.type,
      ...(field.placeholder !== undefined
        ? { placeholder: field.placeholder }
        : {}),
      ...(field.required !== undefined ? { required: field.required } : {}),
      ...(field.options !== undefined
        ? {
            options: field.options.map((opt) => {
              return {
                value: opt.value,
                label: opt.label,
                ...(opt.description !== undefined
                  ? { description: opt.description }
                  : {}),
              };
            }),
          }
        : {}),
      ...(field.allowCustom !== undefined
        ? { allowCustom: field.allowCustom }
        : {}),
      ...(field.defaultValue !== undefined
        ? { defaultValue: cloneFormValue(field.defaultValue) }
        : {}),
    };
  });
}

function serializePeopleForm(row: typeof peopleForms.$inferSelect): PeopleForm {
  const values: PeopleFormValues | null = row.values
    ? Object.fromEntries(
        Object.entries(row.values).map(([k, v]) => {
          return [k, cloneFormValue(v)];
        }),
      )
    : null;
  return {
    id: row.id,
    chatThreadId: row.chatThreadId,
    title: row.title,
    confirmLabel: row.confirmLabel,
    fields: serializePeopleFormFields(row.fields),
    values,
    isConfirmed: row.isConfirmed,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

function serializeContact(
  row: typeof campaignContacts.$inferSelect,
): CampaignContact {
  return {
    id: row.id,
    campaignId: row.campaignId,
    name: row.name,
    email: row.email,
    status: row.status,
    profile: row.profile.map((field) => {
      return {
        key: field.key,
        label: field.label,
        value: cloneFormValue(field.value),
      };
    }),
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

function serializePersona(
  persona: typeof campaigns.$inferSelect.persona,
): CampaignPersona | null {
  if (!persona) {
    return null;
  }
  return persona.map((field) => {
    return { key: field.key, label: field.label, value: field.value };
  });
}

function toSenderConnector(row: {
  readonly id: string;
  readonly connectorSlug: string | null;
  readonly displayName: string | null;
  readonly externalEmail: string | null;
  readonly isDefault: boolean;
  readonly needsReconnect: boolean;
}): CampaignSenderConnector | null {
  if (row.connectorSlug !== "gmail" && row.connectorSlug !== "outlook-mail") {
    return null;
  }
  return {
    id: row.id,
    connectorSlug: row.connectorSlug,
    displayName: row.displayName,
    externalEmail: row.externalEmail,
    isDefault: row.isDefault,
    needsReconnect: row.needsReconnect,
  };
}

async function loadSenderConnectors(
  db: ReadonlyDb | Db,
  orgId: string,
  userId: string,
): Promise<CampaignSenderConnector[]> {
  const rows = await db
    .select({
      id: connectors.id,
      connectorSlug: connectors.connectorSlug,
      displayName: connectors.displayName,
      externalEmail: connectors.externalEmail,
      isDefault: connectors.isDefault,
      needsReconnect: connectors.needsReconnect,
    })
    .from(connectors)
    .where(
      and(
        eq(connectors.orgId, orgId),
        eq(connectors.userId, userId),
        inArray(connectors.connectorSlug, [...MAIL_CONNECTOR_SLUGS]),
      ),
    )
    .orderBy(desc(connectors.isDefault), asc(connectors.createdAt));

  return rows.flatMap((row) => {
    const parsed = toSenderConnector(row);
    return parsed ? [parsed] : [];
  });
}

async function loadSenderConnectorById(
  db: ReadonlyDb | Db,
  orgId: string,
  userId: string,
  connectorId: string,
): Promise<CampaignSenderConnector | null> {
  const [row] = await db
    .select({
      id: connectors.id,
      connectorSlug: connectors.connectorSlug,
      displayName: connectors.displayName,
      externalEmail: connectors.externalEmail,
      isDefault: connectors.isDefault,
      needsReconnect: connectors.needsReconnect,
    })
    .from(connectors)
    .where(
      and(
        eq(connectors.id, connectorId),
        eq(connectors.orgId, orgId),
        eq(connectors.userId, userId),
        inArray(connectors.connectorSlug, [...MAIL_CONNECTOR_SLUGS]),
      ),
    )
    .limit(1);

  return row ? toSenderConnector(row) : null;
}

async function serializeEmailStrategy(
  db: ReadonlyDb | Db,
  row: typeof campaignEmailStrategies.$inferSelect,
): Promise<CampaignEmailStrategy> {
  const sender = row.senderConnectorId
    ? await loadSenderConnectorById(
        db,
        row.orgId,
        row.userId,
        row.senderConnectorId,
      )
    : null;

  return {
    id: row.id,
    strategy: row.strategy,
    followUpDays: [...row.followUpDays],
    senderConnectorId: row.senderConnectorId,
    sender,
    templates: row.templates.map((template) => {
      return { ...template };
    }),
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

async function assertOwnedThread(
  db: ReadonlyDb | Db,
  orgId: string,
  userId: string,
  threadId: string,
): Promise<boolean> {
  const [row] = await db
    .select({ id: chatThreads.id })
    .from(chatThreads)
    .where(
      and(
        eq(chatThreads.id, threadId),
        eq(chatThreads.orgId, orgId),
        eq(chatThreads.userId, userId),
      ),
    )
    .limit(1);
  return row !== undefined;
}

async function loadOwnedCampaignRow(
  db: ReadonlyDb | Db,
  orgId: string,
  userId: string,
  campaignId: string,
): Promise<typeof campaigns.$inferSelect | null> {
  const [row] = await db
    .select()
    .from(campaigns)
    .where(
      and(
        eq(campaigns.id, campaignId),
        eq(campaigns.orgId, orgId),
        eq(campaigns.userId, userId),
      ),
    )
    .limit(1);
  return row ?? null;
}

async function loadCampaignEmailsWithDrafts(
  db: ReadonlyDb | Db,
  campaignId: string,
  contactId?: string,
): Promise<CampaignEmail[]> {
  const rows = await db
    .select({
      email: campaignEmails,
      contactName: campaignContacts.name,
      contactEmail: campaignContacts.email,
      contactStatus: campaignContacts.status,
      draftId: mailDrafts.id,
      draftProvider: mailDrafts.provider,
      draftStatus: mailDrafts.status,
      draftSubject: mailDrafts.subject,
      draftSenderName: mailDrafts.senderName,
      draftSenderAddress: mailDrafts.senderAddress,
      draftSentAt: mailDrafts.sentAt,
      draftGmailThreadId: mailDrafts.gmailThreadId,
      draftOutlookConversationId: mailDrafts.outlookConversationId,
      draftBounces: mailDrafts.bounces,
    })
    .from(campaignEmails)
    .innerJoin(
      campaignContacts,
      eq(campaignEmails.contactId, campaignContacts.id),
    )
    .leftJoin(mailDrafts, eq(campaignEmails.mailDraftId, mailDrafts.id))
    .where(
      contactId
        ? and(
            eq(campaignEmails.campaignId, campaignId),
            eq(campaignEmails.contactId, contactId),
          )
        : eq(campaignEmails.campaignId, campaignId),
    )
    .orderBy(asc(campaignEmails.createdAt), asc(campaignEmails.sequenceStep));

  return rows.map((row) => {
    const mailDraft: CampaignEmailDraftInfo | null = row.draftId
      ? {
          id: row.draftId,
          provider: row.draftProvider ?? "gmail",
          status: row.draftStatus,
          subject: row.draftSubject,
          senderName: row.draftSenderName,
          senderAddress: row.draftSenderAddress,
          sentAt: row.draftSentAt ? row.draftSentAt.toISOString() : null,
          gmailThreadId: row.draftGmailThreadId,
          outlookConversationId: row.draftOutlookConversationId,
          bounces: row.draftBounces ? [...row.draftBounces] : null,
        }
      : null;

    const deliveryState = deriveCampaignEmailDeliveryState({
      repliedAt: row.email.repliedAt,
      skippedAt: row.email.skippedAt,
      mailDraftId: row.email.mailDraftId,
      scheduledAt: row.email.scheduledAt,
      draftStatus: mailDraft?.status ?? null,
    });

    return {
      id: row.email.id,
      campaignId: row.email.campaignId,
      contactId: row.email.contactId,
      contactName: row.contactName,
      contactEmail: row.contactEmail,
      contactStatus: row.contactStatus,
      mailDraftId: row.email.mailDraftId,
      sequenceStep: row.email.sequenceStep,
      delayDays: row.email.delayDays,
      subject: row.email.subject,
      body: row.email.body,
      scheduledAt: row.email.scheduledAt
        ? row.email.scheduledAt.toISOString()
        : null,
      repliedAt: row.email.repliedAt ? row.email.repliedAt.toISOString() : null,
      skippedAt: row.email.skippedAt ? row.email.skippedAt.toISOString() : null,
      deliveryState,
      mailDraft,
      createdAt: row.email.createdAt.toISOString(),
      updatedAt: row.email.updatedAt.toISOString(),
    };
  });
}

async function loadCampaignDetailByRow(
  db: ReadonlyDb | Db,
  row: typeof campaigns.$inferSelect,
): Promise<CampaignDetail> {
  const [threadRows, contactRows, emails, strategyRows] = await Promise.all([
    db
      .select({ chatThreadId: campaignChatThreads.chatThreadId })
      .from(campaignChatThreads)
      .where(eq(campaignChatThreads.campaignId, row.id))
      .orderBy(desc(campaignChatThreads.createdAt)),
    db
      .select()
      .from(campaignContacts)
      .where(eq(campaignContacts.campaignId, row.id))
      .orderBy(asc(campaignContacts.createdAt)),
    loadCampaignEmailsWithDrafts(db, row.id),
    row.emailStrategyId
      ? db
          .select()
          .from(campaignEmailStrategies)
          .where(eq(campaignEmailStrategies.id, row.emailStrategyId))
          .limit(1)
      : Promise.resolve([]),
  ]);

  const contacts = contactRows.map(serializeContact);
  const strategyRow = strategyRows[0] ?? null;
  const emailStrategy = strategyRow
    ? await serializeEmailStrategy(db, strategyRow)
    : null;

  return {
    id: row.id,
    title: row.title,
    status: row.status,
    persona: serializePersona(row.persona),
    emailStrategyId: row.emailStrategyId,
    threadIds: threadRows.map((item) => {
      return item.chatThreadId;
    }),
    emailStrategy,
    contacts,
    emails,
    counts: computeCampaignCounts(contacts, emails),
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
  };
}

async function assertOwnedMailDrafts(
  db: ReadonlyDb | Db,
  orgId: string,
  userId: string,
  draftIds: readonly string[],
): Promise<boolean> {
  if (draftIds.length === 0) {
    return true;
  }
  const uniqueIds = [...new Set(draftIds)];
  const rows = await db
    .select({ id: mailDrafts.id })
    .from(mailDrafts)
    .leftJoin(chatThreads, eq(mailDrafts.chatThreadId, chatThreads.id))
    .leftJoin(connectors, eq(mailDrafts.connectorId, connectors.id))
    .where(
      and(
        inArray(mailDrafts.id, uniqueIds),
        or(
          and(eq(chatThreads.orgId, orgId), eq(chatThreads.userId, userId)),
          and(eq(connectors.orgId, orgId), eq(connectors.userId, userId)),
        ),
      ),
    );
  return rows.length === uniqueIds.length;
}

// ---------------------------------------------------------------------------
// People Forms Services
// ---------------------------------------------------------------------------

export const createPeopleForm$ = command(
  async (
    { set },
    args: CreatePeopleFormInput & {
      readonly orgId: string;
      readonly userId: string;
    },
  ): Promise<CampaignMutationResult<PeopleForm>> => {
    const fieldError = validatePeopleFormFields(args.fields);
    if (fieldError) {
      return { kind: "bad_request", message: fieldError };
    }

    const db = set(writeDb$);
    const ownsThread = await assertOwnedThread(
      db,
      args.orgId,
      args.userId,
      args.threadId,
    );
    if (!ownsThread) {
      return { kind: "not_found", message: "Chat thread not found" };
    }

    const now = nowDate();
    const [inserted] = await db
      .insert(peopleForms)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        chatThreadId: args.threadId,
        title: args.title,
        confirmLabel: args.confirmLabel ?? null,
        fields: args.fields,
        values: null,
        isConfirmed: false,
        createdAt: now,
        updatedAt: now,
      })
      .returning();

    if (!inserted) {
      return { kind: "bad_request", message: "Failed to create form" };
    }
    return { kind: "ok", data: serializePeopleForm(inserted) };
  },
);

export const getPeopleForm$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly formId: string;
    },
  ): Promise<CampaignMutationResult<PeopleForm>> => {
    const db = get(db$);
    const [row] = await db
      .select()
      .from(peopleForms)
      .where(
        and(
          eq(peopleForms.id, args.formId),
          eq(peopleForms.orgId, args.orgId),
          eq(peopleForms.userId, args.userId),
        ),
      )
      .limit(1);

    if (!row) {
      return { kind: "not_found", message: "People form not found" };
    }
    return { kind: "ok", data: serializePeopleForm(row) };
  },
);

export const confirmPeopleForm$ = command(
  async (
    { set },
    args: ConfirmPeopleFormInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly formId: string;
    },
  ): Promise<CampaignMutationResult<PeopleForm>> => {
    const db = set(writeDb$);
    const [existing] = await db
      .select()
      .from(peopleForms)
      .where(
        and(
          eq(peopleForms.id, args.formId),
          eq(peopleForms.orgId, args.orgId),
          eq(peopleForms.userId, args.userId),
        ),
      )
      .limit(1);

    if (!existing) {
      return { kind: "not_found", message: "People form not found" };
    }
    if (existing.isConfirmed) {
      return { kind: "conflict", message: "People form is already confirmed" };
    }

    const valueError = validatePeopleFormValues(
      serializePeopleFormFields(existing.fields),
      args.values,
    );
    if (valueError) {
      return { kind: "bad_request", message: valueError };
    }

    const [updated] = await db
      .update(peopleForms)
      .set({
        values: args.values,
        isConfirmed: true,
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(peopleForms.id, args.formId),
          eq(peopleForms.isConfirmed, false),
        ),
      )
      .returning();

    if (!updated) {
      return { kind: "conflict", message: "People form is already confirmed" };
    }
    return { kind: "ok", data: serializePeopleForm(updated) };
  },
);

// ---------------------------------------------------------------------------
// Sender Connectors & Email Strategies Services
// ---------------------------------------------------------------------------

export const listCampaignSenderConnectors$ = command(
  async (
    { get },
    args: { readonly orgId: string; readonly userId: string },
  ): Promise<ListCampaignSenderConnectorsResponse> => {
    const db = get(db$);
    const list = await loadSenderConnectors(db, args.orgId, args.userId);
    const preferred = selectDefaultSenderConnector(list);
    return {
      connectors: list,
      defaultConnectorId: preferred?.id ?? null,
    };
  },
);

export const createCampaignEmailStrategy$ = command(
  async (
    { set },
    args: CreateCampaignEmailStrategyInput & {
      readonly orgId: string;
      readonly userId: string;
    },
  ): Promise<CampaignMutationResult<CampaignEmailStrategy>> => {
    const templateError = validateEmailStrategyTemplates(
      args.strategy,
      args.templates,
    );
    if (templateError) {
      return { kind: "bad_request", message: templateError };
    }

    const db = set(writeDb$);

    let senderConnectorId: string | null = null;
    if (args.senderConnectorId !== undefined) {
      if (args.senderConnectorId !== null) {
        const sender = await loadSenderConnectorById(
          db,
          args.orgId,
          args.userId,
          args.senderConnectorId,
        );
        if (!sender) {
          return {
            kind: "not_found",
            message: "Sender mail connector not found",
          };
        }
        senderConnectorId = sender.id;
      }
    } else {
      const available = await loadSenderConnectors(db, args.orgId, args.userId);
      senderConnectorId = selectDefaultSenderConnector(available)?.id ?? null;
    }

    if (args.campaignId) {
      const ownedCampaign = await loadOwnedCampaignRow(
        db,
        args.orgId,
        args.userId,
        args.campaignId,
      );
      if (!ownedCampaign) {
        return { kind: "not_found", message: "Campaign not found" };
      }
    }

    const followUpDays = normalizeFollowUpDays(args.followUpDays ?? []);
    const now = nowDate();

    const [created] = await db
      .insert(campaignEmailStrategies)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        strategy: args.strategy,
        followUpDays,
        senderConnectorId,
        templates: args.templates,
        createdAt: now,
        updatedAt: now,
      })
      .returning();

    if (!created) {
      return {
        kind: "bad_request",
        message: "Failed to create email strategy",
      };
    }

    if (args.campaignId) {
      await db
        .update(campaigns)
        .set({ emailStrategyId: created.id, updatedAt: now })
        .where(eq(campaigns.id, args.campaignId));
    }

    return {
      kind: "ok",
      data: await serializeEmailStrategy(db, created),
    };
  },
);

export const getCampaignEmailStrategy$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly strategyId: string;
    },
  ): Promise<CampaignMutationResult<CampaignEmailStrategy>> => {
    const db = get(db$);
    const [row] = await db
      .select()
      .from(campaignEmailStrategies)
      .where(
        and(
          eq(campaignEmailStrategies.id, args.strategyId),
          eq(campaignEmailStrategies.orgId, args.orgId),
          eq(campaignEmailStrategies.userId, args.userId),
        ),
      )
      .limit(1);

    if (!row) {
      return { kind: "not_found", message: "Email strategy not found" };
    }
    return { kind: "ok", data: await serializeEmailStrategy(db, row) };
  },
);

export const updateCampaignEmailStrategy$ = command(
  async (
    { set },
    args: UpdateCampaignEmailStrategyInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly strategyId: string;
    },
  ): Promise<CampaignMutationResult<CampaignEmailStrategy>> => {
    const db = set(writeDb$);
    const [existing] = await db
      .select()
      .from(campaignEmailStrategies)
      .where(
        and(
          eq(campaignEmailStrategies.id, args.strategyId),
          eq(campaignEmailStrategies.orgId, args.orgId),
          eq(campaignEmailStrategies.userId, args.userId),
        ),
      )
      .limit(1);

    if (!existing) {
      return { kind: "not_found", message: "Email strategy not found" };
    }

    const nextStrategy = args.strategy ?? existing.strategy;
    const nextTemplates = args.templates ?? existing.templates;
    const templateError = validateEmailStrategyTemplates(
      nextStrategy,
      nextTemplates,
    );
    if (templateError) {
      return { kind: "bad_request", message: templateError };
    }

    let nextSenderConnectorId = existing.senderConnectorId;
    if (args.senderConnectorId !== undefined) {
      if (args.senderConnectorId === null) {
        nextSenderConnectorId = null;
      } else {
        const sender = await loadSenderConnectorById(
          db,
          args.orgId,
          args.userId,
          args.senderConnectorId,
        );
        if (!sender) {
          return {
            kind: "not_found",
            message: "Sender mail connector not found",
          };
        }
        nextSenderConnectorId = sender.id;
      }
    }

    const [updated] = await db
      .update(campaignEmailStrategies)
      .set({
        strategy: nextStrategy,
        followUpDays:
          args.followUpDays !== undefined
            ? normalizeFollowUpDays(args.followUpDays)
            : existing.followUpDays,
        senderConnectorId: nextSenderConnectorId,
        templates: nextTemplates,
        updatedAt: nowDate(),
      })
      .where(eq(campaignEmailStrategies.id, args.strategyId))
      .returning();

    if (!updated) {
      return { kind: "not_found", message: "Email strategy not found" };
    }

    return { kind: "ok", data: await serializeEmailStrategy(db, updated) };
  },
);

// ---------------------------------------------------------------------------
// Campaigns Services
// ---------------------------------------------------------------------------

export const listCampaigns$ = command(
  async (
    { get },
    args: ListCampaignsQuery & {
      readonly orgId: string;
      readonly userId: string;
    },
  ): Promise<CampaignMutationResult<CampaignSummary[]>> => {
    const db = get(db$);
    const limit = args.limit ?? 50;

    let campaignRows: (typeof campaigns.$inferSelect)[];
    if (args.threadId) {
      const ownsThread = await assertOwnedThread(
        db,
        args.orgId,
        args.userId,
        args.threadId,
      );
      if (!ownsThread) {
        return { kind: "not_found", message: "Chat thread not found" };
      }

      const conditions = [
        eq(campaignChatThreads.chatThreadId, args.threadId),
        eq(campaigns.orgId, args.orgId),
        eq(campaigns.userId, args.userId),
      ];
      if (args.status) {
        conditions.push(eq(campaigns.status, args.status));
      }

      const joined = await db
        .select({ campaign: campaigns })
        .from(campaignChatThreads)
        .innerJoin(campaigns, eq(campaignChatThreads.campaignId, campaigns.id))
        .where(and(...conditions))
        .orderBy(desc(campaigns.updatedAt))
        .limit(limit);

      campaignRows = joined.map((item) => {
        return item.campaign;
      });
    } else {
      const conditions = [
        eq(campaigns.orgId, args.orgId),
        eq(campaigns.userId, args.userId),
      ];
      if (args.status) {
        conditions.push(eq(campaigns.status, args.status));
      }

      campaignRows = await db
        .select()
        .from(campaigns)
        .where(and(...conditions))
        .orderBy(desc(campaigns.updatedAt))
        .limit(limit);
    }

    if (campaignRows.length === 0) {
      return { kind: "ok", data: [] };
    }

    const campaignIds = campaignRows.map((row) => {
      return row.id;
    });

    const [contactRows, emailRows] = await Promise.all([
      db
        .select({
          campaignId: campaignContacts.campaignId,
          status: campaignContacts.status,
        })
        .from(campaignContacts)
        .where(inArray(campaignContacts.campaignId, campaignIds)),
      db
        .select({
          campaignId: campaignEmails.campaignId,
          repliedAt: campaignEmails.repliedAt,
          skippedAt: campaignEmails.skippedAt,
          mailDraftId: campaignEmails.mailDraftId,
          scheduledAt: campaignEmails.scheduledAt,
          draftStatus: mailDrafts.status,
        })
        .from(campaignEmails)
        .leftJoin(mailDrafts, eq(campaignEmails.mailDraftId, mailDrafts.id))
        .where(inArray(campaignEmails.campaignId, campaignIds)),
    ]);

    const contactsByCampaign = new Map<
      string,
      Pick<CampaignContact, "status">[]
    >();
    for (const row of contactRows) {
      const bucket = contactsByCampaign.get(row.campaignId) ?? [];
      bucket.push({ status: row.status });
      contactsByCampaign.set(row.campaignId, bucket);
    }

    const emailsByCampaign = new Map<
      string,
      Pick<CampaignEmail, "deliveryState">[]
    >();
    for (const row of emailRows) {
      const bucket = emailsByCampaign.get(row.campaignId) ?? [];
      bucket.push({
        deliveryState: deriveCampaignEmailDeliveryState({
          repliedAt: row.repliedAt,
          skippedAt: row.skippedAt,
          mailDraftId: row.mailDraftId,
          scheduledAt: row.scheduledAt,
          draftStatus: row.draftStatus,
        }),
      });
      emailsByCampaign.set(row.campaignId, bucket);
    }

    const origin = env("APP_URL");
    return {
      kind: "ok",
      data: campaignRows.map((row) => {
        return {
          id: row.id,
          title: row.title,
          status: row.status,
          persona: serializePersona(row.persona),
          emailStrategyId: row.emailStrategyId,
          campaignUrl: campaignRefUrl(origin, row.id).href,
          counts: computeCampaignCounts(
            contactsByCampaign.get(row.id) ?? [],
            emailsByCampaign.get(row.id) ?? [],
          ),
          createdAt: row.createdAt.toISOString(),
          updatedAt: row.updatedAt.toISOString(),
        };
      }),
    };
  },
);

export const createCampaign$ = command(
  async (
    { set },
    args: CreateCampaignInput & {
      readonly orgId: string;
      readonly userId: string;
    },
  ): Promise<CampaignMutationResult<CampaignDetail>> => {
    const db = set(writeDb$);

    if (args.threadId) {
      const ownsThread = await assertOwnedThread(
        db,
        args.orgId,
        args.userId,
        args.threadId,
      );
      if (!ownsThread) {
        return { kind: "not_found", message: "Chat thread not found" };
      }
    }

    if (args.emailStrategyId) {
      const [strategy] = await db
        .select({ id: campaignEmailStrategies.id })
        .from(campaignEmailStrategies)
        .where(
          and(
            eq(campaignEmailStrategies.id, args.emailStrategyId),
            eq(campaignEmailStrategies.orgId, args.orgId),
            eq(campaignEmailStrategies.userId, args.userId),
          ),
        )
        .limit(1);
      if (!strategy) {
        return { kind: "not_found", message: "Email strategy not found" };
      }
    }

    const now = nowDate();
    const [created] = await db
      .insert(campaigns)
      .values({
        orgId: args.orgId,
        userId: args.userId,
        title: args.title,
        status: args.status ?? "sourcing",
        persona: args.persona ?? null,
        emailStrategyId: args.emailStrategyId ?? null,
        createdAt: now,
        updatedAt: now,
      })
      .returning();

    if (!created) {
      return { kind: "bad_request", message: "Failed to create campaign" };
    }

    if (args.threadId) {
      await db
        .insert(campaignChatThreads)
        .values({
          campaignId: created.id,
          chatThreadId: args.threadId,
          createdAt: now,
        })
        .onConflictDoNothing();
    }

    return { kind: "ok", data: await loadCampaignDetailByRow(db, created) };
  },
);

export const getCampaign$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
  ): Promise<CampaignMutationResult<CampaignDetail>> => {
    const db = get(db$);
    const row = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!row) {
      return { kind: "not_found", message: "Campaign not found" };
    }
    return { kind: "ok", data: await loadCampaignDetailByRow(db, row) };
  },
);

export const updateCampaign$ = command(
  async (
    { set },
    args: UpdateCampaignInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
  ): Promise<CampaignMutationResult<CampaignDetail>> => {
    const db = set(writeDb$);
    const existing = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!existing) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    if (args.status !== undefined) {
      const transitionError = validateCampaignStatusTransition(
        existing.status,
        args.status,
      );
      if (transitionError) {
        return { kind: "conflict", message: transitionError };
      }
    }

    if (args.emailStrategyId !== undefined && args.emailStrategyId !== null) {
      const [strategy] = await db
        .select({ id: campaignEmailStrategies.id })
        .from(campaignEmailStrategies)
        .where(
          and(
            eq(campaignEmailStrategies.id, args.emailStrategyId),
            eq(campaignEmailStrategies.orgId, args.orgId),
            eq(campaignEmailStrategies.userId, args.userId),
          ),
        )
        .limit(1);
      if (!strategy) {
        return { kind: "not_found", message: "Email strategy not found" };
      }
    }

    const [updated] = await db
      .update(campaigns)
      .set({
        title: args.title ?? existing.title,
        status: args.status ?? existing.status,
        persona: args.persona !== undefined ? args.persona : existing.persona,
        emailStrategyId:
          args.emailStrategyId !== undefined
            ? args.emailStrategyId
            : existing.emailStrategyId,
        updatedAt: nowDate(),
      })
      .where(eq(campaigns.id, args.campaignId))
      .returning();

    if (!updated) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    return { kind: "ok", data: await loadCampaignDetailByRow(db, updated) };
  },
);

export const deleteCampaign$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
  ): Promise<CampaignMutationResult<null>> => {
    const db = set(writeDb$);
    const deleted = await db
      .delete(campaigns)
      .where(
        and(
          eq(campaigns.id, args.campaignId),
          eq(campaigns.orgId, args.orgId),
          eq(campaigns.userId, args.userId),
        ),
      )
      .returning({ id: campaigns.id });

    if (deleted.length === 0) {
      return { kind: "not_found", message: "Campaign not found" };
    }
    return { kind: "ok", data: null };
  },
);

export const linkCampaignThread$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
      readonly threadId: string;
    },
  ): Promise<
    CampaignMutationResult<{
      readonly campaignId: string;
      readonly threadId: string;
      readonly linked: true;
    }>
  > => {
    const db = set(writeDb$);
    const [ownedCampaign, ownsThread] = await Promise.all([
      loadOwnedCampaignRow(db, args.orgId, args.userId, args.campaignId),
      assertOwnedThread(db, args.orgId, args.userId, args.threadId),
    ]);

    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }
    if (!ownsThread) {
      return { kind: "not_found", message: "Chat thread not found" };
    }

    const now = nowDate();
    await db
      .insert(campaignChatThreads)
      .values({
        campaignId: args.campaignId,
        chatThreadId: args.threadId,
        createdAt: now,
      })
      .onConflictDoNothing();

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));

    return {
      kind: "ok",
      data: {
        campaignId: args.campaignId,
        threadId: args.threadId,
        linked: true,
      },
    };
  },
);

async function mergeCampaignContactsAndThreads(
  db: Db,
  params: {
    readonly sourceId: string;
    readonly targetId: string;
    readonly contactIds?: readonly string[];
    readonly now: Date;
  },
): Promise<{
  readonly mergedCount: number;
  readonly skippedDuplicateCount: number;
}> {
  const { sourceId, targetId, contactIds, now } = params;
  const sourceContacts = await db
    .select()
    .from(campaignContacts)
    .where(
      contactIds
        ? and(
            eq(campaignContacts.campaignId, sourceId),
            inArray(campaignContacts.id, [...contactIds]),
          )
        : eq(campaignContacts.campaignId, sourceId),
    )
    .orderBy(asc(campaignContacts.createdAt));

  const existingTargetEmails = await db
    .select({ email: campaignContacts.email })
    .from(campaignContacts)
    .where(eq(campaignContacts.campaignId, targetId));

  const seenEmails = new Set<string>();
  for (const row of existingTargetEmails) {
    if (row.email) {
      seenEmails.add(emailKey(row.email));
    }
  }

  let mergedCount = 0;
  let skippedDuplicateCount = 0;

  const toInsert: (typeof campaignContacts.$inferInsert)[] = [];
  for (const contact of sourceContacts) {
    if (contact.email) {
      const key = emailKey(contact.email);
      if (seenEmails.has(key)) {
        skippedDuplicateCount += 1;
        continue;
      }
      seenEmails.add(key);
    }
    toInsert.push({
      campaignId: targetId,
      name: contact.name,
      email: contact.email,
      status: contact.status,
      profile: contact.profile,
      createdAt: now,
      updatedAt: now,
    });
  }

  if (toInsert.length > 0) {
    const inserted = await db
      .insert(campaignContacts)
      .values(toInsert)
      .onConflictDoNothing()
      .returning({ id: campaignContacts.id });
    mergedCount = inserted.length;
    skippedDuplicateCount += toInsert.length - inserted.length;
  }

  const sourceThreads = await db
    .select({ chatThreadId: campaignChatThreads.chatThreadId })
    .from(campaignChatThreads)
    .where(eq(campaignChatThreads.campaignId, sourceId));

  if (sourceThreads.length > 0) {
    await db
      .insert(campaignChatThreads)
      .values(
        sourceThreads.map((item) => {
          return {
            campaignId: targetId,
            chatThreadId: item.chatThreadId,
            createdAt: now,
          };
        }),
      )
      .onConflictDoNothing();
  }

  return { mergedCount, skippedDuplicateCount };
}

export const mergeCampaign$ = command(
  async (
    { set },
    args: MergeCampaignInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly sourceCampaignId: string;
    },
  ): Promise<
    CampaignMutationResult<{
      readonly targetCampaignId: string;
      readonly mergedCount: number;
      readonly skippedDuplicateCount: number;
      readonly sourceDeleted: boolean;
      readonly campaign: CampaignDetail;
    }>
  > => {
    if (args.sourceCampaignId === args.targetCampaignId) {
      return {
        kind: "bad_request",
        message: "Source and target campaigns must be different",
      };
    }

    const db = set(writeDb$);
    const [source, target] = await Promise.all([
      loadOwnedCampaignRow(db, args.orgId, args.userId, args.sourceCampaignId),
      loadOwnedCampaignRow(db, args.orgId, args.userId, args.targetCampaignId),
    ]);

    if (!source) {
      return { kind: "not_found", message: "Source campaign not found" };
    }
    if (!target) {
      return { kind: "not_found", message: "Target campaign not found" };
    }

    const shouldDeleteSource =
      args.deleteSource ??
      (source.status === "sourcing" && args.contactIds === undefined);

    const now = nowDate();
    const { mergedCount, skippedDuplicateCount } =
      await mergeCampaignContactsAndThreads(db, {
        sourceId: source.id,
        targetId: target.id,
        contactIds: args.contactIds,
        now,
      });

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, target.id));

    let sourceDeleted = false;
    if (shouldDeleteSource) {
      await db.delete(campaigns).where(eq(campaigns.id, source.id));
      sourceDeleted = true;
    }

    const refreshedTarget = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      target.id,
    );
    if (!refreshedTarget) {
      return { kind: "not_found", message: "Target campaign not found" };
    }

    return {
      kind: "ok",
      data: {
        targetCampaignId: target.id,
        mergedCount,
        skippedDuplicateCount,
        sourceDeleted,
        campaign: await loadCampaignDetailByRow(db, refreshedTarget),
      },
    };
  },
);

// ---------------------------------------------------------------------------
// Campaign Contacts Services
// ---------------------------------------------------------------------------

async function upsertSingleCampaignContact(
  db: Db,
  params: {
    readonly campaignId: string;
    readonly item: AddCampaignContactsInput["contacts"][number];
    readonly onConflict: "skip" | "update";
    readonly now: Date;
    readonly batchSeenEmails: Set<string>;
    readonly existingByEmail: Map<string, typeof campaignContacts.$inferSelect>;
  },
): Promise<"added" | "updated" | "skipped"> {
  const {
    campaignId,
    item,
    onConflict,
    now,
    batchSeenEmails,
    existingByEmail,
  } = params;
  const normalizedEmail = normalizeContactEmail(item.email);
  const key = normalizedEmail ? emailKey(normalizedEmail) : null;

  if (key && batchSeenEmails.has(key)) {
    return "skipped";
  }
  if (key) {
    batchSeenEmails.add(key);
  }

  const existingMatch = key ? existingByEmail.get(key) : undefined;
  if (existingMatch) {
    if (onConflict !== "update") {
      return "skipped";
    }
    const [updated] = await db
      .update(campaignContacts)
      .set({
        name: item.name,
        email: normalizedEmail,
        status: item.status ?? existingMatch.status,
        profile: item.profile ?? existingMatch.profile,
        updatedAt: now,
      })
      .where(eq(campaignContacts.id, existingMatch.id))
      .returning();
    if (updated && key) {
      existingByEmail.set(key, updated);
    }
    return "updated";
  }

  const [inserted] = await db
    .insert(campaignContacts)
    .values({
      campaignId,
      name: item.name,
      email: normalizedEmail,
      status: item.status ?? "ready",
      profile: item.profile ?? [],
      createdAt: now,
      updatedAt: now,
    })
    .onConflictDoNothing()
    .returning();

  if (!inserted) {
    return "skipped";
  }
  if (key) {
    existingByEmail.set(key, inserted);
  }
  return "added";
}

export const addCampaignContacts$ = command(
  async (
    { set },
    args: AddCampaignContactsInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
  ): Promise<CampaignMutationResult<AddCampaignContactsResponse>> => {
    const db = set(writeDb$);
    const ownedCampaign = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const onConflict = args.onEmailConflict ?? "skip";
    const now = nowDate();

    const existingRows = await db
      .select()
      .from(campaignContacts)
      .where(eq(campaignContacts.campaignId, args.campaignId));

    const existingByEmail = new Map<
      string,
      typeof campaignContacts.$inferSelect
    >();
    for (const row of existingRows) {
      if (row.email) {
        existingByEmail.set(emailKey(row.email), row);
      }
    }

    let addedCount = 0;
    let updatedCount = 0;
    let skippedDuplicateCount = 0;
    const batchSeenEmails = new Set<string>();

    for (const item of args.contacts) {
      const result = await upsertSingleCampaignContact(db, {
        campaignId: args.campaignId,
        item,
        onConflict,
        now,
        batchSeenEmails,
        existingByEmail,
      });
      if (result === "added") {
        addedCount += 1;
      } else if (result === "updated") {
        updatedCount += 1;
      } else {
        skippedDuplicateCount += 1;
      }
    }

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));

    const allContacts = await db
      .select()
      .from(campaignContacts)
      .where(eq(campaignContacts.campaignId, args.campaignId))
      .orderBy(asc(campaignContacts.createdAt));

    return {
      kind: "ok",
      data: {
        campaignId: args.campaignId,
        addedCount,
        updatedCount,
        skippedDuplicateCount,
        contacts: allContacts.map(serializeContact),
      },
    };
  },
);

export const updateCampaignContact$ = command(
  async (
    { set },
    args: UpdateCampaignContactInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
      readonly contactId: string;
    },
  ): Promise<CampaignMutationResult<CampaignContact>> => {
    const db = set(writeDb$);
    const ownedCampaign = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const [existing] = await db
      .select()
      .from(campaignContacts)
      .where(
        and(
          eq(campaignContacts.id, args.contactId),
          eq(campaignContacts.campaignId, args.campaignId),
        ),
      )
      .limit(1);

    if (!existing) {
      return { kind: "not_found", message: "Campaign contact not found" };
    }

    const nextEmail =
      args.email !== undefined
        ? normalizeContactEmail(args.email)
        : existing.email;

    if (
      nextEmail &&
      nextEmail.toLowerCase() !== existing.email?.toLowerCase()
    ) {
      const peers = await db
        .select({ id: campaignContacts.id, email: campaignContacts.email })
        .from(campaignContacts)
        .where(eq(campaignContacts.campaignId, args.campaignId));

      const targetKey = emailKey(nextEmail);
      const conflictPeer = peers.find((peer) => {
        return (
          peer.id !== existing.id &&
          peer.email !== null &&
          emailKey(peer.email) === targetKey
        );
      });
      if (conflictPeer) {
        return {
          kind: "conflict",
          message: `Another contact in this campaign already uses email "${nextEmail}"`,
        };
      }
    }

    const now = nowDate();
    const [updated] = await db
      .update(campaignContacts)
      .set({
        name: args.name ?? existing.name,
        email: nextEmail,
        status: args.status ?? existing.status,
        profile: args.profile ?? existing.profile,
        updatedAt: now,
      })
      .where(eq(campaignContacts.id, args.contactId))
      .returning();

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));

    if (!updated) {
      return { kind: "not_found", message: "Campaign contact not found" };
    }

    return { kind: "ok", data: serializeContact(updated) };
  },
);

export const deleteCampaignContact$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
      readonly contactId: string;
    },
  ): Promise<CampaignMutationResult<null>> => {
    const db = set(writeDb$);
    const ownedCampaign = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const deleted = await db
      .delete(campaignContacts)
      .where(
        and(
          eq(campaignContacts.id, args.contactId),
          eq(campaignContacts.campaignId, args.campaignId),
        ),
      )
      .returning({ id: campaignContacts.id });

    if (deleted.length === 0) {
      return { kind: "not_found", message: "Campaign contact not found" };
    }

    await db
      .update(campaigns)
      .set({ updatedAt: nowDate() })
      .where(eq(campaigns.id, args.campaignId));

    return { kind: "ok", data: null };
  },
);

// ---------------------------------------------------------------------------
// Campaign Emails Services
// ---------------------------------------------------------------------------

export const listCampaignEmails$ = command(
  async (
    { get },
    args: ListCampaignEmailsQuery & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
  ): Promise<CampaignMutationResult<ListCampaignEmailsResponse>> => {
    const db = get(db$);
    const ownedCampaign = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const allEmails = await loadCampaignEmailsWithDrafts(
      db,
      args.campaignId,
      args.contactId,
    );
    const counts = computeCampaignEmailCounts(allEmails);
    const filtered = allEmails.filter((item) => {
      return matchesEmailTab(item.deliveryState, args.tab);
    });

    return {
      kind: "ok",
      data: {
        campaignId: args.campaignId,
        emails: filtered,
        counts,
      },
    };
  },
);

export const upsertCampaignEmails$ = command(
  async (
    { set },
    args: UpsertCampaignEmailsInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
  ): Promise<CampaignMutationResult<ListCampaignEmailsResponse>> => {
    const db = set(writeDb$);
    const ownedCampaign = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const contactIds = [
      ...new Set(
        args.emails.map((item) => {
          return item.contactId;
        }),
      ),
    ];
    const ownedContacts = await db
      .select({ id: campaignContacts.id })
      .from(campaignContacts)
      .where(
        and(
          eq(campaignContacts.campaignId, args.campaignId),
          inArray(campaignContacts.id, contactIds),
        ),
      );

    if (ownedContacts.length !== contactIds.length) {
      return {
        kind: "not_found",
        message: "One or more campaign contacts were not found",
      };
    }

    const draftIds = args.emails.flatMap((item) => {
      return item.mailDraftId ? [item.mailDraftId] : [];
    });
    const draftsValid = await assertOwnedMailDrafts(
      db,
      args.orgId,
      args.userId,
      draftIds,
    );
    if (!draftsValid) {
      return {
        kind: "not_found",
        message: "One or more mail drafts were not found",
      };
    }

    const now = nowDate();
    for (const item of args.emails) {
      const scheduledDate =
        item.scheduledAt !== undefined
          ? item.scheduledAt === null
            ? null
            : new Date(item.scheduledAt)
          : undefined;

      const [existing] = await db
        .select()
        .from(campaignEmails)
        .where(
          and(
            eq(campaignEmails.campaignId, args.campaignId),
            eq(campaignEmails.contactId, item.contactId),
            eq(campaignEmails.sequenceStep, item.sequenceStep),
          ),
        )
        .limit(1);

      if (existing) {
        await db
          .update(campaignEmails)
          .set({
            delayDays: item.delayDays ?? existing.delayDays,
            mailDraftId:
              item.mailDraftId !== undefined
                ? item.mailDraftId
                : existing.mailDraftId,
            subject:
              item.subject !== undefined ? item.subject : existing.subject,
            body: item.body !== undefined ? item.body : existing.body,
            scheduledAt:
              scheduledDate !== undefined
                ? scheduledDate
                : existing.scheduledAt,
            updatedAt: now,
          })
          .where(eq(campaignEmails.id, existing.id));
      } else {
        await db.insert(campaignEmails).values({
          campaignId: args.campaignId,
          contactId: item.contactId,
          sequenceStep: item.sequenceStep,
          delayDays: item.delayDays ?? 0,
          mailDraftId: item.mailDraftId ?? null,
          subject: item.subject ?? null,
          body: item.body ?? null,
          scheduledAt: scheduledDate ?? null,
          createdAt: now,
          updatedAt: now,
        });
      }
    }

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));

    const emails = await loadCampaignEmailsWithDrafts(db, args.campaignId);
    return {
      kind: "ok",
      data: {
        campaignId: args.campaignId,
        emails,
        counts: computeCampaignEmailCounts(emails),
      },
    };
  },
);

export const updateCampaignEmail$ = command(
  async (
    { set },
    args: UpdateCampaignEmailInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
      readonly emailId: string;
    },
  ): Promise<CampaignMutationResult<CampaignEmail>> => {
    const db = set(writeDb$);
    const ownedCampaign = await loadOwnedCampaignRow(
      db,
      args.orgId,
      args.userId,
      args.campaignId,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const [existing] = await db
      .select()
      .from(campaignEmails)
      .where(
        and(
          eq(campaignEmails.id, args.emailId),
          eq(campaignEmails.campaignId, args.campaignId),
        ),
      )
      .limit(1);

    if (!existing) {
      return { kind: "not_found", message: "Campaign email not found" };
    }

    if (args.mailDraftId !== undefined && args.mailDraftId !== null) {
      const valid = await assertOwnedMailDrafts(db, args.orgId, args.userId, [
        args.mailDraftId,
      ]);
      if (!valid) {
        return { kind: "not_found", message: "Mail draft not found" };
      }
    }

    const now = nowDate();
    await db
      .update(campaignEmails)
      .set({
        delayDays: args.delayDays ?? existing.delayDays,
        mailDraftId:
          args.mailDraftId !== undefined
            ? args.mailDraftId
            : existing.mailDraftId,
        subject: args.subject !== undefined ? args.subject : existing.subject,
        body: args.body !== undefined ? args.body : existing.body,
        scheduledAt:
          args.scheduledAt !== undefined
            ? args.scheduledAt === null
              ? null
              : new Date(args.scheduledAt)
            : existing.scheduledAt,
        skippedAt:
          args.skippedAt !== undefined
            ? args.skippedAt === null
              ? null
              : new Date(args.skippedAt)
            : existing.skippedAt,
        updatedAt: now,
      })
      .where(eq(campaignEmails.id, args.emailId));

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));

    const emails = await loadCampaignEmailsWithDrafts(
      db,
      args.campaignId,
      existing.contactId,
    );
    const updated = emails.find((item) => {
      return item.id === args.emailId;
    });
    if (!updated) {
      return { kind: "not_found", message: "Campaign email not found" };
    }
    return { kind: "ok", data: updated };
  },
);
