import { instructionsContract } from "@okouai/api-contracts/contracts/instructions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "../sidebar-breakpoint.ts";
import { accountWithAllModelProviders } from "./chat-account-model-fixture.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import {
  closeModelPanel,
  findModelOption,
  openModelPanel,
} from "./chat-model-panel-test-helpers.ts";

const context = testContext();
const INSTRUCTIONS = "Reply with short bullet points and cite sources.";

test("With portraits hidden, the greeting follows the composer model and still opens My Okou", async () => {
  accountWithAllModelProviders(context);
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.HideChatReplyAvatar]: true },
  });
  const avatar = await findFastControl("button", "My Okou");
  await waitFor(() => {
    expect(avatar.querySelector("img")?.src).toContain("/openai-");
  });
  const panel = await openModelPanel("GPT 5.6 Luna");
  for (const name of ["Claude Sonnet 5", "Gemini 4 Neon", "Okou"]) {
    const option = await findModelOption(name, panel);
    const logo = option.querySelector("img")!.src;
    click(option);
    await waitFor(() => {
      expect(avatar.querySelector("img")?.src).toBe(logo);
    });
  }
  await closeModelPanel();
  click(avatar);
  await expect(
    screen.findByRole("dialog", { name: "Settings" }),
  ).resolves.toBeInTheDocument();
});

test("The home avatar opens My Okou settings", async () => {
  context.mocks.browser.matchMedia((query) => {
    return [SIDEBAR_DESKTOP_MEDIA_QUERY, "(min-width: 1280px)"].includes(query);
  });
  context.mocks.api(instructionsContract.get, ({ respond }) => {
    return respond(200, {
      orgId: "org_default",
      userId: "test-user-123",
      content: INSTRUCTIONS,
      updatedAt: "2026-11-21T09:00:00.000Z",
      version: "instructions-v4",
    });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.HideChatReplyAvatar]: false },
  });
  const avatar = await findFastControl("button", "My Okou");

  expect(avatar.querySelector("img")?.src).toContain("/okou-avatar/");
  click(avatar);

  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click(await findFastControl("tab", "Instructions", settings));
  await expect(
    within(settings).findByText(INSTRUCTIONS),
  ).resolves.toBeInTheDocument();
  expect(settings).toHaveTextContent(
    "Used the next time Okou starts working. Work in progress won’t change.",
  );

  await userEvent.keyboard("{Escape}");

  await waitFor(() => {
    expect(settings).not.toBeInTheDocument();
  });
  expect(window.location.pathname).toBe("/");
  await expect(
    findFastControl("button", "My Okou"),
  ).resolves.toBeInTheDocument();
});
