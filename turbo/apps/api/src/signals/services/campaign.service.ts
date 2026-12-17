import { randomUUID } from "node:crypto";
import { command, computed } from "ccstate";
import { object, uuid } from "zod";
import {
  campaignContract,
  type AddCampaignContactsInput,
  type AddCampaignContactsResponse,
  type CampaignContact,
  type CampaignCounts,
  type CampaignDetail,
  type CampaignEmail,
  type CampaignEmailCounts,
  type CampaignEmailDeliveryState,
  type CampaignEmailDraftInfo,
  type CampaignEmailStrategy,
  type CampaignEmailTab,
  type CampaignEmailTemplate,
  type CampaignPersona,
  type CampaignSenderConnector,
  type CampaignStatus,
  type CampaignSummary,
  type ConfirmPeopleFormInput,
  type CreateCampaignEmailStrategyInput,
  type CreateCampaignInput,
  type CreatePeopleFormInput,
  type ListCampaignEmailsQuery,
  type ListCampaignEmailsResponse,
  type ListCampaignSenderConnectorsResponse,
  type ListCampaignsQuery,
  type PeopleForm,
  type PeopleFormField,
  type PeopleFormValue,
  type PeopleFormValues,
  type UpdateCampaignContactInput,
  type UpdateCampaignEmailInput,
  type UpdateCampaignEmailStrategyInput,
  type UpdateCampaignInput,
  type UpsertCampaignEmailsInput,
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
import { and, asc, desc, eq, inArray, sql } from "drizzle-orm";

import { env } from "../../lib/env";
import { nowDate, timestampWithoutTimeZone } from "../../lib/time";
import { parseRawRows } from "../../lib/db-raw-rows";
import { isUniqueViolation } from "../../lib/pg-errors";
import { organizationAuthContext$ } from "../auth/auth-context";
import { pathParamsOf } from "../context/request";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { resolveBuiltinConnectorCredentialAccess } from "./builtin-connector-credential-access.service";
import { createConnectorRuntimeAuthSelection } from "./connector-catalog-slug-source.service";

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

const mailCatalog$ = createConnectorRuntimeAuthSelection({
  connectorSlugs: MAIL_CONNECTOR_SLUGS,
});
const senderConnectors$ = computed(
  async (get): Promise<CampaignSenderConnector[]> => {
    const { orgId, userId } = get(organizationAuthContext$);
    const db = get(db$);
    const rows = await db
      .select({
        id: connectors.id,
        authMethod: connectors.authMethod,
        storageVersion: connectors.storageVersion,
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

    if (rows.length === 0) {
      return [];
    }
    const snapshot = await get(mailCatalog$);
    return rows.flatMap((row) => {
      const sender = toSenderConnector(row);
      if (!sender) {
        return [];
      }
      const result = resolveBuiltinConnectorCredentialAccess({
        snapshot,
        stored: {
          orgId,
          userId,
          connectorId: row.id,
          connectorSlug: sender.connectorSlug,
          authMethodId: row.authMethod,
          storageVersion: row.storageVersion,
        },
      });
      return result.kind === "ok" ? [sender] : [];
    });
  },
);

function serializeEmailStrategy(
  row: typeof campaignEmailStrategies.$inferSelect,
  senders: readonly CampaignSenderConnector[],
): CampaignEmailStrategy {
  const sender =
    senders.find((item) => {
      return item.id === row.senderConnectorId;
    }) ?? null;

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

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}
const ownsThread$ = command(
  async (
    { get },
    { orgId, userId }: Owner,
    threadId: string,
    signal: AbortSignal,
  ) => {
    const db = get(db$);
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
    signal.throwIfAborted();
    return row !== undefined;
  },
);
const ownedCampaignRow$ = command(
  async (
    { get },
    { orgId, userId }: Owner,
    campaignId: string,
    signal: AbortSignal,
  ) => {
    const db = get(db$);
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
    signal.throwIfAborted();
    return row;
  },
);

const campaignEmailsWithDrafts$ = command(
  async (
    { get },
    campaignId: string,
    contactId: string | undefined,
    signal: AbortSignal,
  ): Promise<CampaignEmail[]> => {
    const db = get(db$);
    const rows = await db
      .select({
        email: campaignEmails,
        contactName: campaignContacts.name,
        contactEmail: campaignContacts.email,
        contactStatus: campaignContacts.status,
        draft: {
          id: mailDrafts.id,
          provider: mailDrafts.provider,
          status: mailDrafts.status,
          subject: mailDrafts.subject,
          senderName: mailDrafts.senderName,
          senderAddress: mailDrafts.senderAddress,
          sentAt: mailDrafts.sentAt,
          gmailThreadId: mailDrafts.gmailThreadId,
          outlookConversationId: mailDrafts.outlookConversationId,
          bounces: mailDrafts.bounces,
        },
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

    signal.throwIfAborted();
    return rows.map((row) => {
      const mailDraft: CampaignEmailDraftInfo | null = row.draft
        ? {
            ...row.draft,
            sentAt: row.draft.sentAt ? row.draft.sentAt.toISOString() : null,
            bounces: row.draft.bounces ? [...row.draft.bounces] : null,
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
        repliedAt: row.email.repliedAt
          ? row.email.repliedAt.toISOString()
          : null,
        skippedAt: row.email.skippedAt
          ? row.email.skippedAt.toISOString()
          : null,
        deliveryState,
        mailDraft,
        createdAt: row.email.createdAt.toISOString(),
        updatedAt: row.email.updatedAt.toISOString(),
      };
    });
  },
);

const campaignDetail$ = command(
  async (
    { get, set },
    row: typeof campaigns.$inferSelect,
    signal: AbortSignal,
  ): Promise<CampaignDetail> => {
    const db = get(db$);
    const threadRows = await db
      .select({ chatThreadId: campaignChatThreads.chatThreadId })
      .from(campaignChatThreads)
      .where(eq(campaignChatThreads.campaignId, row.id))
      .orderBy(desc(campaignChatThreads.createdAt));
    signal.throwIfAborted();
    const contactRows = await db
      .select()
      .from(campaignContacts)
      .where(eq(campaignContacts.campaignId, row.id))
      .orderBy(asc(campaignContacts.createdAt));
    signal.throwIfAborted();
    const contacts = contactRows.map(serializeContact);
    const emails = await set(
      campaignEmailsWithDrafts$,
      row.id,
      undefined,
      signal,
    );
    let emailStrategy: CampaignEmailStrategy | null = null;
    if (row.emailStrategyId) {
      const [strategy] = await db
        .select()
        .from(campaignEmailStrategies)
        .where(
          and(
            eq(campaignEmailStrategies.id, row.emailStrategyId),
            eq(campaignEmailStrategies.orgId, row.orgId),
            eq(campaignEmailStrategies.userId, row.userId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (strategy) {
        const senders = strategy.senderConnectorId
          ? await get(senderConnectors$)
          : [];
        signal.throwIfAborted();
        emailStrategy = serializeEmailStrategy(strategy, senders);
      }
    }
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
  },
);

const ownsMailDrafts$ = command(
  async (
    { get },
    { orgId, userId }: Owner,
    draftIds: readonly string[],
    signal: AbortSignal,
  ) => {
    if (!draftIds.length) {
      return true;
    }
    const uniqueIds = [...new Set(draftIds)];
    const rows = await get(db$)
      .select({ id: mailDrafts.id })
      .from(mailDrafts)
      .innerJoin(chatThreads, eq(mailDrafts.chatThreadId, chatThreads.id))
      .where(
        and(
          inArray(mailDrafts.id, uniqueIds),
          eq(chatThreads.orgId, orgId),
          eq(chatThreads.userId, userId),
        ),
      );
    signal.throwIfAborted();
    return rows.length === uniqueIds.length;
  },
);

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
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<PeopleForm>> => {
    const fieldError = validatePeopleFormFields(args.fields);
    if (fieldError) {
      return { kind: "bad_request", message: fieldError };
    }

    const db = set(writeDb$);
    const ownsThread = await set(ownsThread$, args, args.threadId, signal);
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
    signal.throwIfAborted();

    if (!inserted) {
      return { kind: "bad_request", message: "Failed to create form" };
    }
    return { kind: "ok", data: serializePeopleForm(inserted) };
  },
);

const getFormParams$ = pathParamsOf(campaignContract.getForm);
export const getPeopleForm$ = computed(
  async (get): Promise<CampaignMutationResult<PeopleForm>> => {
    const args = { ...get(organizationAuthContext$), ...get(getFormParams$) };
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
    signal: AbortSignal,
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
    signal.throwIfAborted();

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
    signal.throwIfAborted();

    if (!updated) {
      return { kind: "conflict", message: "People form is already confirmed" };
    }
    return { kind: "ok", data: serializePeopleForm(updated) };
  },
);

// ---------------------------------------------------------------------------
// Sender Connectors & Email Strategies Services
// ---------------------------------------------------------------------------

export const listCampaignSenderConnectors$ = computed(
  async (get): Promise<ListCampaignSenderConnectorsResponse> => {
    const list = await get(senderConnectors$);
    const preferred = selectDefaultSenderConnector(list);
    return { connectors: list, defaultConnectorId: preferred?.id ?? null };
  },
);

export const createCampaignEmailStrategy$ = command(
  async (
    { get, set },
    args: CreateCampaignEmailStrategyInput & {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<CampaignEmailStrategy>> => {
    const templateError = validateEmailStrategyTemplates(
      args.strategy,
      args.templates,
    );
    if (templateError) {
      return { kind: "bad_request", message: templateError };
    }

    const db = set(writeDb$);

    const senders =
      args.senderConnectorId === null ? [] : await get(senderConnectors$);
    signal.throwIfAborted();
    const senderConnectorId =
      args.senderConnectorId === undefined
        ? (selectDefaultSenderConnector(senders)?.id ?? null)
        : args.senderConnectorId;
    if (
      senderConnectorId &&
      !senders.some((sender) => {
        return sender.id === senderConnectorId;
      })
    ) {
      return { kind: "not_found", message: "Sender mail connector not found" };
    }

    if (args.campaignId) {
      const ownedCampaign = await set(
        ownedCampaignRow$,
        args,
        args.campaignId,
        signal,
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
    signal.throwIfAborted();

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
      signal.throwIfAborted();
    }

    return {
      kind: "ok",
      data: serializeEmailStrategy(created, senders),
    };
  },
);

const getEmailStrategyParams$ = pathParamsOf(campaignContract.getEmailStrategy);
export const getCampaignEmailStrategy$ = computed(
  async (get): Promise<CampaignMutationResult<CampaignEmailStrategy>> => {
    const args = {
      ...get(organizationAuthContext$),
      ...get(getEmailStrategyParams$),
    };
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
    return {
      kind: "ok",
      data: serializeEmailStrategy(
        row,
        row.senderConnectorId ? await get(senderConnectors$) : [],
      ),
    };
  },
);

export const updateCampaignEmailStrategy$ = command(
  async (
    { get, set },
    args: UpdateCampaignEmailStrategyInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly strategyId: string;
    },
    signal: AbortSignal,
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
    signal.throwIfAborted();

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

    const senders = await get(senderConnectors$);
    signal.throwIfAborted();
    if (
      args.senderConnectorId &&
      !senders.some((sender) => {
        return sender.id === args.senderConnectorId;
      })
    ) {
      return { kind: "not_found", message: "Sender mail connector not found" };
    }

    // Only the half of the validated pair omitted by this patch can go stale.
    const [updated] = await db
      .update(campaignEmailStrategies)
      .set({
        strategy: args.strategy,
        followUpDays:
          args.followUpDays === undefined
            ? undefined
            : normalizeFollowUpDays(args.followUpDays),
        senderConnectorId: args.senderConnectorId,
        templates: args.templates,
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(campaignEmailStrategies.id, args.strategyId),
          args.strategy !== undefined && args.templates === undefined
            ? eq(campaignEmailStrategies.templates, existing.templates)
            : undefined,
          args.templates !== undefined && args.strategy === undefined
            ? eq(campaignEmailStrategies.strategy, existing.strategy)
            : undefined,
        ),
      )
      .returning();
    signal.throwIfAborted();
    if (!updated) {
      return {
        kind: "conflict",
        message: "Email strategy changed. Reload before editing.",
      };
    }
    return { kind: "ok", data: serializeEmailStrategy(updated, senders) };
  },
);

// ---------------------------------------------------------------------------
// Campaigns Services
// ---------------------------------------------------------------------------

export const listCampaigns$ = command(
  async (
    { get, set },
    args: ListCampaignsQuery & {
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<CampaignSummary[]>> => {
    const db = get(db$);
    const limit = args.limit ?? 50;

    let campaignRows: (typeof campaigns.$inferSelect)[];
    if (args.threadId) {
      const ownsThread = await set(ownsThread$, args, args.threadId, signal);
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
      signal.throwIfAborted();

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
      signal.throwIfAborted();
    }

    if (campaignRows.length === 0) {
      return { kind: "ok", data: [] };
    }

    const campaignIds = campaignRows.map((row) => {
      return row.id;
    });

    const contactRows = await db
      .select({
        campaignId: campaignContacts.campaignId,
        status: campaignContacts.status,
      })
      .from(campaignContacts)
      .where(inArray(campaignContacts.campaignId, campaignIds));
    signal.throwIfAborted();
    const emailRows = await db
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
      .where(inArray(campaignEmails.campaignId, campaignIds));
    signal.throwIfAborted();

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
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<CampaignDetail>> => {
    const db = set(writeDb$);

    if (args.threadId) {
      const ownsThread = await set(ownsThread$, args, args.threadId, signal);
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
      signal.throwIfAborted();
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
    signal.throwIfAborted();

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
      signal.throwIfAborted();
    }

    return { kind: "ok", data: await set(campaignDetail$, created, signal) };
  },
);

export const getCampaign$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<CampaignDetail>> => {
    const row = await set(ownedCampaignRow$, args, args.campaignId, signal);
    if (!row) {
      return { kind: "not_found", message: "Campaign not found" };
    }
    return { kind: "ok", data: await set(campaignDetail$, row, signal) };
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
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<CampaignDetail>> => {
    const db = set(writeDb$);
    const existing = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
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
      signal.throwIfAborted();
      if (!strategy) {
        return { kind: "not_found", message: "Email strategy not found" };
      }
    }

    const [updated] = await db
      .update(campaigns)
      .set({
        title: args.title,
        status: args.status,
        persona: args.persona,
        emailStrategyId: args.emailStrategyId,
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(campaigns.id, args.campaignId),
          args.status === undefined
            ? undefined
            : eq(campaigns.status, existing.status),
        ),
      )
      .returning();
    signal.throwIfAborted();
    if (!updated) {
      return {
        kind: "conflict",
        message: "Campaign changed. Reload before editing.",
      };
    }
    return { kind: "ok", data: await set(campaignDetail$, updated, signal) };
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
    signal: AbortSignal,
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
    signal.throwIfAborted();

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
    signal: AbortSignal,
  ): Promise<
    CampaignMutationResult<{
      readonly campaignId: string;
      readonly threadId: string;
      readonly linked: true;
    }>
  > => {
    const db = set(writeDb$);
    const ownedCampaign = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
    );
    const ownsThread = await set(ownsThread$, args, args.threadId, signal);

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
    signal.throwIfAborted();

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));
    signal.throwIfAborted();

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

// ---------------------------------------------------------------------------
// Campaign Contacts Services
// ---------------------------------------------------------------------------

const savedContactSchema = object({ id: uuid() });

export const addCampaignContacts$ = command(
  async (
    { set },
    args: AddCampaignContactsInput & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<AddCampaignContactsResponse>> => {
    const db = set(writeDb$);
    const ownedCampaign = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const onConflict = args.onEmailConflict ?? "skip";
    const now = nowDate();
    const timestamp = timestampWithoutTimeZone(now);
    let addedCount = 0;
    let updatedCount = 0;
    let skippedDuplicateCount = 0;
    const seen = new Set<string>();
    for (const item of args.contacts) {
      const email = item.email ?? null;
      if (email) {
        const key = email.toLowerCase();
        if (seen.has(key)) {
          skippedDuplicateCount += 1;
          continue;
        }
        seen.add(key);
      }

      // Drizzle's column-only conflict target cannot name the lower(email) index.
      // Compare the returned identity to the proposed UUID to count the actual outcome.
      const id = randomUUID();
      const conflict =
        onConflict === "skip"
          ? sql`DO NOTHING`
          : sql`DO UPDATE SET
        name=excluded.name, email=excluded.email, updated_at=excluded.updated_at,
        status=${item.status === undefined ? sql`campaign_contacts.status` : sql`excluded.status`},
        profile=${item.profile === undefined ? sql`campaign_contacts.profile` : sql`excluded.profile`}`;
      const [row] = parseRawRows(
        savedContactSchema,
        await db.execute(sql`
        INSERT INTO ${campaignContacts}
          (id, campaign_id, name, email, status, profile, created_at, updated_at)
        VALUES (${id}, ${args.campaignId}, ${item.name}, ${email}, ${item.status ?? "ready"},
          ${sql.param(item.profile ?? [], campaignContacts.profile)}, ${timestamp}, ${timestamp})
        ON CONFLICT (campaign_id, lower(email)) WHERE email IS NOT NULL
        ${conflict}
        RETURNING id
      `),
      );
      signal.throwIfAborted();
      if (!row) {
        skippedDuplicateCount += 1;
      } else if (row.id === id) {
        addedCount += 1;
      } else {
        updatedCount += 1;
      }
    }

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));
    signal.throwIfAborted();

    const allContacts = await db
      .select()
      .from(campaignContacts)
      .where(eq(campaignContacts.campaignId, args.campaignId))
      .orderBy(asc(campaignContacts.createdAt));
    signal.throwIfAborted();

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
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<CampaignContact>> => {
    const db = set(writeDb$);
    const ownedCampaign = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const now = nowDate();
    const result = await settle(
      db
        .update(campaignContacts)
        .set({
          name: args.name,
          email: args.email,
          status: args.status,
          profile: args.profile,
          updatedAt: now,
        })
        .where(
          and(
            eq(campaignContacts.id, args.contactId),
            eq(campaignContacts.campaignId, args.campaignId),
          ),
        )
        .returning(),
      signal,
    );
    if (!result.ok) {
      if (isUniqueViolation(result.error, "uq_campaign_contacts_email")) {
        return {
          kind: "conflict",
          message: "Another contact in this campaign already uses this email",
        };
      }
      throw result.error;
    }
    const [updated] = result.value;
    if (!updated) {
      return { kind: "not_found", message: "Campaign contact not found" };
    }
    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));
    signal.throwIfAborted();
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
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<null>> => {
    const db = set(writeDb$);
    const ownedCampaign = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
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
    signal.throwIfAborted();

    if (deleted.length === 0) {
      return { kind: "not_found", message: "Campaign contact not found" };
    }

    await db
      .update(campaigns)
      .set({ updatedAt: nowDate() })
      .where(eq(campaigns.id, args.campaignId));
    signal.throwIfAborted();

    return { kind: "ok", data: null };
  },
);

// ---------------------------------------------------------------------------
// Campaign Emails Services
// ---------------------------------------------------------------------------

export const listCampaignEmails$ = command(
  async (
    { set },
    args: ListCampaignEmailsQuery & {
      readonly orgId: string;
      readonly userId: string;
      readonly campaignId: string;
    },
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<ListCampaignEmailsResponse>> => {
    const ownedCampaign = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
    );
    if (!ownedCampaign) {
      return { kind: "not_found", message: "Campaign not found" };
    }

    const allEmails = await set(
      campaignEmailsWithDrafts$,
      args.campaignId,
      args.contactId,
      signal,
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
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<ListCampaignEmailsResponse>> => {
    const db = set(writeDb$);
    const ownedCampaign = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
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
    signal.throwIfAborted();

    if (ownedContacts.length !== contactIds.length) {
      return {
        kind: "not_found",
        message: "One or more campaign contacts were not found",
      };
    }

    const draftIds = args.emails.flatMap((item) => {
      return item.mailDraftId ? [item.mailDraftId] : [];
    });
    const draftsValid = await set(ownsMailDrafts$, args, draftIds, signal);
    if (!draftsValid) {
      return {
        kind: "not_found",
        message: "One or more mail drafts were not found",
      };
    }

    const now = nowDate();
    for (const item of args.emails) {
      const changes = {
        delayDays: item.delayDays,
        mailDraftId: item.mailDraftId,
        subject: item.subject,
        body: item.body,
        scheduledAt:
          typeof item.scheduledAt === "string"
            ? new Date(item.scheduledAt)
            : item.scheduledAt,
        updatedAt: now,
      };
      await db
        .insert(campaignEmails)
        .values({
          campaignId: args.campaignId,
          contactId: item.contactId,
          sequenceStep: item.sequenceStep,
          createdAt: now,
          ...changes,
        })
        .onConflictDoUpdate({
          target: [
            campaignEmails.campaignId,
            campaignEmails.contactId,
            campaignEmails.sequenceStep,
          ],
          set: changes,
        });
      signal.throwIfAborted();
    }

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));
    signal.throwIfAborted();

    const emails = await set(
      campaignEmailsWithDrafts$,
      args.campaignId,
      undefined,
      signal,
    );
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
    signal: AbortSignal,
  ): Promise<CampaignMutationResult<CampaignEmail>> => {
    const db = set(writeDb$);
    const ownedCampaign = await set(
      ownedCampaignRow$,
      args,
      args.campaignId,
      signal,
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
    signal.throwIfAborted();

    if (!existing) {
      return { kind: "not_found", message: "Campaign email not found" };
    }

    if (args.mailDraftId !== undefined && args.mailDraftId !== null) {
      const valid = await set(
        ownsMailDrafts$,
        args,
        [args.mailDraftId],
        signal,
      );
      if (!valid) {
        return { kind: "not_found", message: "Mail draft not found" };
      }
    }

    const now = nowDate();
    await db
      .update(campaignEmails)
      .set({
        delayDays: args.delayDays,
        mailDraftId: args.mailDraftId,
        subject: args.subject,
        body: args.body,
        scheduledAt:
          typeof args.scheduledAt === "string"
            ? new Date(args.scheduledAt)
            : args.scheduledAt,
        skippedAt:
          typeof args.skippedAt === "string"
            ? new Date(args.skippedAt)
            : args.skippedAt,
        updatedAt: now,
      })
      .where(eq(campaignEmails.id, args.emailId));
    signal.throwIfAborted();

    await db
      .update(campaigns)
      .set({ updatedAt: now })
      .where(eq(campaigns.id, args.campaignId));
    signal.throwIfAborted();

    const emails = await set(
      campaignEmailsWithDrafts$,
      args.campaignId,
      existing.contactId,
      signal,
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
