// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cleanup, screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { mockOnboardingDraft } from "../../../__tests__/mock-onboarding-draft.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";

const context = testContext();
const path = "/onboarding?flow=developer";

function newcomer() {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
}

test("developer onboarding opens Home after choosing Okou, even with an unfinished standard draft", async () => {
  newcomer();
  mockOnboardingDraft(context, {
    step: "slack",
    answers: {
      industry: null,
      experienced: null,
      provider: null,
      startingPromptDraft: "",
      startingPromptKey: "",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  });
  await setupPage({ context, path });
  click(await screen.findByText("Start with Okou"));
  expect(screen.queryAllByRole("progressbar", { hidden: true })).toHaveLength(
    0,
  );
  click(await findAction("button", "Continue"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("developer onboarding keeps the optional Claude Code import through Back and refresh", async () => {
  newcomer();
  const saved = mockOnboardingDraft(context);
  const events = context.mocks.posthog().events;
  await setupPage({ context, path });
  click(await screen.findByText("Claude Code"));
  click(await findAction("button", "Continue"));
  await screen.findByLabelText("Skill import prompt");
  expect(screen.queryAllByRole("progressbar", { hidden: true })).toHaveLength(
    0,
  );
  expect(events).toContainEqual(
    expect.objectContaining({
      name: "Onboarding: StepViewed",
      properties: expect.objectContaining({
        flow: "developer",
        step_key: "skills",
        step_index: 1,
        step_count: 2,
      }),
    }),
  );
  click(await findAction("button", "Back"));
  await expect(
    screen.findByRole("radio", { name: /Claude Code/ }),
  ).resolves.toBeChecked();
  click(await findAction("button", "Continue"));
  await screen.findByLabelText("Skill import prompt");
  await waitFor(() => {
    return expect(saved()?.step).toBe("skills");
  });
  const url = location.pathname + location.search;
  cleanup();
  await setupPage({ context: createTestRuntime(context), path: url });
  await expect(
    screen.findByLabelText("Skill import prompt"),
  ).resolves.toHaveTextContent("~/.claude/skills/");
  click(await findAction("button", "Not now"));
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("returning developers go straight to Home", async () => {
  await setupPage({ context, path });
  await screen.findByRole("textbox", { name: "Message" });
  expect(location.pathname + location.search).toBe("/");
});

test("the disabled developer switch keeps the standard onboarding entry", async () => {
  newcomer();
  await setupPage({
    context,
    path,
    featureSwitches: { [FeatureSwitchKey.DeveloperOnboarding]: false },
  });
  await expect(
    screen.findByRole("heading", { name: "What kind of work do you do?" }),
  ).resolves.toBeInTheDocument();
  expect(screen.getAllByLabelText("Step 1 of 6").length).toBeGreaterThan(0);
});
