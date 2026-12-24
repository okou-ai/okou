// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { expect, test } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { integrationsTelegramContract } from "@okouai/api-contracts/contracts/integrations-telegram";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  mockSlack,
  mockTeams,
} from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  authorizationService,
  browserPeer,
  harbor,
} from "../../okou-page/__tests__/discord-consent-fixtures.ts";
import {
  onboardingOAuth,
  connectedGmailSource,
  mockOnboardingConnectorCatalog,
} from "./onboarding-catalog-test-helpers.ts";
import {
  receiveFirstChat,
  findSentPrompt,
} from "./onboarding-first-chat-test-helpers.ts";
const context = testContext();
test("onboarding-sources-first-telemetry-002 reports the owner's three page views and selected starting experience", async () => {
  const events = context.mocks.posthog().events;
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  mockOnboardingConnectorCatalog(context, [connectedGmailSource()]);
  await setupPage({ context, path: "/onboarding" });
  click(await screen.findByText("Marketing & content"));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Connect a work tool" });
  const next = await findAction("button", "Continue");
  await waitFor(() => {
    return expect(next).toBeEnabled();
  });
  click(next);
  click(await screen.findByText("Start with Okou"));
  click(await findAction("button", "Continue"));
  await screen.findByRole("heading", { name: "Keep Okou a message away" });
  for (const [step, index] of [
    ["industry", 0],
    ["sources", 1],
    ["experience", 2],
  ] as const) {
    expect(events).toContainEqual(
      expect.objectContaining({
        name: "Onboarding: StepViewed",
        properties: expect.objectContaining({
          flow: "source_first",
          is_owner: true,
          step_key: step,
          step_index: index,
          step_count: 6,
        }),
      }),
    );
  }
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: IndustrySelected",
      properties: expect.objectContaining({
        is_owner: true,
        industry: "marketing",
      }),
    }),
  );
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: ExperienceAnswered",
      properties: expect.objectContaining({
        is_owner: true,
        experienced: false,
        provider: "none",
      }),
    }),
  );
});
test("onboarding-sources-first-telemetry-005 records only edit metadata when starting the weekly summary", async () => {
  const events = context.mocks.posthog().events;
  const sent = receiveFirstChat(context);
  const text = "Summarise last week for me";
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  await setupPage({ context, path: "/onboarding/ready" });
  await fill(await screen.findByLabelText("Your first task"), text);
  click(await findAction("button", "Start my first task"));
  expect((await sent).prompt).toBe(text);
  await expect(findSentPrompt(text)).resolves.toBeVisible();
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: Completed",
      properties: expect.objectContaining({
        flow: "source_first",
        skill_import: "not_offered",
        step_key: "ready",
      }),
    }),
  );
  for (const event of ["PromptEdited", "StartClicked"]) {
    expect(events).toContainEqual(
      expect.objectContaining({
        name: "Onboarding: " + event,
        properties: expect.objectContaining({
          is_owner: true,
          step_key: "ready",
          prompt_edited: true,
          prompt_length: text.length,
        }),
      }),
    );
  }
  expect(JSON.stringify(events)).not.toContain(text);
});
test("onboarding-sources-first-telemetry-003 opening Notion authorization from the grid reports the connected owner's account", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
  const events = context.mocks.posthog().events;
  const auth = onboardingOAuth(context, "notion", "Notion");
  await setupPage({ context, path: "/onboarding/sources" });
  click(await findAction("button", "Connect Notion"));
  await expect(auth.started).resolves.toStrictEqual({
    slug: "notion",
    intent: "add",
  });
  await waitFor(() => {
    return expect(auth.popup.location.href).toBe(auth.url);
  });
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  auth.authorize();
  await expect(
    screen.findByText("Connected", { exact: true }),
  ).resolves.toBeVisible();
  await expect(findAction("button", "Continue")).resolves.toBeEnabled();
  for (const name of ["SourceConnectStarted", "SourceConnected"]) {
    expect(events).toContainEqual(
      expect.objectContaining({
        name: "Onboarding: " + name,
        properties: expect.objectContaining({
          source_origin: "grid",
          connector_slug: "notion",
          step_key: "sources",
          is_owner: true,
        }),
      }),
    );
  }
});
test("onboarding-sources-first-telemetry-006 clicking Telegram and Discord records channel clicks before authorization", async () => {
  const events = context.mocks.posthog().events;
  context.mocks.data.onboardingStatus({
    isAdmin: true,
    needsOnboarding: true,
    onboardingComplete: false,
  });
  mockSlack(context);
  mockTeams(context);
  const service = authorizationService(context, {}, { isAdmin: true });
  context.mocks.api(
    integrationsTelegramContract.getLinkStatus,
    ({ respond }) => {
      return respond(200, {
        linked: false,
        readinessError: "bot_not_configured",
      });
    },
  );
  context.mocks.browser.open(browserPeer(context));
  await setupPage({ context, path: "/onboarding/slack", auth: harbor.auth });
  const discordButton = await findAction("button", "Discord");
  await waitFor(() => {
    return expect(discordButton).toBeEnabled();
  });
  click(discordButton);
  await service.checking.promise;
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: ChannelClicked",
      properties: expect.objectContaining({
        channel: "discord",
        added: true,
        step_key: "slack",
        is_owner: true,
      }),
    }),
  );
  service.approve();
  service.release.resolve();
  await waitFor(() => {
    expect(screen.getByText("Discord").closest("button")).toHaveTextContent(
      "Added",
    );
  });
  const telegramButton = await findAction("button", "Telegram");
  expect(telegramButton).toBeEnabled();
  click(telegramButton);
  await screen.findByText(
    "Telegram connection is not configured yet. Please contact support.",
  );
  await screen.findByText(
    "This attempt did not confirm a connection. Check your current status before trying again.",
  );
  expect(telegramButton).toBeEnabled();
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: ChannelClicked",
      properties: expect.objectContaining({
        channel: "telegram",
        added: true,
        step_key: "slack",
        is_owner: true,
      }),
    }),
  );
});
