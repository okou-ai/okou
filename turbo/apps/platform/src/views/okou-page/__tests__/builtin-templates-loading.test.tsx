import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";

const context = testContext();

function countSkeletons(container: HTMLElement): number {
  return container.querySelectorAll('[data-slot="template-card-skeleton"]')
    .length;
}

test("built-in template shelves load on demand with two-row skeletons and stay ready across shelf switches", async () => {
  const payload = buildBuiltinTemplatesResponse();
  const gate = context.mocks.deferred<void>();
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    await gate.promise;
    return respond(200, payload);
  });

  await setupPage({ context, host: "app.okou.ai", path: "/" });
  await expect(screen.findByLabelText("Message")).resolves.toBeInTheDocument();
  await clickComposerAddMenuItem("Create");

  const presentationShelf = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  expect(presentationShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(presentationShelf)).toBe(7);

  const types = await screen.findByRole("tablist", { name: "Create" });
  click(await within(types).findByText("Document"));
  const documentShelf = await screen.findByRole("group", {
    name: "Document templates",
  });
  expect(documentShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(documentShelf)).toBe(7);

  click(await within(types).findByText("Website"));
  const websiteShelf = await screen.findByRole("group", {
    name: "Website templates",
  });
  expect(websiteShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(websiteShelf)).toBe(8);

  click(await within(types).findByText("Image"));
  const imageShelf = await screen.findByRole("group", {
    name: "Image styles",
  });
  expect(imageShelf).toHaveAttribute("aria-busy", "true");
  expect(countSkeletons(imageShelf)).toBe(13);

  gate.resolve();
  await expect(
    findAction("button", `Use template ${payload.illustrations[0]!.title}`),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(imageShelf).not.toHaveAttribute("aria-busy");
    expect(countSkeletons(imageShelf)).toBe(0);
  });

  click(await within(types).findByText("Document"));
  const loadedDocumentShelf = await screen.findByRole("group", {
    name: "Document templates",
  });
  await expect(
    findAction("button", `Use template ${payload.documents[0]!.title}`),
  ).resolves.toBeInTheDocument();
  expect(loadedDocumentShelf).not.toHaveAttribute("aria-busy");
  expect(countSkeletons(loadedDocumentShelf)).toBe(0);

  click(await within(types).findByText("Presentation"));
  const loadedPresentationShelf = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  const visiblePresentation = payload.presentations.find((item) => {
    return Object.keys(item.cardPreviewImagesByTheme).length > 0;
  });
  expect(visiblePresentation).toBeDefined();
  await expect(
    findAction("button", visiblePresentation!.title),
  ).resolves.toBeInTheDocument();
  expect(loadedPresentationShelf).not.toHaveAttribute("aria-busy");
  expect(countSkeletons(loadedPresentationShelf)).toBe(0);
});

test("A failed built-in catalog can be retried in the same session without losing the draft", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  let reads = 0;
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    reads += 1;
    if (reads === 1) {
      return respond(500, {
        error: {
          code: "REQUEST_FAILED",
          message: "The catalog is temporarily unavailable",
        },
      });
    }
    return respond(200, catalog);
  });
  await setupPage({ context, host: "app.okou.ai", path: "/" });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Keep this brief.");
  await clickComposerAddMenuItem("Create");
  const shelf = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  const retry = await findAction("button", "Retry", shelf);
  expect(reads).toBe(1);
  click(retry);
  const slides = catalog.presentations.find((item) => {
    return Object.keys(item.cardPreviewImagesByTheme).length > 0;
  });
  await expect(
    findAction("button", slides!.title),
  ).resolves.toBeInTheDocument();
  expect(retry).not.toBeInTheDocument();
  const types = await screen.findByRole("tablist", { name: "Create" });
  click(await within(types).findByText("Document"));
  await findAction("button", `Use template ${catalog.documents[0]!.title}`);
  expect(editor).toHaveTextContent("Keep this brief.");
  expect(reads).toBe(2);
});
