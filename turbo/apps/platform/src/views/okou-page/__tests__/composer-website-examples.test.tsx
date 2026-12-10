import { screen, waitFor, within } from "@testing-library/react";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { getNamedButton } from "./chat-attachment-test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  createTemplateGalleryHelpers,
  expectInlineTemplate,
} from "./chat-composer-template-gallery-test-helpers.ts";

const context = testContext();
const { mockTemplateChat } = createTemplateGalleryHelpers(context);

async function setupWebsitePage() {
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ComposerWebsiteExamples]: true },
  });
}

async function openWebsite() {
  await clickComposerAddMenuItem("Create");
  // While Website is the composer's task, Create returns straight to its
  // examples, whose purposes stand in for the type tabs.
  const examples = screen.queryByRole("region", { name: "Website examples" });
  if (examples) {
    return examples;
  }
  const types = await screen.findByRole("radiogroup", { name: "Create" });
  const website = await findAction("radio", "Website", types);
  if (website.getAttribute("aria-checked") !== "true") {
    click(website);
  }
  return await screen.findByRole("region", { name: "Website examples" });
}

test("the purpose filters use the catalog's covers, full previews and template IDs", async () => {
  const chat = mockTemplateChat();
  const { websites } = buildBuiltinTemplatesResponse();
  const court = websites.find((item) => {
    return item.slug === "blueprint-grid";
  })!;
  await setupWebsitePage();
  const editor = await findComposerEditor();
  await fill(editor, "Make it bilingual.");
  const gallery = await openWebsite();
  await within(gallery).findByText("Court and lesson booking");
  // The purposes, the search and the close control take the tray's top edge
  // in place of the capability and type tabs.
  expect(
    within(gallery).getByRole("tablist", { name: "Website purpose" }),
  ).toBeVisible();
  expect(getNamedButton("All capabilities", gallery)).toBeVisible();
  expect(
    screen.queryByRole("radiogroup", { name: "Create" }),
  ).not.toBeInTheDocument();
  expect(
    screen.queryByRole("tablist", { name: "Explore Okou capabilities" }),
  ).not.toBeInTheDocument();
  expect(within(gallery).queryByText(court.title)).not.toBeInTheDocument();
  expect(
    Array.from(gallery.querySelectorAll("img"), (image) => {
      return image.getAttribute("src");
    }),
  ).toStrictEqual(
    websites.map((item) => {
      return r2ImageTransformUrl(item.previewImageUrl, {
        width: 416,
        height: 234,
      });
    }),
  );
  const search = within(gallery).getByLabelText("Search examples");
  click(await findAction("tab", "Booking", gallery));
  expect(
    within(gallery).queryByText("Enterprise software demo"),
  ).not.toBeInTheDocument();
  await fill(search, "Coastal Hotel");
  await expect(
    within(gallery).findByText("No matching examples"),
  ).resolves.toBeVisible();
  click(getNamedButton("Show all examples", gallery));
  await fill(search, "Blueprint Grid");
  click(
    await within(gallery).findByLabelText(`Preview template ${court.title}`),
  );
  const modal = await screen.findByRole("dialog");
  const preview = within(modal).getByTitle(
    `${court.title} website full preview`,
  );
  expect(preview).toHaveAttribute("src", court.previewUrl);
  expect(preview).toHaveAttribute("sandbox", "allow-same-origin allow-scripts");
  expect(editor).toHaveTextContent(/^Make it bilingual\.$/);
  click(getNamedButton("Use this example", modal));
  await expectInlineTemplate(court.title);
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(editor).toHaveTextContent("book a court");
    expect(editor).toHaveTextContent("Make it bilingual.");
  });
  expect(chat.sentMessages).toHaveLength(0);
  click(getNamedButton("Send"));
  await waitFor(() => {
    expect(chat.selectedTemplates).toStrictEqual([
      { type: "website", selection: { websiteTemplateId: court.id } },
    ]);
  });
});

test("switching examples updates the suggested template and brief while retaining personal text", async () => {
  const chat = mockTemplateChat();
  await setupWebsitePage();
  const editor = await findComposerEditor();
  await fill(editor, "My own brief.");
  click(await findAction("button", "Shop a collection", await openWebsite()));
  await expectInlineTemplate("Gallery Wall");
  click(
    await findAction("button", "Brand studio consulting", await openWebsite()),
  );
  await expectInlineTemplate("Dot Matrix");
  expect(editor).toHaveTextContent("book a call");
  expect(editor).not.toHaveTextContent("Gallery Wall");
  expect(editor).not.toHaveTextContent("browse the collection");
  expect(editor).toHaveTextContent("My own brief.");
  expect(chat.sentMessages).toHaveLength(0);
  click(getNamedButton("Send"));
  await waitFor(() => {
    expect(chat.selectedTemplates).toStrictEqual([
      {
        type: "website",
        selection: { websiteTemplateId: "website-template:dot-matrix" },
      },
    ]);
  });
});

test("a new catalog entry is visible and selectable before it has localized example copy", async () => {
  const chat = mockTemplateChat();
  const payload = buildBuiltinTemplatesResponse();
  const source = payload.websites[0]!;
  const item = {
    ...source,
    id: "website-template:future",
    slug: "future",
    title: "Future catalog entry",
  };
  const gate = context.mocks.deferred<void>();
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    await gate.promise;
    return respond(200, { ...payload, websites: [item] });
  });
  await setupWebsitePage();
  const gallery = await openWebsite();
  expect(gallery).toHaveAttribute("aria-busy", "true");
  gate.resolve();
  click(await findAction("button", item.title, gallery));
  await expectInlineTemplate(item.title);
  click(getNamedButton("Send"));
  await waitFor(() => {
    expect(chat.selectedTemplates).toStrictEqual([
      { type: "website", selection: { websiteTemplateId: item.id } },
    ]);
  });
});

test("Create opens on its type tabs once Website is no longer the composer's task", async () => {
  mockTemplateChat();
  await setupWebsitePage();
  await openWebsite();
  // Research keeps Website as Create's last type, but Create returns to its
  // type tabs rather than to a tray without them.
  await clickComposerAddMenuItem("Research");
  await screen.findByRole("tablist", { name: "Explore Okou capabilities" });
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("radiogroup", { name: "Create" });
  await expect(
    findAction("radio", "Presentation", types),
  ).resolves.toHaveAttribute("aria-checked", "true");
});
