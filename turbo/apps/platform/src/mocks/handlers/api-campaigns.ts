import {
  campaignContract,
  type CampaignContact,
  type CampaignCounts,
  type CampaignDetail,
  type CampaignEmail,
  type CampaignEmailCounts,
  type CampaignEmailDeliveryState,
  type CampaignEmailStrategy,
  type CampaignSenderConnector,
  type CampaignSummary,
  type PeopleForm,
} from "@okouai/api-contracts/contracts/campaign";
import {
  campaignEmailStrategyRefUrl,
  campaignRefUrl,
  peopleFormRefUrl,
} from "@okouai/core/campaign-workspace";

import { nowDate } from "../../lib/time.ts";
import { mockApi } from "../msw-contract.ts";

const TEST_ORIGIN = "https://app.okou.ai";

const mockForms = new Map<string, PeopleForm>();
const mockStrategies = new Map<string, CampaignEmailStrategy>();
const mockCampaigns = new Map<string, CampaignDetail>();
let mockSenderConnectors: CampaignSenderConnector[] = [];
let mockDefaultSenderConnectorId: string | null = null;
let mockIdCounter = 1;

function nextMockUuid(): string {
  const suffix = String(mockIdCounter++).padStart(12, "0");
  return `00000000-0000-4000-8000-${suffix}`;
}

function computeEmailDeliveryState(
  email: Pick<CampaignEmail, "skippedAt" | "repliedAt" | "mailDraft">,
): CampaignEmailDeliveryState {
  if (email.skippedAt) {
    return "skipped";
  }
  if (email.repliedAt) {
    return "replied";
  }
  const draftStatus = email.mailDraft?.status ?? null;
  if (draftStatus === "sent") {
    return "sent";
  }
  if (draftStatus === "queued" || draftStatus === "sending") {
    return "queued";
  }
  return "draft";
}

function computeCampaignCounts(
  contacts: readonly CampaignContact[],
  emails: readonly CampaignEmail[],
): CampaignCounts {
  return {
    totalContacts: contacts.length,
    readyContacts: contacts.filter((c) => {
      return c.status === "ready";
    }).length,
    contactedContacts: contacts.filter((c) => {
      return c.status === "contacted";
    }).length,
    repliedContacts: contacts.filter((c) => {
      return c.status === "replied";
    }).length,
    meetingContacts: contacts.filter((c) => {
      return c.status === "meeting";
    }).length,
    draftEmails: emails.filter((e) => {
      return e.deliveryState === "draft";
    }).length,
    queuedEmails: emails.filter((e) => {
      return e.deliveryState === "queued";
    }).length,
    sentEmails: emails.filter((e) => {
      return e.deliveryState === "sent";
    }).length,
    repliedEmails: emails.filter((e) => {
      return e.deliveryState === "replied";
    }).length,
  };
}

function computeEmailCounts(
  emails: readonly CampaignEmail[],
): CampaignEmailCounts {
  return {
    all: emails.length,
    drafts: emails.filter((e) => {
      return e.deliveryState === "draft";
    }).length,
    queued: emails.filter((e) => {
      return e.deliveryState === "queued";
    }).length,
    sent: emails.filter((e) => {
      return e.deliveryState === "sent";
    }).length,
    replied: emails.filter((e) => {
      return e.deliveryState === "replied";
    }).length,
    skipped: emails.filter((e) => {
      return e.deliveryState === "skipped";
    }).length,
  };
}

function toSummary(detail: CampaignDetail): CampaignSummary {
  return {
    id: detail.id,
    title: detail.title,
    status: detail.status,
    persona: detail.persona,
    emailStrategyId: detail.emailStrategyId,
    campaignUrl: campaignRefUrl(TEST_ORIGIN, detail.id).toString(),
    counts: detail.counts,
    createdAt: detail.createdAt,
    updatedAt: detail.updatedAt,
  };
}

function rebuildCampaign(detail: CampaignDetail): CampaignDetail {
  const emails = detail.emails.map((email) => {
    return { ...email, deliveryState: computeEmailDeliveryState(email) };
  });
  const emailStrategy = detail.emailStrategyId
    ? (mockStrategies.get(detail.emailStrategyId) ?? detail.emailStrategy)
    : null;
  const rebuilt: CampaignDetail = {
    ...detail,
    emailStrategy,
    emails,
    counts: computeCampaignCounts(detail.contacts, emails),
  };
  mockCampaigns.set(rebuilt.id, rebuilt);
  return rebuilt;
}

export function seedMockPeopleForm(form: PeopleForm): void {
  mockForms.set(form.id, form);
}

export function seedMockCampaignEmailStrategy(
  strategy: CampaignEmailStrategy,
): void {
  mockStrategies.set(strategy.id, strategy);
}

export function seedMockCampaign(campaign: CampaignDetail): void {
  if (campaign.emailStrategy) {
    mockStrategies.set(campaign.emailStrategy.id, campaign.emailStrategy);
  }
  rebuildCampaign(campaign);
}

export function seedMockCampaignSenderConnectors(
  connectors: readonly CampaignSenderConnector[],
  defaultConnectorId: string | null = connectors[0]?.id ?? null,
): void {
  mockSenderConnectors = [...connectors];
  mockDefaultSenderConnectorId = defaultConnectorId;
}

export function resetMockCampaigns(): void {
  mockForms.clear();
  mockStrategies.clear();
  mockCampaigns.clear();
  mockSenderConnectors = [];
  mockDefaultSenderConnectorId = null;
  mockIdCounter = 1;
}

function notFound(message: string) {
  return { error: { code: "NOT_FOUND", message } };
}

export const apiCampaignsHandlers = [
  mockApi(campaignContract.getForm, ({ params }) => {
    const form = mockForms.get(params.formId);
    if (!form) {
      return { status: 404 as const, body: notFound("Form not found") };
    }
    return {
      status: 200 as const,
      body: {
        formId: form.id,
        formUrl: peopleFormRefUrl(TEST_ORIGIN, form.id).toString(),
        form,
      },
    };
  }),

  mockApi(campaignContract.confirmForm, ({ params, body }) => {
    const form = mockForms.get(params.formId);
    if (!form) {
      return { status: 404 as const, body: notFound("Form not found") };
    }
    const updated: PeopleForm = {
      ...form,
      values: body.values,
      isConfirmed: true,
      updatedAt: nowDate().toISOString(),
    };
    mockForms.set(updated.id, updated);
    return {
      status: 200 as const,
      body: {
        formId: updated.id,
        formUrl: peopleFormRefUrl(TEST_ORIGIN, updated.id).toString(),
        form: updated,
      },
    };
  }),

  mockApi(campaignContract.listSenderConnectors, () => {
    return {
      status: 200 as const,
      body: {
        connectors: mockSenderConnectors,
        defaultConnectorId: mockDefaultSenderConnectorId,
      },
    };
  }),

  mockApi(campaignContract.getEmailStrategy, ({ params }) => {
    const strategy = mockStrategies.get(params.strategyId);
    if (!strategy) {
      return { status: 404 as const, body: notFound("Strategy not found") };
    }
    return {
      status: 200 as const,
      body: {
        strategyId: strategy.id,
        strategyUrl: campaignEmailStrategyRefUrl(
          TEST_ORIGIN,
          strategy.id,
        ).toString(),
        emailStrategy: strategy,
      },
    };
  }),

  mockApi(campaignContract.createEmailStrategy, ({ body }) => {
    const now = nowDate().toISOString();
    const senderConnectorId = body.senderConnectorId ?? null;
    const sender =
      mockSenderConnectors.find((item) => {
        return item.id === senderConnectorId;
      }) ?? null;
    const created: CampaignEmailStrategy = {
      id: nextMockUuid(),
      strategy: body.strategy,
      followUpDays: body.followUpDays ?? [],
      senderConnectorId,
      sender,
      templates: body.templates,
      createdAt: now,
      updatedAt: now,
    };
    mockStrategies.set(created.id, created);
    if (body.campaignId) {
      const campaign = mockCampaigns.get(body.campaignId);
      if (campaign) {
        rebuildCampaign({
          ...campaign,
          emailStrategyId: created.id,
          emailStrategy: created,
          updatedAt: now,
        });
      }
    }
    return {
      status: 200 as const,
      body: {
        strategyId: created.id,
        strategyUrl: campaignEmailStrategyRefUrl(
          TEST_ORIGIN,
          created.id,
        ).toString(),
        emailStrategy: created,
      },
    };
  }),

  mockApi(campaignContract.updateEmailStrategy, ({ params, body }) => {
    const existing = mockStrategies.get(params.strategyId);
    if (!existing) {
      return { status: 404 as const, body: notFound("Strategy not found") };
    }
    const senderConnectorId =
      body.senderConnectorId !== undefined
        ? body.senderConnectorId
        : existing.senderConnectorId;
    const sender =
      mockSenderConnectors.find((item) => {
        return item.id === senderConnectorId;
      }) ?? null;
    const updated: CampaignEmailStrategy = {
      ...existing,
      strategy: body.strategy ?? existing.strategy,
      followUpDays: body.followUpDays ?? existing.followUpDays,
      senderConnectorId,
      sender,
      templates: body.templates ?? existing.templates,
      updatedAt: nowDate().toISOString(),
    };
    mockStrategies.set(updated.id, updated);
    for (const campaign of mockCampaigns.values()) {
      if (campaign.emailStrategyId === updated.id) {
        rebuildCampaign({ ...campaign, emailStrategy: updated });
      }
    }
    return {
      status: 200 as const,
      body: {
        strategyId: updated.id,
        strategyUrl: campaignEmailStrategyRefUrl(
          TEST_ORIGIN,
          updated.id,
        ).toString(),
        emailStrategy: updated,
      },
    };
  }),

  mockApi(campaignContract.listCampaigns, ({ query }) => {
    const all = [...mockCampaigns.values()].filter((item) => {
      if (query.status && item.status !== query.status) {
        return false;
      }
      if (query.threadId && !item.threadIds.includes(query.threadId)) {
        return false;
      }
      return true;
    });
    return {
      status: 200 as const,
      body: {
        campaigns: all.slice(0, query.limit ?? 100).map(toSummary),
      },
    };
  }),

  mockApi(campaignContract.createCampaign, ({ body }) => {
    const now = nowDate().toISOString();
    const id = nextMockUuid();
    const created = rebuildCampaign({
      id,
      title: body.title,
      status: body.status ?? "sourcing",
      persona: body.persona ?? null,
      emailStrategyId: body.emailStrategyId ?? null,
      threadIds: body.threadId ? [body.threadId] : [],
      emailStrategy: body.emailStrategyId
        ? (mockStrategies.get(body.emailStrategyId) ?? null)
        : null,
      contacts: [],
      emails: [],
      counts: computeCampaignCounts([], []),
      createdAt: now,
      updatedAt: now,
    });
    return {
      status: 200 as const,
      body: {
        campaignId: created.id,
        campaignUrl: campaignRefUrl(TEST_ORIGIN, created.id).toString(),
        campaign: created,
      },
    };
  }),

  mockApi(campaignContract.getCampaign, ({ params }) => {
    const campaign = mockCampaigns.get(params.campaignId);
    if (!campaign) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    return {
      status: 200 as const,
      body: {
        campaignId: campaign.id,
        campaignUrl: campaignRefUrl(TEST_ORIGIN, campaign.id).toString(),
        campaign,
      },
    };
  }),

  mockApi(campaignContract.updateCampaign, ({ params, body }) => {
    const existing = mockCampaigns.get(params.campaignId);
    if (!existing) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    const updated = rebuildCampaign({
      ...existing,
      title: body.title ?? existing.title,
      status: body.status ?? existing.status,
      persona: body.persona !== undefined ? body.persona : existing.persona,
      emailStrategyId:
        body.emailStrategyId !== undefined
          ? body.emailStrategyId
          : existing.emailStrategyId,
      updatedAt: nowDate().toISOString(),
    });
    return {
      status: 200 as const,
      body: {
        campaignId: updated.id,
        campaignUrl: campaignRefUrl(TEST_ORIGIN, updated.id).toString(),
        campaign: updated,
      },
    };
  }),

  mockApi(campaignContract.deleteCampaign, ({ params }) => {
    if (!mockCampaigns.has(params.campaignId)) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    mockCampaigns.delete(params.campaignId);
    return { status: 204 as const, body: undefined };
  }),

  mockApi(campaignContract.addContacts, ({ params, body }) => {
    const existing = mockCampaigns.get(params.campaignId);
    if (!existing) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    const now = nowDate().toISOString();
    const added: CampaignContact[] = body.contacts.map((item) => {
      return {
        id: nextMockUuid(),
        campaignId: existing.id,
        name: item.name,
        email: item.email ?? null,
        status: item.status ?? "ready",
        profile: item.profile ?? [],
        createdAt: now,
        updatedAt: now,
      };
    });
    const updated = rebuildCampaign({
      ...existing,
      contacts: [...existing.contacts, ...added],
      updatedAt: now,
    });
    return {
      status: 200 as const,
      body: {
        campaignId: updated.id,
        addedCount: added.length,
        updatedCount: 0,
        skippedDuplicateCount: 0,
        contacts: added,
      },
    };
  }),

  mockApi(campaignContract.updateContact, ({ params, body }) => {
    const existing = mockCampaigns.get(params.campaignId);
    if (!existing) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    const target = existing.contacts.find((c) => {
      return c.id === params.contactId;
    });
    if (!target) {
      return { status: 404 as const, body: notFound("Contact not found") };
    }
    const updatedContact: CampaignContact = {
      ...target,
      name: body.name ?? target.name,
      email: body.email !== undefined ? body.email : target.email,
      status: body.status ?? target.status,
      profile: body.profile ?? target.profile,
      updatedAt: nowDate().toISOString(),
    };
    rebuildCampaign({
      ...existing,
      contacts: existing.contacts.map((c) => {
        return c.id === updatedContact.id ? updatedContact : c;
      }),
      updatedAt: updatedContact.updatedAt,
    });
    return { status: 200 as const, body: { contact: updatedContact } };
  }),

  mockApi(campaignContract.deleteContact, ({ params }) => {
    const existing = mockCampaigns.get(params.campaignId);
    if (!existing) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    rebuildCampaign({
      ...existing,
      contacts: existing.contacts.filter((c) => {
        return c.id !== params.contactId;
      }),
      emails: existing.emails.filter((e) => {
        return e.contactId !== params.contactId;
      }),
      updatedAt: nowDate().toISOString(),
    });
    return { status: 204 as const, body: undefined };
  }),

  mockApi(campaignContract.listEmails, ({ params }) => {
    const existing = mockCampaigns.get(params.campaignId);
    if (!existing) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    return {
      status: 200 as const,
      body: {
        campaignId: existing.id,
        emails: existing.emails,
        counts: computeEmailCounts(existing.emails),
      },
    };
  }),

  mockApi(campaignContract.updateEmail, ({ params, body }) => {
    const existing = mockCampaigns.get(params.campaignId);
    if (!existing) {
      return { status: 404 as const, body: notFound("Campaign not found") };
    }
    const target = existing.emails.find((e) => {
      return e.id === params.emailId;
    });
    if (!target) {
      return { status: 404 as const, body: notFound("Email not found") };
    }
    const nextEmailBase: CampaignEmail = {
      ...target,
      delayDays: body.delayDays ?? target.delayDays,
      subject: body.subject !== undefined ? body.subject : target.subject,
      body: body.body !== undefined ? body.body : target.body,
      scheduledAt:
        body.scheduledAt !== undefined ? body.scheduledAt : target.scheduledAt,
      skippedAt:
        body.skippedAt !== undefined ? body.skippedAt : target.skippedAt,
      updatedAt: nowDate().toISOString(),
    };
    const updatedEmail: CampaignEmail = {
      ...nextEmailBase,
      deliveryState: computeEmailDeliveryState(nextEmailBase),
    };
    rebuildCampaign({
      ...existing,
      emails: existing.emails.map((e) => {
        return e.id === updatedEmail.id ? updatedEmail : e;
      }),
      updatedAt: updatedEmail.updatedAt,
    });
    return { status: 200 as const, body: { email: updatedEmail } };
  }),
];
