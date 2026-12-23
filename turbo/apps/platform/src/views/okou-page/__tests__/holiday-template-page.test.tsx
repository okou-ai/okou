import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

async function start(enabled: boolean, templatePages = false) {
  await setupPage({
    context,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.HolidayTemplates]: enabled,
      [FeatureSwitchKey.PresentationTemplatePage]: templatePages,
      [FeatureSwitchKey.ComposerWebsiteCategories]: templatePages,
    },
  });
  return screen.findByRole("region", { name: "Create" });
}

test("Create still opens the regular Website shelf with holiday templates off", async () => {
  const card = await start(false);
  expect(queryAction("button", "Holiday templates", card)).toBeNull();
  click(await findAction("button", "Website", card));
  await findAction("button", "Use template Blueprint Grid");
});

test("the empty holiday page keeps the draft and closes back to Create", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, { ...catalog, websites: [] });
  });
  const card = await start(true);
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Include the office hours.");
  click(await findAction("button", "Holiday templates", card));
  const page = await screen.findByRole("region", { name: "Holiday templates" });
  await within(page).findByText(/Holiday templates are coming soon/);
  click(await findAction("button", "All capabilities", page));
  await screen.findByRole("region", { name: "Create" });
  expect(editor).toHaveTextContent("Include the office hours.");
});

function serveHolidayWebsite() {
  const catalog = buildBuiltinTemplatesResponse();
  const [site] = catalog.websites;
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, {
      ...catalog,
      websites: [
        site,
        {
          ...site,
          id: "website-template:holiday-dinner",
          templateId: "template:holiday-dinner",
          slug: "holiday-dinner",
          title: "Dinner invitation",
        },
      ],
    });
  });
  return site;
}

test("holiday websites can be searched, previewed and applied without changing the ordinary shelf", async () => {
  const site = serveHolidayWebsite();
  const card = await start(true);
  const editor = await screen.findByLabelText("Message");
  click(await findAction("button", "Holiday templates", card));
  const page = await screen.findByRole("region", { name: "Holiday templates" });
  const search = await within(page).findByLabelText("Search templates");
  expect(queryAction("button", site.title, page)).toBeNull();
  await fill(search, "missing");
  await within(page).findByText("No matching templates");
  await fill(search, "dinner");
  click(await findAction("button", "Dinner invitation", page));
  const preview = await screen.findByRole("dialog");
  expect(editor).not.toHaveTextContent("Dinner invitation");
  click(await findAction("button", "Use this template", preview));
  await waitFor(() => {
    expect(editor).toHaveTextContent("Dinner invitation");
  });
  click(await findAction("button", "All capabilities", page));
  click(await findAction("button", "Website"));
  await findAction("button", "Use template " + site.title);
});

test("the holiday page stays separate from the full Website examples page", async () => {
  serveHolidayWebsite();
  const card = await start(true, true);
  click(await findAction("button", "Holiday templates", card));
  const page = await screen.findByRole("region", { name: "Holiday templates" });
  await fill(await within(page).findByLabelText("Search templates"), "dinner");
  click(await findAction("button", "Use template Dinner invitation", page));
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    expect(editor).toHaveTextContent("Dinner invitation");
  });
  click(await findAction("button", "All capabilities", page));
  click(await findAction("button", "Website"));
  await expect(screen.findByLabelText("Search examples")).resolves.toHaveValue(
    "",
  );
  expect(page).not.toBeInTheDocument();
});
