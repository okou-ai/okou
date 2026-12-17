import {
  campaignContract,
  type CampaignDetail,
  type CampaignEmailStrategy,
  type PeopleForm,
} from "@okouai/api-contracts/contracts/campaign";
import {
  campaignEmailStrategyRefUrl,
  campaignRefUrl,
  peopleFormRefUrl,
} from "@okouai/core/campaign-workspace";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  seedMockCampaign,
  seedMockCampaignEmailStrategy,
  seedMockCampaignSenderConnectors,
  seedMockPeopleForm,
} from "../../../mocks/handlers/api-campaigns.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createSharedThreadRichContentSignals } from "../../../signals/shared-thread-page/shared-thread-rich-content.ts";
import { createPublicArtifactPreviewSignals } from "../../../signals/public-artifact-preview.ts";
import { createMessageExperienceHelpers } from "../../okou-page/__tests__/chat-message-experience-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);

const ORIGIN = "https://app.okou.ai";
const THREAD_ID = "b0000000-0000-4000-a000-00000000ca01";
const FORM_ID = "f0000000-0000-4000-a000-00000000ca01";
const CAMPAIGN_ID = "c0000000-0000-4000-a000-00000000ca01";
const STRATEGY_ID = "e0000000-0000-4000-a000-00000000ca01";
const CONNECTOR_ID = "a0000000-0000-4000-a000-00000000ca01";
const CONTACT_ID = "d0000000-0000-4000-a000-00000000ca01";

function buildFixtureForm(): PeopleForm {
  return {
    id: FORM_ID,
    chatThreadId: THREAD_ID,
    title: "Clarify hiring criteria",
    confirmLabel: "Confirm search criteria",
    fields: [
      {
        key: "role",
        label: "Target role",
        type: "text",
        required: true,
        placeholder: "e.g. Staff ML Engineer",
      },
      {
        key: "min_years",
        label: "Minimum years",
        type: "number",
        defaultValue: 5,
      },
      {
        key: "locations",
        label: "Locations",
        type: "multi_select",
        allowCustom: true,
        options: [
          { value: "sf", label: "San Francisco" },
          { value: "nyc", label: "New York" },
        ],
      },
      {
        key: "skills",
        label: "Must-have skills",
        type: "tags",
        defaultValue: ["PyTorch"],
      },
    ],
    values: null,
    isConfirmed: false,
    createdAt: "2026-12-17T08:00:00.000Z",
    updatedAt: "2026-12-17T08:00:00.000Z",
  };
}

function buildFixtureStrategy(): CampaignEmailStrategy {
  return {
    id: STRATEGY_ID,
    strategy: "direct",
    followUpDays: [3, 7],
    senderConnectorId: CONNECTOR_ID,
    sender: {
      id: CONNECTOR_ID,
      connectorSlug: "gmail",
      displayName: "Bingjie",
      externalEmail: "bingjie@okou.ai",
      isDefault: true,
      needsReconnect: false,
    },
    templates: [
      {
        key: "direct",
        label: "Direct outreach",
        recommended: true,
        subject: "Quick chat about AI infra",
        body: "Hi {{name}}, loved your work.",
      },
      {
        key: "warm",
        label: "Warm intro",
        subject: "Mutual connection note",
        body: "Hi {{name}}, reaching out warmly.",
      },
    ],
    createdAt: "2026-12-17T08:00:00.000Z",
    updatedAt: "2026-12-17T08:00:00.000Z",
  };
}

function buildFixtureCampaign(): CampaignDetail {
  return {
    id: CAMPAIGN_ID,
    title: "Q4 Staff AI Engineers",
    status: "sourcing",
    persona: [
      { key: "role", label: "Role", value: "Staff ML Engineer" },
      { key: "location", label: "Location", value: "Bay Area" },
    ],
    emailStrategyId: STRATEGY_ID,
    threadIds: [THREAD_ID],
    emailStrategy: buildFixtureStrategy(),
    contacts: [
      {
        id: CONTACT_ID,
        campaignId: CAMPAIGN_ID,
        name: "Linus Chen",
        email: "linus@example.com",
        status: "ready",
        profile: [
          { key: "company", label: "Company", value: "Acme AI" },
          { key: "skills", label: "Skills", value: ["PyTorch", "CUDA"] },
        ],
        createdAt: "2026-12-17T08:00:00.000Z",
        updatedAt: "2026-12-17T08:00:00.000Z",
      },
    ],
    emails: [],
    counts: {
      totalContacts: 1,
      readyContacts: 1,
      contactedContacts: 0,
      repliedContacts: 0,
      meetingContacts: 0,
      draftEmails: 0,
      queuedEmails: 0,
      sentEmails: 0,
      repliedEmails: 0,
    },
    createdAt: "2026-12-17T08:00:00.000Z",
    updatedAt: "2026-12-17T08:00:00.000Z",
  };
}

test("PeopleFormCard validates required fields, supports multi_select/custom/tags, and locks after confirm", async () => {
  seedMockPeopleForm(buildFixtureForm());
  const formUrl = peopleFormRefUrl(ORIGIN, FORM_ID).toString();
  installMessageExperienceChat({
    threadId: THREAD_ID,
    chatEvents: [
      {
        id: "evt-form-1",
        role: "assistant",
        content: `Please confirm your criteria:\n\n${formUrl}`,
        runId: "d0000000-0000-4000-a000-00000000ca01",
        seqId: 1,
        createdAt: "2026-12-17T09:00:00.000Z",
      },
    ],
  });

  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PeopleCampaign]: true },
  });

  const card = await screen.findByTestId("people-form-card");
  expect(within(card).getByText("Clarify hiring criteria")).toBeInTheDocument();

  // Submitting before filling required "Target role" shows validation error
  const confirmButton = queryAllByRoleFast("button", card).find((btn) => {
    return btn.textContent?.includes("Confirm search criteria");
  }) as HTMLElement;
  click(confirmButton);
  await expect(
    within(card).findByText("Please fill in Target role before confirming."),
  ).resolves.toBeInTheDocument();

  // Fill text input, select multi_select option, and add custom tag
  const roleInput = within(card).getByLabelText(/Target role/);
  await userEvent.type(roleInput, "Staff Inference Engineer");
  click(within(card).getByText("San Francisco"));

  const tagsInput = within(card).getByLabelText("Must-have skills");
  await userEvent.type(tagsInput, "Triton{Enter}");

  click(confirmButton);

  // Transitions into locked confirmed summary state
  await expect(
    within(card).findByText("Confirmed"),
  ).resolves.toBeInTheDocument();
  expect(
    within(card).getByText("Staff Inference Engineer"),
  ).toBeInTheDocument();
  expect(within(card).getByText("PyTorch, Triton")).toBeInTheDocument();
});

test("CampaignShortlistCard displays shortlist preview and supports quick status transition", async () => {
  seedMockCampaign(buildFixtureCampaign());
  const campaignUrl = campaignRefUrl(ORIGIN, CAMPAIGN_ID).toString();
  installMessageExperienceChat({
    threadId: THREAD_ID,
    chatEvents: [
      {
        id: "evt-shortlist-1",
        role: "assistant",
        content: `Here is your shortlist:\n\n${campaignUrl}`,
        runId: "d0000000-0000-4000-a000-00000000ca02",
        seqId: 1,
        createdAt: "2026-12-17T09:00:00.000Z",
      },
    ],
  });

  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PeopleCampaign]: true },
  });

  const card = await screen.findByTestId("campaign-shortlist-card");
  expect(within(card).getByText("Q4 Staff AI Engineers")).toBeInTheDocument();
  expect(within(card).getByText("Linus Chen")).toBeInTheDocument();
  expect(within(card).getByText("Open campaign")).toBeInTheDocument();

  const transitionButton = queryAllByRoleFast("button", card).find((btn) => {
    return btn.textContent?.includes("Move to Draft");
  }) as HTMLElement;
  click(transitionButton);

  await waitFor(() => {
    expect(within(card).getByText("Draft")).toBeInTheDocument();
  });
});

test("CampaignEmailStrategyCard edits followUpDays and template and saves via updateEmailStrategy", async () => {
  const strategy = buildFixtureStrategy();
  seedMockCampaignSenderConnectors([strategy.sender!], CONNECTOR_ID);
  seedMockCampaignEmailStrategy(strategy);

  let savedStrategyKey: string | undefined;
  let savedFollowUpDays: number[] | undefined;
  context.mocks.api(
    campaignContract.updateEmailStrategy,
    ({ body, respond }) => {
      savedStrategyKey = body.strategy;
      savedFollowUpDays = body.followUpDays;
      const updated: CampaignEmailStrategy = {
        ...strategy,
        strategy: body.strategy ?? strategy.strategy,
        followUpDays: body.followUpDays ?? strategy.followUpDays,
        templates: body.templates ?? strategy.templates,
        updatedAt: "2026-12-17T09:05:00.000Z",
      };
      return respond(200, {
        strategyId: updated.id,
        strategyUrl: campaignEmailStrategyRefUrl(ORIGIN, updated.id).toString(),
        emailStrategy: updated,
      });
    },
  );

  const strategyUrl = campaignEmailStrategyRefUrl(
    ORIGIN,
    STRATEGY_ID,
  ).toString();
  installMessageExperienceChat({
    threadId: THREAD_ID,
    chatEvents: [
      {
        id: "evt-strategy-1",
        role: "assistant",
        content: `Review your outreach strategy:\n\n${strategyUrl}`,
        runId: "d0000000-0000-4000-a000-00000000ca03",
        seqId: 1,
        createdAt: "2026-12-17T09:00:00.000Z",
      },
    ],
  });

  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PeopleCampaign]: true },
  });

  const card = await screen.findByTestId("campaign-email-strategy-card");
  expect(within(card).getByText("Direct outreach")).toBeInTheDocument();
  expect(within(card).getByText("Recommended")).toBeInTheDocument();

  // Switch to Warm intro template and add follow-up day 14
  click(within(card).getByText("Warm intro"));
  const addDayInput = within(card).getByLabelText("Days");
  await userEvent.type(addDayInput, "14");
  click(within(card).getByText("Add"));

  const saveButton = queryAllByRoleFast("button", card).find((btn) => {
    return btn.textContent?.includes("Save strategy");
  }) as HTMLElement;
  click(saveButton);

  await waitFor(() => {
    expect(savedStrategyKey).toBe("warm");
    expect(savedFollowUpDays).toStrictEqual([3, 7, 14]);
  });
});

test("Campaign cards degrade to plain links with zero API calls when PeopleCampaign switch is OFF", async () => {
  let apiCalls = 0;
  context.mocks.api(campaignContract.getForm, ({ respond }) => {
    apiCalls += 1;
    return respond(403, { error: { code: "FORBIDDEN", message: "off" } });
  });
  context.mocks.api(campaignContract.getCampaign, ({ respond }) => {
    apiCalls += 1;
    return respond(403, { error: { code: "FORBIDDEN", message: "off" } });
  });
  context.mocks.api(campaignContract.getEmailStrategy, ({ respond }) => {
    apiCalls += 1;
    return respond(403, { error: { code: "FORBIDDEN", message: "off" } });
  });

  const formUrl = peopleFormRefUrl(ORIGIN, FORM_ID).toString();
  const campaignUrl = campaignRefUrl(ORIGIN, CAMPAIGN_ID).toString();
  const strategyUrl = campaignEmailStrategyRefUrl(
    ORIGIN,
    STRATEGY_ID,
  ).toString();

  installMessageExperienceChat({
    threadId: THREAD_ID,
    chatEvents: [
      {
        id: "evt-off-1",
        role: "assistant",
        content: `${formUrl}\n\n${campaignUrl}\n\n${strategyUrl}`,
        runId: "d0000000-0000-4000-a000-00000000ca04",
        seqId: 1,
        createdAt: "2026-12-17T09:00:00.000Z",
      },
    ],
  });

  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.PeopleCampaign]: false },
  });

  await expect(screen.findByText(formUrl)).resolves.toBeInTheDocument();
  expect(screen.getByText(campaignUrl)).toBeInTheDocument();
  expect(screen.getByText(strategyUrl)).toBeInTheDocument();
  expect(screen.queryByTestId("people-form-card")).not.toBeInTheDocument();
  expect(
    screen.queryByTestId("campaign-shortlist-card"),
  ).not.toBeInTheDocument();
  expect(
    screen.queryByTestId("campaign-email-strategy-card"),
  ).not.toBeInTheDocument();
  expect(apiCalls).toBe(0);
});

test("Shared thread rich content leaves campaign URLs as static links without attaching private card refs", async () => {
  const formUrl = peopleFormRefUrl(ORIGIN, FORM_ID).toString();
  const campaignUrl = campaignRefUrl(ORIGIN, CAMPAIGN_ID).toString();
  const strategyUrl = campaignEmailStrategyRefUrl(
    ORIGIN,
    STRATEGY_ID,
  ).toString();

  const viewer = createPublicArtifactPreviewSignals();
  const rich = createSharedThreadRichContentSignals(
    [
      {
        messageIndex: 0,
        role: "assistant",
        content: `Links:\n\n${formUrl}\n\n${campaignUrl}\n\n${strategyUrl}`,
      },
    ],
    viewer,
  );

  const trees = await context.store.get(rich.trees$);
  const tree = trees.get(0);
  expect(tree).toBeDefined();
  expect(JSON.stringify(tree)).not.toContain('"people-form"');
  expect(JSON.stringify(tree)).not.toContain('"campaign-shortlist"');
  expect(JSON.stringify(tree)).not.toContain('"campaign-email-strategy"');
  expect(JSON.stringify(tree)).toContain(formUrl);
});
