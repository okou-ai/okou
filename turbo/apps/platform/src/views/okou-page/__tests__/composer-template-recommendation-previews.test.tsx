import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { findWebsiteTemplateItem } from "@okouai/core/website-template-items";
import { DOCUMENT_TEMPLATE_ITEMS } from "@okouai/core/document-template-items";
import { r2ImageTransformUrl } from "@okouai/core/r2-image-transform";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "@okouai/core/presentation-template-items";
import {
  userTemplatesContract,
  type UserTemplateDetail,
} from "@okouai/api-contracts/contracts/user-templates";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { beforeEach, test, expect } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { mockSmallTemplateCatalog } from "./template-catalog-fixtures.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { createChatRunFixtures } from "./chat-run-test-fixtures.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { captureTemplateSubmission } from "./template-submission-fixtures.ts";
const context = testContext();

beforeEach(() => {
  mockSmallTemplateCatalog(context);
});

const title = "Candy charts";
function servePresentationSlides(slides: number) {
  const item = PRESENTATION_TEMPLATE_PICKER_ITEMS.find((i) => {
    return i.title === title;
  })!;
  const pages = Array.from({ length: slides }, (_, i) => {
    return "<section data-slide><h1>Quarter " + (i + 1) + "</h1></section>";
  }).join("");
  context.mocks.http.get(item.embedUrl, () => {
    return HttpResponse.html("<html><body>" + pages + "</body></html>");
  });
  return item;
}

async function openShelfWithDraft(
  task: "Presentation" | "Document",
  featureSwitches?: Partial<Record<FeatureSwitchKey, boolean>>,
) {
  const submitted = context.mocks.deferred<UserMessageDocument | undefined>();
  createChatRunFixtures(context).installRunChat({
    onSendRequest: (body) => {
      return submitted.resolve(body.userMessage);
    },
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/",
    ...(featureSwitches ? { featureSwitches } : {}),
  });
  const editor = await screen.findByLabelText("Message");
  const explore = await screen.findByRole("group", {
    name: "Explore Okou capabilities",
  });
  const create = within(explore).getByRole("region", { name: "Create" });
  await userEvent.click(await findAction("button", task, create));
  await screen.findByRole("group", { name: `${task} templates` });
  await fill(editor, "Quarterly review");
  return { editor, submitted };
}

function previewControl(name: string) {
  return findAction("button", name);
}

function serveCustomPresentation() {
  const id = crypto.randomUUID();
  const pages = [
    "https://files.example.org/atlas-1.png",
    "https://files.example.org/atlas-2.png",
  ];
  const details: UserTemplateDetail = {
    id,
    title: "Research atlas",
    sourceFilename: "atlas.pptx",
    kind: "presentation",
    coverUrl: pages[0],
    coverHasMorePages: true,
    pageCount: 2,
    visibility: "private",
    ownerUserId: "test-user-123",
    ownerDisplayName: "Workspace member",
    canManage: true,
    createdAt: "2026-06-01T00:00:00Z",
    updatedAt: "2026-06-02T00:00:00Z",
    pageUrls: pages,
    sourceUrl: "https://files.example.org/atlas.pptx",
    previewAssets: [],
  };
  context.mocks.api(userTemplatesContract.list, ({ respond }) => {
    return respond(200, [details]);
  });
  context.mocks.api(userTemplatesContract.get, ({ respond }) => {
    return respond(200, details);
  });
  return details;
}

test("composer-template-recommendation-previews-001 the themed second slide attaches to the existing draft and is sent", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const item = servePresentationSlides(3);
  const { editor, submitted } = await openShelfWithDraft("Presentation");
  await userEvent.click(await previewControl(title));
  const dialog = await screen.findByRole("dialog");
  await userEvent.click(
    await findAction("button", "Preview next slide", dialog),
  );
  await within(dialog).findByText("2 / 3");
  await userEvent.click(await findAction("button", "Deep dive", dialog));
  await expect(
    findAction("button", "Deep dive", dialog),
  ).resolves.toHaveAttribute("aria-pressed", "true");
  expect(editor).toHaveTextContent(/^Quarterly review$/);
  await userEvent.click(
    await findAction("button", "Use this template", dialog),
  );
  await waitFor(() => {
    return expect(editor).toHaveFocus();
  });
  expect(editor).toHaveTextContent("Quarterly review");
  expect(editor).toHaveTextContent(title);
  await userEvent.click(await findAction("button", "Send"));
  expect((await submitted.promise)?.parts).toContainEqual(
    expect.objectContaining({
      type: "template",
      template: {
        type: "presentation",
        selection: expect.objectContaining({
          templateId: item.templateId,
          colorSystemId: "color-system:ocean-deep",
        }),
      },
    }),
  );
});

test("composer-template-recommendation-previews-002 direct previews restore focus on dismissal", async () => {
  servePresentationSlides(2);
  const { editor } = await openShelfWithDraft("Presentation");
  const open = await previewControl(title);
  for (const close of ["Close", "Escape"]) {
    await userEvent.click(open);
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText("1 / 2");
    if (close === "Close") {
      await userEvent.click(await findAction("button", "Close", dialog));
    } else {
      await userEvent.keyboard("{Escape}");
    }
    await waitFor(() => {
      return expect(open).toHaveFocus();
    });
    expect(editor).toHaveTextContent(/^Quarterly review$/);
  }
});

test("composer-template-recommendation-previews-003 the shelf preview is reachable and operable with both keyboard activation keys", async () => {
  servePresentationSlides(2);
  await openShelfWithDraft("Presentation", {
    [FeatureSwitchKey.PresentationTemplatePage]: false,
  });
  const select = await findAction("button", title);
  const colors = await findAction("button", "Color Play · " + title);
  const open = await findAction("button", "Preview template " + title);
  select.focus();
  await userEvent.keyboard("{Tab}");
  expect(colors).toHaveFocus();
  await userEvent.keyboard("{Tab}");
  expect(open).toHaveFocus();
  for (const key of ["{Enter}", "[Space]"]) {
    await userEvent.keyboard(key);
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText("1 / 2");
    await userEvent.keyboard("{Escape}");
    await waitFor(() => {
      return expect(open).toHaveFocus();
    });
  }
});

test("composer-template-recommendation-previews-008 browsing the second custom page keeps the draft until Use and Send", async () => {
  context.mocks.data.userPreferences({ presentationFormat: "html" });
  const item = serveCustomPresentation();
  const { editor, submitted } = await openShelfWithDraft("Presentation");
  const open = await previewControl(item.title);
  await userEvent.click(open);
  let dialog = await screen.findByRole("dialog");
  await expect(
    within(dialog).findByRole("textbox", { name: "Rename template" }),
  ).resolves.toHaveValue(item.title);
  await userEvent.click(
    await findAction("button", "Preview next slide", dialog),
  );
  await waitFor(() => {
    return expect(
      dialog.querySelector('img[src="' + item.pageUrls[1] + '"]'),
    ).toBeVisible();
  });
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    return expect(open).toHaveFocus();
  });
  await userEvent.click(open);
  dialog = await screen.findByRole("dialog");
  await userEvent.click(
    await findAction("button", "Use this template", dialog),
  );
  await waitFor(() => {
    return expect(editor).toHaveTextContent(item.title);
  });
  expect(editor).toHaveTextContent("Quarterly review");
  expect(document.querySelector('[data-role="user"]')).toBeNull();
  await userEvent.click(await findAction("button", "Send"));
  expect((await submitted.promise)?.parts).toContainEqual(
    expect.objectContaining({
      type: "template",
      template: { type: "custom", selection: { userTemplateId: item.id } },
    }),
  );
});

test("composer-template-recommendation-previews-007 a pending custom deletion holds its confirmation and failure keeps the recommendation", async () => {
  const item = serveCustomPresentation();
  const gate = context.mocks.deferred<void>();
  context.mocks.api(userTemplatesContract.delete, async ({ respond }) => {
    await gate.promise;
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Deck deletion failed" },
    });
  });
  const { editor, submitted } = await openShelfWithDraft("Presentation");
  const open = await previewControl(item.title);
  await userEvent.click(open);
  const detail = await screen.findByRole("dialog");
  await userEvent.click(await findAction("button", "Delete", detail));
  const confirmation = await screen.findByRole("dialog", {
    name: "Delete template?",
  });
  const remove = await findAction("button", "Delete template", confirmation),
    cancel = await findAction("button", "Cancel", confirmation);
  await userEvent.click(remove);
  try {
    await waitFor(() => {
      return expect(remove).toBeDisabled();
    });
    expect(cancel).toBeDisabled();
    await userEvent.keyboard("{Escape}");
    await userEvent.click(await findAction("button", "Close", confirmation));
    expect(confirmation).toBeVisible();
    gate.resolve();
    await expect(
      within(confirmation).findByRole("alert"),
    ).resolves.toHaveTextContent(/couldn.t delete the template/i);
    expect(remove).toBeEnabled();
    expect(cancel).toBeEnabled();
    await userEvent.click(cancel);
    expect(confirmation).not.toBeInTheDocument();
    expect(detail).toBeVisible();
    await userEvent.keyboard("{Escape}");
    await waitFor(() => {
      return expect(open).toHaveFocus();
    });
    expect(editor).toHaveTextContent(/^Quarterly review$/);
    expect(document.querySelector('[data-role="user"]')).toBeNull();
    expect(submitted.settled()).toBeFalsy();
  } finally {
    if (!gate.settled()) {
      gate.resolve();
    }
  }
});

test("The Document card opens a report preview that can be dismissed, reopened and sent with the draft", async () => {
  const report = DOCUMENT_TEMPLATE_ITEMS.find((item) => {
    return item.id === "document-template:sidebar-report";
  })!;
  const { editor, submitted } = await openShelfWithDraft("Document");
  const opener = await previewControl(report.title);
  expect(opener.querySelector("img")?.getAttribute("src")).toBe(
    r2ImageTransformUrl(report.previewImageUrl, { width: 568 }),
  );
  await userEvent.click(opener);
  const preview = await screen.findByRole("dialog");
  await userEvent.click(
    await findAction("button", "Next sample page", preview),
  );
  await expect(
    findAction("link", "Open in a new window", preview),
  ).resolves.toHaveAttribute("href", report.previewPages[1]);
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(opener).toHaveFocus();
  });
  expect(editor).toHaveTextContent(/^Quarterly review$/);
  await userEvent.click(opener);
  const reopened = await screen.findByRole("dialog");
  expect(within(reopened).getByAltText("Page 1")).toHaveAttribute(
    "src",
    report.previewPages[0],
  );
  await userEvent.click(
    await findAction("button", "Use this template", reopened),
  );
  await waitFor(() => {
    expect(editor).toHaveTextContent(report.title);
  });
  expect(editor).toHaveTextContent("Quarterly review");
  expect(document.querySelector('[data-role="user"]')).toBeNull();
  await userEvent.click(await findAction("button", "Send"));
  expect((await submitted.promise)?.parts).toContainEqual(
    expect.objectContaining({
      type: "template",
      template: {
        type: "document",
        selection: { documentTemplateId: report.id },
      },
    }),
  );
});

const site = findWebsiteTemplateItem("beauty-mistgallery")!;
const siteExampleTitle = "Beauty collection";
async function website() {
  const sent = captureTemplateSubmission(context);
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  click(await findAction("button", "Website"));
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Build a field journal");
  return { editor, sent };
}
test("composer-website-recommendation-previews-003 closing a website preview leaves the cover available to attach and send", async () => {
  const { editor, sent } = await website();
  await userEvent.click(await findAction("button", siteExampleTitle));
  const modal = await screen.findByRole("dialog");
  await waitFor(() => {
    return expect(modal.querySelector("iframe")).toHaveAttribute(
      "src",
      site.previewUrl,
    );
  });
  click(await findAction("button", "Close", modal));
  click(await findAction("button", "Use template " + siteExampleTitle));
  await waitFor(() => {
    return expect(editor).toHaveTextContent(site.title);
  });
  expect(editor).toHaveTextContent("Build a field journal");
  click(await findAction("button", "Send"));
  const parts = (await sent.promise).userMessage?.parts;
  expect(parts).toContainEqual(
    expect.objectContaining({
      type: "text",
      text: expect.stringContaining("Build a field journal"),
    }),
  );
  expect(parts).toContainEqual(
    expect.objectContaining({
      type: "template",
      template: { type: "website", selection: { websiteTemplateId: site.id } },
    }),
  );
});
test("composer-website-recommendation-previews-004 the sandboxed website preview returns focus to its recommendation", async () => {
  const { editor, sent } = await website();
  const eye = await findAction("button", siteExampleTitle);
  await userEvent.click(eye);
  const direct = await screen.findByRole("dialog");
  const frame = direct.querySelector("iframe");
  expect(frame).toHaveAttribute("src", site.previewUrl);
  expect(frame).toHaveAttribute("sandbox");
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(eye).toHaveFocus();
  });
  expect(editor).toHaveTextContent(/^Build a field journal$/);
  expect(sent.settled()).toBeFalsy();
});
