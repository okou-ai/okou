import { screen, waitFor, within } from "@testing-library/react";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { getNamedButton } from "./chat-attachment-test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { createTemplateGalleryHelpers } from "./chat-composer-template-gallery-test-helpers.ts";

const context = testContext();
const { mockTemplateChat } = createTemplateGalleryHelpers(context);

test("filter, search and try a website example from its preview without sending", async () => {
  const chat = mockTemplateChat();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerWebsiteExamples]: true },
  });
  const editor = await findComposerEditor();
  await fill(editor, "Make it bilingual.");
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("radiogroup", { name: "Create" });
  click(await findAction("radio", "Website", types));
  const gallery = await screen.findByRole("region", {
    name: "Website examples",
  });
  const search = within(gallery).getByLabelText("Search website examples");
  click(await findAction("radio", "Booking", gallery));
  expect(
    within(gallery).queryByText("Handmade ceramics shop"),
  ).not.toBeInTheDocument();
  await fill(search, "headphone");
  await expect(
    within(gallery).findByText("No matching examples"),
  ).resolves.toBeVisible();
  click(getNamedButton("Show all examples", gallery));
  await fill(search, "tennis");
  click(
    await within(gallery).findByLabelText(
      "Preview template Tennis club court booking",
    ),
  );
  const modal = await screen.findByRole("dialog");
  expect(
    within(modal).getByTitle("Tennis club court booking website full preview"),
  ).toHaveAttribute(
    "src",
    expect.stringContaining("/website-examples/v1/index.html?id=court"),
  );
  expect(editor).not.toHaveTextContent("clay-court photos");
  click(getNamedButton("Use this example", modal));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(
      screen.queryByLabelText("Search website examples"),
    ).not.toBeInTheDocument();
    expect(editor).toHaveTextContent("Make it bilingual.");
    expect(editor).toHaveTextContent("clay-court photos");
  });
  expect(chat.sentMessages).toHaveLength(0);
  click(getNamedButton("Send"));
  await waitFor(() => {
    const sent = chat.sentMessages[0]?.parts
      .flatMap((part) => {
        return part.type === "text" ? [part.text] : [];
      })
      .join(" ");
    expect(sent).toContain("Make it bilingual.");
    expect(sent).toContain("reserve a court");
  });
});

test("picking another website example replaces the last suggested brief and retains the user's text", async () => {
  mockTemplateChat();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerWebsiteExamples]: true },
  });
  const editor = await findComposerEditor();
  await fill(editor, "My own brief.");
  async function openWebsite() {
    await clickComposerAddMenuItem("Create");
    const types = await screen.findByRole("radiogroup", { name: "Create" });
    const website = await findAction("radio", "Website", types);
    if (website.getAttribute("aria-checked") !== "true") {
      click(website);
    }
    return await screen.findByRole("region", { name: "Website examples" });
  }
  click(getNamedButton("Handmade ceramics shop", await openWebsite()));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("pick a glaze");
  });
  click(getNamedButton("Weekend packing checklist", await openWebsite()));
  await waitFor(() => {
    return expect(editor).toHaveTextContent("packing progress");
  });
  expect(editor).not.toHaveTextContent("pick a glaze");
  expect(editor).toHaveTextContent("My own brief.");
});
