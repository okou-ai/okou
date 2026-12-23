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
  expect(queryAction("button", "Christmas Studio", card)).toBeNull();
  click(await findAction("button", "Website", card));
  await findAction("button", "Use template Blueprint Grid");
});

test("the studio shows its featured sites and opens a single card editor without catalog websites", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, { ...catalog, websites: [] });
  });
  const card = await start(true);
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Include the office hours.");
  click(await findAction("button", "Christmas Studio", card));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  await findAction("button", "Christmas photo booth", page);
  await findAction("button", "Snow together", page);
  await findAction("button", "Aurora mirrors", page);
  await findAction("button", "Starlit tree", page);
  await findAction("button", "Wish fireworks", page);
  click(await findAction("button", "Make a card · Kitten Post", page));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByTitle("Kitten Post")).toHaveAttribute(
    "src",
    expect.stringContaining("post/index.html?card=21"),
  );
  expect(queryAction("button", "Use this template", dialog)).toBeNull();
  click(await findAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  click(await findAction("button", "All capabilities", page));
  await screen.findByRole("region", { name: "Create" });
  expect(editor).toHaveTextContent("Include the office hours.");
});

test("a gesture-enabled site keeps its own preview and request after filtering", async () => {
  const home = await start(true);
  click(await findAction("button", "Christmas Studio", home));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  await fill(
    await within(page).findByLabelText("Search templates"),
    "fireworks",
  );
  expect(queryAction("button", "Starlit tree", page)).toBeNull();
  click(await findAction("button", "Wish fireworks", page));
  const dialog = await screen.findByRole("dialog");
  expect(within(dialog).getByTitle("Wish fireworks")).toHaveAttribute(
    "allow",
    expect.stringContaining("camera 'src'"),
  );
  click(await findAction("button", "Use example", dialog));
  click(await findAction("button", "Add to chat", dialog));
  const editor = await screen.findByLabelText("Message");
  await waitFor(() => {
    expect(editor).toHaveTextContent("fireworks/index.html");
  });
  expect(editor).toHaveTextContent("countdown");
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
  click(await findAction("button", "Christmas Studio", card));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  const search = await within(page).findByLabelText("Search templates");
  expect(queryAction("button", site.title, page)).toBeNull();
  await fill(search, "missing");
  await within(page).findByText("No matching templates");
  await fill(search, "dinner");
  click(await findAction("button", "Dinner invitation", page));
  const preview = await screen.findByRole("dialog");
  expect(editor).not.toHaveTextContent("Dinner invitation");
  expect(queryAction("button", "Use this template", preview)).toBeNull();
  await fill(
    await within(preview).findByLabelText("Your request"),
    "Include the location.",
  );
  click(await findAction("button", "Add to chat", preview));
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
  click(await findAction("button", "Christmas Studio", card));
  const page = await screen.findByRole("region", { name: "Christmas Studio" });
  await fill(await within(page).findByLabelText("Search templates"), "dinner");
  click(await findAction("button", "Use template Dinner invitation", page));
  const dialog = await screen.findByRole("dialog");
  click(await findAction("button", "Use example", dialog));
  click(await findAction("button", "Add to chat", dialog));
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

test("each website keeps its own request and adds the selected reference to the existing draft", async () => {
  const home = await start(true);
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "For the team.");
  click(await findAction("button", "Christmas Studio", home));
  click(await findAction("button", "Christmas photo booth"));
  const dialog = await screen.findByRole("dialog");
  const preview = within(dialog).getByTitle("Christmas photo booth");
  await expect(
    findAction("link", "Open website", dialog),
  ).resolves.toHaveAttribute("href", preview.getAttribute("src"));
  click(await findAction("button", "Use example", dialog));
  const request = await within(dialog).findByLabelText("Your request");
  expect(request).toHaveDisplayValue(/wedding/u);
  await fill(request, "Let guests leave a note.");
  click(await findAction("button", "Close", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  click(await findAction("button", "The last train of 2026"));
  const other = await screen.findByRole("dialog");
  await expect(
    within(other).findByLabelText("Your request"),
  ).resolves.toHaveValue("");
  click(await findAction("button", "Close", other));
  await waitFor(() => {
    expect(other).not.toBeInTheDocument();
  });
  expect(editor).toHaveTextContent("For the team.");
  click(await findAction("button", "Use template Christmas photo booth"));
  const reopened = await screen.findByRole("dialog");
  await expect(
    within(reopened).findByLabelText("Your request"),
  ).resolves.toHaveValue("Let guests leave a note.");
  click(await findAction("button", "Add to chat", reopened));
  await waitFor(() => {
    expect(editor).toHaveTextContent("Let guests leave a note.");
  });
  expect(editor).toHaveTextContent("For the team.");
  expect(editor).toHaveTextContent("Christmas photo booth");
  expect(editor).toHaveTextContent("booth/index.html");
});
