import type { CampaignDetail } from "@okouai/api-contracts/contracts/campaign";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  seedMockCampaign,
  seedMockCampaignSenderConnectors,
} from "../../../mocks/handlers/api-campaigns.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();

const CAMPAIGN_1_ID = "c1000000-0000-4000-a000-000000000001";
const CAMPAIGN_2_ID = "c1000000-0000-4000-a000-000000000002";
const THREAD_ID = "b1000000-0000-4000-a000-000000000001";
const CONTACT_1_ID = "d1000000-0000-4000-a000-000000000001";
const CONTACT_2_ID = "d1000000-0000-4000-a000-000000000002";
const STRATEGY_ID = "e1000000-0000-4000-a000-000000000001";
const CONNECTOR_ID = "a1000000-0000-4000-a000-000000000001";
const EMAIL_DRAFT_ID = "f1000000-0000-4000-a000-000000000001";
const EMAIL_SENT_ID = "f1000000-0000-4000-a000-000000000002";
const EMAIL_REPLIED_ID = "f1000000-0000-4000-a000-000000000003";

function seedDefaultWorkspace(): void {
  const sender = {
    id: CONNECTOR_ID,
    connectorSlug: "gmail" as const,
    displayName: "Bingjie",
    externalEmail: "bingjie@okou.ai",
    isDefault: true,
    needsReconnect: false,
  };
  seedMockCampaignSenderConnectors([sender], CONNECTOR_ID);

  const campaign1: CampaignDetail = {
    id: CAMPAIGN_1_ID,
    title: "AI Systems Hiring",
    status: "running",
    persona: [
      { key: "role", label: "Role", value: "Founding Infra Engineer" },
      { key: "city", label: "City", value: "San Francisco" },
    ],
    emailStrategyId: STRATEGY_ID,
    threadIds: [THREAD_ID],
    emailStrategy: {
      id: STRATEGY_ID,
      strategy: "direct",
      followUpDays: [3, 7],
      senderConnectorId: CONNECTOR_ID,
      sender,
      templates: [
        {
          key: "direct",
          label: "Direct outreach",
          recommended: true,
          subject: "Building Okou systems",
          body: "Hi {{name}}, let's chat.",
        },
      ],
      createdAt: "2026-12-17T08:00:00.000Z",
      updatedAt: "2026-12-17T08:00:00.000Z",
    },
    contacts: [
      {
        id: CONTACT_1_ID,
        campaignId: CAMPAIGN_1_ID,
        name: "Ada Lovelace",
        email: "ada@example.com",
        status: "replied",
        profile: [{ key: "company", label: "Company", value: "Analytical" }],
        createdAt: "2026-12-17T08:00:00.000Z",
        updatedAt: "2026-12-17T08:00:00.000Z",
      },
      {
        id: CONTACT_2_ID,
        campaignId: CAMPAIGN_1_ID,
        name: "Grace Hopper",
        email: "grace@example.com",
        status: "ready",
        profile: [{ key: "company", label: "Company", value: "Compiler Lab" }],
        createdAt: "2026-12-17T08:00:00.000Z",
        updatedAt: "2026-12-17T08:00:00.000Z",
      },
    ],
    emails: [
      {
        id: EMAIL_DRAFT_ID,
        campaignId: CAMPAIGN_1_ID,
        contactId: CONTACT_2_ID,
        contactName: "Grace Hopper",
        contactEmail: "grace@example.com",
        contactStatus: "ready",
        mailDraftId: null,
        sequenceStep: 0,
        delayDays: 0,
        subject: "Intro to Compiler Lab work",
        body: "Hi Grace, huge fan of your compiler work.",
        scheduledAt: null,
        repliedAt: null,
        skippedAt: null,
        deliveryState: "draft",
        mailDraft: null,
        createdAt: "2026-12-17T08:00:00.000Z",
        updatedAt: "2026-12-17T08:00:00.000Z",
      },
      {
        id: EMAIL_SENT_ID,
        campaignId: CAMPAIGN_1_ID,
        contactId: CONTACT_2_ID,
        contactName: "Grace Hopper",
        contactEmail: "grace@example.com",
        contactStatus: "contacted",
        mailDraftId: "99000000-0000-4000-a000-000000000001",
        sequenceStep: 1,
        delayDays: 3,
        subject: "Following up on compiler infra",
        body: "Quick bump on my previous note.",
        scheduledAt: null,
        repliedAt: null,
        skippedAt: null,
        deliveryState: "sent",
        mailDraft: {
          id: "99000000-0000-4000-a000-000000000001",
          provider: "gmail",
          status: "sent",
          subject: "Following up on compiler infra",
          senderName: "Bingjie",
          senderAddress: "bingjie@okou.ai",
          sentAt: "2026-12-17T08:30:00.000Z",
          gmailThreadId: "gm-1",
          outlookConversationId: null,
          bounces: null,
        },
        createdAt: "2026-12-17T08:00:00.000Z",
        updatedAt: "2026-12-17T08:00:00.000Z",
      },
      {
        id: EMAIL_REPLIED_ID,
        campaignId: CAMPAIGN_1_ID,
        contactId: CONTACT_1_ID,
        contactName: "Ada Lovelace",
        contactEmail: "ada@example.com",
        contactStatus: "replied",
        mailDraftId: "99000000-0000-4000-a000-000000000002",
        sequenceStep: 0,
        delayDays: 0,
        subject: "Analytical engine partnership",
        body: "Hi Ada, would love to talk.",
        scheduledAt: null,
        repliedAt: "2026-12-17T08:45:00.000Z",
        skippedAt: null,
        deliveryState: "replied",
        mailDraft: {
          id: "99000000-0000-4000-a000-000000000002",
          provider: "gmail",
          status: "sent",
          subject: "Analytical engine partnership",
          senderName: "Bingjie",
          senderAddress: "bingjie@okou.ai",
          sentAt: "2026-12-17T08:10:00.000Z",
          gmailThreadId: "gm-2",
          outlookConversationId: null,
          bounces: null,
        },
        createdAt: "2026-12-17T08:00:00.000Z",
        updatedAt: "2026-12-17T08:00:00.000Z",
      },
    ],
    counts: {
      totalContacts: 2,
      readyContacts: 1,
      contactedContacts: 0,
      repliedContacts: 1,
      meetingContacts: 0,
      draftEmails: 1,
      queuedEmails: 0,
      sentEmails: 1,
      repliedEmails: 1,
    },
    createdAt: "2026-12-17T08:00:00.000Z",
    updatedAt: "2026-12-17T08:00:00.000Z",
  };

  const campaign2: CampaignDetail = {
    id: CAMPAIGN_2_ID,
    title: "Design Partner Outreach",
    status: "sourcing",
    persona: null,
    emailStrategyId: null,
    threadIds: [],
    emailStrategy: null,
    contacts: [],
    emails: [],
    counts: {
      totalContacts: 0,
      readyContacts: 0,
      contactedContacts: 0,
      repliedContacts: 0,
      meetingContacts: 0,
      draftEmails: 0,
      queuedEmails: 0,
      sentEmails: 0,
      repliedEmails: 0,
    },
    createdAt: "2026-12-17T07:00:00.000Z",
    updatedAt: "2026-12-17T07:00:00.000Z",
  };

  seedMockCampaign(campaign1);
  seedMockCampaign(campaign2);
}

test("Sidebar hides Campaigns nav and /campaigns renders NotFound when PeopleCampaign switch is OFF", async () => {
  await setupPage({
    context,
    path: "/campaigns",
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PeopleCampaign]: false },
  });

  const rail = await screen.findByTestId("labeled-nav-rail");
  expect(within(rail).queryByLabelText("Campaigns")).not.toBeInTheDocument();
  expect(screen.queryByTestId("campaigns-page")).not.toBeInTheDocument();
});

test("Sidebar shows Campaigns nav and /campaigns supports create, status transitions, contacts, and emails 4-tab workflow", async () => {
  seedDefaultWorkspace();
  await setupPage({
    context,
    path: `/campaigns?campaign=${CAMPAIGN_1_ID}`,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PeopleCampaign]: true },
  });

  // Sidebar shows Campaigns entry
  const rail = await screen.findByTestId("labeled-nav-rail");
  await expect(
    within(rail).findByLabelText("Campaigns"),
  ).resolves.toBeInTheDocument();

  const page = await screen.findByTestId("campaigns-page");
  await expect(
    within(page).findByText("Ada Lovelace"),
  ).resolves.toBeInTheDocument();
  expect(within(page).getByText("Grace Hopper")).toBeInTheDocument();
  expect(within(page).getByText("Chat #1")).toBeInTheDocument();

  // Search contacts
  const searchInput = within(page).getByLabelText("Search contacts...");
  await fill(searchInput, "Compiler");
  expect(within(page).getByText("Grace Hopper")).toBeInTheDocument();
  expect(within(page).queryByText("Ada Lovelace")).not.toBeInTheDocument();
  await fill(searchInput, "");

  // Add a contact via dialog
  click(within(page).getByText("Add contact"));
  const addDialog = await screen.findByRole("dialog");
  await fill(within(addDialog).getByLabelText("Name"), "Alan Turing");
  await fill(within(addDialog).getByLabelText("Email"), "alan@example.com");
  const confirmAdd = queryAllByRoleFast("button", addDialog).find((btn) => {
    return btn.textContent?.trim() === "Add contact";
  }) as HTMLElement;
  click(confirmAdd);
  await expect(
    within(page).findByText("Alan Turing"),
  ).resolves.toBeInTheDocument();

  // Switch to Emails tab and test 4-tab filtering + edit + skip
  const emailsTab = within(page).getByText(/^Emails \(/);
  click(emailsTab);

  await expect(
    within(page).findByText("Intro to Compiler Lab work"),
  ).resolves.toBeInTheDocument();
  expect(
    within(page).getByText("Following up on compiler infra"),
  ).toBeInTheDocument();
  expect(
    within(page).getByText("Analytical engine partnership"),
  ).toBeInTheDocument();

  // Filter by Drafts tab
  click(within(page).getByText("Drafts"));
  expect(
    within(page).getByText("Intro to Compiler Lab work"),
  ).toBeInTheDocument();
  expect(
    within(page).queryByText("Following up on compiler infra"),
  ).not.toBeInTheDocument();

  // Edit the draft email subject
  click(within(page).getByText("Edit"));
  const editDialog = await screen.findByRole("dialog");
  const subjectInput = within(editDialog).getByLabelText("Subject");
  await fill(subjectInput, "Updated compiler intro");
  click(within(editDialog).getByText("Save"));
  await expect(
    within(page).findByText("Updated compiler intro"),
  ).resolves.toBeInTheDocument();

  // Skip the draft email
  click(within(page).getByText("Skip"));
  await waitFor(() => {
    expect(
      within(page).queryByText("Updated compiler intro"),
    ).not.toBeInTheDocument();
  });

  // Switch to Skipped pill and restore
  click(within(page).getByText("Skipped"));
  await expect(
    within(page).findByText("Updated compiler intro"),
  ).resolves.toBeInTheDocument();
  click(within(page).getByText("Restore"));

  // Switch to Strategy tab
  click(within(page).getByText("Strategy"));
  await expect(
    within(page).findByDisplayValue("Building Okou systems"),
  ).resolves.toBeInTheDocument();

  // Transition campaign from running -> paused
  const pauseBtn = queryAllByRoleFast("button", page).find((btn) => {
    return btn.textContent?.includes("Move to Paused");
  }) as HTMLElement;
  click(pauseBtn);
  await waitFor(() => {
    expect(
      queryAllByRoleFast("button", page).some((btn) => {
        return btn.textContent?.includes("Move to Running");
      }),
    ).toBeTruthy();
  });

  // Create a new campaign via dialog
  click(within(page).getByText("New campaign"));
  const createDialog = await screen.findByRole("dialog");
  await fill(
    within(createDialog).getByLabelText("Campaign title"),
    "Enterprise Sales Q1",
  );
  click(
    within(createDialog).getByText("Create campaign", { selector: "button" }),
  );

  await waitFor(() => {
    const list = screen.getByTestId("campaigns-list");
    expect(within(list).getByText("Enterprise Sales Q1")).toBeInTheDocument();
  });
});
