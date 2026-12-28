import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { expectInlineTemplate } from "./chat-composer-template-gallery-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

async function start(enabled: boolean) {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ChallengeTemplates]: enabled,
      [FeatureSwitchKey.ComposerWebsiteCategories]: true,
      [FeatureSwitchKey.HolidayTemplates]: false,
      [FeatureSwitchKey.NewYear]: false,
    },
  });
  return screen.findByRole("region", { name: "Create" });
}

test("with challenge templates off, Create still offers regular websites", async () => {
  const card = await start(false);
  expect(queryAction("button", "Challenge templates", card)).toBeNull();
  click(await findAction("button", "Website", card));
  const gallery = await screen.findByRole("region", {
    name: "Website examples",
  });
  click(
    await findAction(
      "button",
      "Use template Court and lesson booking",
      gallery,
    ),
  );
  await expectInlineTemplate("Blueprint Grid");
});

test("the challenge collection opens on demand without replacing a chat draft", async () => {
  const card = await start(true);
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Invite our local founders.");
  const entry = await findAction("button", "Challenge templates", card);
  expect(screen.queryByTitle("Challenge templates")).toBeNull();
  click(entry);
  const dialog = await screen.findByRole("dialog", {
    name: "Challenge templates",
  });
  const studio = within(dialog).getByTitle("Challenge templates");
  expect(studio).toHaveAttribute(
    "src",
    expect.stringMatching(
      /\/platform\/views\/okou-page\/assets\/challenge-studio-[a-f0-9]+\/index\.html$/u,
    ),
  );
  expect(studio).toHaveAttribute("sandbox", "allow-scripts allow-downloads");
  expect(studio).toHaveAttribute("referrerpolicy", "no-referrer");
  click(await findAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("Invite our local founders.");
});
