import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { HttpResponse, http } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { server } from "../../../mocks/server";
import { commandHelp } from "../../__tests__/helpers/command-help";
import { campaignCommand } from "../index";

const THREAD_ID = "550e8400-e29b-41d4-a716-446655440001";
const FORM_ID = "550e8400-e29b-41d4-a716-446655440002";
const CAMPAIGN_ID = "550e8400-e29b-41d4-a716-446655440003";
const TARGET_CAMPAIGN_ID = "550e8400-e29b-41d4-a716-446655440004";
const CONTACT_ID = "550e8400-e29b-41d4-a716-446655440005";
const STRATEGY_ID = "550e8400-e29b-41d4-a716-446655440006";
const CONNECTOR_ID = "550e8400-e29b-41d4-a716-446655440007";
const EMAIL_ID = "550e8400-e29b-41d4-a716-446655440008";
const ISO_NOW = "2026-12-17T08:00:00.000Z";

function sampleCounts() {
  return {
    totalContacts: 1,
    readyContacts: 1,
    contactedContacts: 0,
    repliedContacts: 0,
    meetingContacts: 0,
    draftEmails: 0,
    queuedEmails: 0,
    sentEmails: 0,
    repliedEmails: 0,
  };
}

function sampleCampaignDetail(
  id = CAMPAIGN_ID,
  status: "sourcing" | "draft" = "sourcing",
) {
  return {
    id,
    title: "AI Infra VP Eng Outreach",
    status,
    persona: [{ key: "target", label: "Target", value: "VP Eng at Series B+" }],
    emailStrategyId: null,
    threadIds: [THREAD_ID],
    emailStrategy: null,
    contacts: [],
    emails: [],
    counts: sampleCounts(),
    createdAt: ISO_NOW,
    updatedAt: ISO_NOW,
  };
}

describe("okou campaign", () => {
  const mockConsoleLog = vi.spyOn(console, "log").mockImplementation(() => {});
  const mockConsoleError = vi
    .spyOn(console, "error")
    .mockImplementation(() => {});
  const mockExit = vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("command exited");
  });
  let tempDir = "";

  beforeEach(() => {
    tempDir = mkdtempSync(join(tmpdir(), "okou-campaign-cli-"));
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_CHAT_THREAD_ID", THREAD_ID);
  });

  afterEach(() => {
    mockConsoleLog.mockClear();
    mockConsoleError.mockClear();
    mockExit.mockClear();
    vi.unstubAllEnvs();
    rmSync(tempDir, { recursive: true, force: true });
  });

  it("exposes workflow help and all expected subcommands", () => {
    const help = commandHelp(campaignCommand);
    expect(help).toContain("form");
    expect(help).toContain("contacts");
    expect(help).toContain("strategy");
    expect(help).toContain("emails");
    expect(help).toContain("merge");
    expect(help).toContain("senders");
  });

  it("creates a criteria form from JSON file and prints formUrl", async () => {
    let capturedBody: unknown = null;
    server.use(
      http.post(
        "http://localhost:3000/api/campaigns/forms",
        async ({ request }) => {
          capturedBody = await request.json();
          return HttpResponse.json({
            formId: FORM_ID,
            formUrl: `https://app.okou.ai/people/forms?form=${FORM_ID}`,
            form: {
              id: FORM_ID,
              chatThreadId: THREAD_ID,
              title: "Confirm criteria",
              confirmLabel: "Start search",
              fields: [
                {
                  key: "role",
                  label: "Role",
                  type: "single_select",
                  options: [{ value: "cto", label: "CTO" }],
                },
              ],
              values: null,
              isConfirmed: false,
              createdAt: ISO_NOW,
              updatedAt: ISO_NOW,
            },
          });
        },
      ),
    );

    const filePath = join(tempDir, "form.json");
    writeFileSync(
      filePath,
      JSON.stringify({
        title: "Confirm criteria",
        confirmLabel: "Start search",
        fields: [
          {
            key: "role",
            label: "Role",
            type: "single_select",
            options: [{ value: "cto", label: "CTO" }],
          },
        ],
      }),
      "utf8",
    );

    await campaignCommand.parseAsync([
      "node",
      "okou",
      "form",
      "create",
      "--file",
      filePath,
    ]);

    expect(capturedBody).toMatchObject({
      threadId: THREAD_ID,
      title: "Confirm criteria",
    });
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining(
        `https://app.okou.ai/people/forms?form=${FORM_ID}`,
      ),
    );
  });

  it("creates a campaign using --title and current threadId", async () => {
    let capturedBody: unknown = null;
    server.use(
      http.post("http://localhost:3000/api/campaigns", async ({ request }) => {
        capturedBody = await request.json();
        return HttpResponse.json({
          campaignId: CAMPAIGN_ID,
          campaignUrl: `https://app.okou.ai/campaigns?campaign=${CAMPAIGN_ID}`,
          campaign: sampleCampaignDetail(),
        });
      }),
    );

    await campaignCommand.parseAsync([
      "node",
      "okou",
      "create",
      "--title",
      "AI Infra VP Eng Outreach",
      "--json",
    ]);

    expect(capturedBody).toEqual({
      title: "AI Infra VP Eng Outreach",
      threadId: THREAD_ID,
    });
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining(CAMPAIGN_ID),
    );
  });

  it("accepts a bare JSON array for contacts add", async () => {
    let capturedBody: unknown = null;
    server.use(
      http.post(
        `http://localhost:3000/api/campaigns/${CAMPAIGN_ID}/contacts`,
        async ({ request }) => {
          capturedBody = await request.json();
          return HttpResponse.json({
            campaignId: CAMPAIGN_ID,
            addedCount: 1,
            updatedCount: 0,
            skippedDuplicateCount: 0,
            contacts: [
              {
                id: CONTACT_ID,
                campaignId: CAMPAIGN_ID,
                name: "Alex Rivera",
                email: "alex@acme.io",
                status: "ready",
                profile: [{ key: "role", label: "Role", value: "CTO" }],
                createdAt: ISO_NOW,
                updatedAt: ISO_NOW,
              },
            ],
          });
        },
      ),
    );

    const filePath = join(tempDir, "contacts.json");
    writeFileSync(
      filePath,
      JSON.stringify([
        {
          name: "Alex Rivera",
          email: "alex@acme.io",
          profile: [{ key: "role", label: "Role", value: "CTO" }],
        },
      ]),
      "utf8",
    );

    await campaignCommand.parseAsync([
      "node",
      "okou",
      "contacts",
      "add",
      CAMPAIGN_ID,
      "--file",
      filePath,
    ]);

    expect(capturedBody).toEqual({
      contacts: [
        {
          name: "Alex Rivera",
          email: "alex@acme.io",
          profile: [{ key: "role", label: "Role", value: "CTO" }],
        },
      ],
    });
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining("+1 added"),
    );
  });

  it("merges a source campaign into an existing target campaign", async () => {
    let capturedBody: unknown = null;
    server.use(
      http.post(
        `http://localhost:3000/api/campaigns/${CAMPAIGN_ID}/merge`,
        async ({ request }) => {
          capturedBody = await request.json();
          return HttpResponse.json({
            targetCampaignId: TARGET_CAMPAIGN_ID,
            targetCampaignUrl: `https://app.okou.ai/campaigns?campaign=${TARGET_CAMPAIGN_ID}`,
            mergedCount: 2,
            skippedDuplicateCount: 1,
            sourceDeleted: true,
            campaign: sampleCampaignDetail(TARGET_CAMPAIGN_ID, "draft"),
          });
        },
      ),
    );

    await campaignCommand.parseAsync([
      "node",
      "okou",
      "merge",
      CAMPAIGN_ID,
      "--into",
      TARGET_CAMPAIGN_ID,
    ]);

    expect(capturedBody).toEqual({ targetCampaignId: TARGET_CAMPAIGN_ID });
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining("Merged 2 contacts"),
    );
  });

  it("lists sender connectors, creates email strategy, and upserts emails", async () => {
    server.use(
      http.get("http://localhost:3000/api/campaigns/sender-connectors", () => {
        return HttpResponse.json({
          connectors: [
            {
              id: CONNECTOR_ID,
              connectorSlug: "gmail",
              displayName: "Work Gmail",
              externalEmail: "founder@okou.ai",
              isDefault: true,
              needsReconnect: false,
            },
          ],
          defaultConnectorId: CONNECTOR_ID,
        });
      }),
      http.post("http://localhost:3000/api/campaigns/email-strategies", () => {
        return HttpResponse.json({
          strategyId: STRATEGY_ID,
          strategyUrl: `https://app.okou.ai/campaigns/email-strategies?strategy=${STRATEGY_ID}`,
          emailStrategy: {
            id: STRATEGY_ID,
            strategy: "direct",
            followUpDays: [3, 7],
            senderConnectorId: CONNECTOR_ID,
            sender: {
              id: CONNECTOR_ID,
              connectorSlug: "gmail",
              displayName: "Work Gmail",
              externalEmail: "founder@okou.ai",
              isDefault: true,
              needsReconnect: false,
            },
            templates: [
              {
                key: "direct",
                label: "Direct",
                subject: "Quick question",
                body: "Hi there",
              },
            ],
            createdAt: ISO_NOW,
            updatedAt: ISO_NOW,
          },
        });
      }),
      http.post(
        `http://localhost:3000/api/campaigns/${CAMPAIGN_ID}/emails`,
        () => {
          return HttpResponse.json({
            campaignId: CAMPAIGN_ID,
            emails: [
              {
                id: EMAIL_ID,
                campaignId: CAMPAIGN_ID,
                contactId: CONTACT_ID,
                contactName: "Alex Rivera",
                contactEmail: "alex@acme.io",
                contactStatus: "ready",
                mailDraftId: null,
                sequenceStep: 1,
                delayDays: 3,
                subject: "Following up",
                body: "Bumping this up",
                scheduledAt: null,
                repliedAt: null,
                skippedAt: null,
                deliveryState: "draft",
                mailDraft: null,
                createdAt: ISO_NOW,
                updatedAt: ISO_NOW,
              },
            ],
            counts: {
              all: 1,
              drafts: 1,
              queued: 0,
              sent: 0,
              replied: 0,
              skipped: 0,
            },
          });
        },
      ),
    );

    await campaignCommand.parseAsync(["node", "okou", "senders", "--json"]);
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining("founder@okou.ai"),
    );

    const strategyFile = join(tempDir, "strategy.json");
    writeFileSync(
      strategyFile,
      JSON.stringify({
        campaignId: CAMPAIGN_ID,
        strategy: "direct",
        followUpDays: [3, 7],
        templates: [
          {
            key: "direct",
            label: "Direct",
            subject: "Quick question",
            body: "Hi there",
          },
        ],
      }),
      "utf8",
    );
    await campaignCommand.parseAsync([
      "node",
      "okou",
      "strategy",
      "create",
      "--file",
      strategyFile,
    ]);
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining(STRATEGY_ID),
    );

    const emailsFile = join(tempDir, "emails.json");
    writeFileSync(
      emailsFile,
      JSON.stringify([
        {
          contactId: CONTACT_ID,
          sequenceStep: 1,
          delayDays: 3,
          subject: "Following up",
          body: "Bumping this up",
        },
      ]),
      "utf8",
    );
    await campaignCommand.parseAsync([
      "node",
      "okou",
      "emails",
      "upsert",
      CAMPAIGN_ID,
      "--file",
      emailsFile,
    ]);
    expect(mockConsoleLog).toHaveBeenCalledWith(
      expect.stringContaining("1 drafts"),
    );
  });
});
