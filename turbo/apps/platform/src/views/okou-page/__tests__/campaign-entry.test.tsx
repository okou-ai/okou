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

test("with Campaign off, Create still offers regular websites", async () => {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.ChallengeTemplates]: false,
    },
  });
  const card = await screen.findByRole("region", { name: "Create" });
  expect(queryAction("button", "Campaign", card)).toBeNull();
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

test("Create offers Campaign by default and opening it preserves the chat draft", async () => {
  await setupPage({ context, path: "/" });
  const card = await screen.findByRole("region", { name: "Create" });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Invite our local founders.");
  const entry = await findAction("button", "Campaign", card);
  expect(screen.queryByTitle("Campaign")).toBeNull();
  click(entry);
  const dialog = await screen.findByRole("dialog", { name: "Campaign" });
  const studio = within(dialog).getByTitle("Campaign");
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
