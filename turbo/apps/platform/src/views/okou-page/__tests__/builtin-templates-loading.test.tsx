import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import { deck } from "./template-submission-fixtures.ts";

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
  const websiteShelf = await screen.findByRole("region", {
    name: "Website examples",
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

async function openDocuments() {
  await clickComposerAddMenuItem("Create");
  const types = await screen.findByRole("tablist", { name: "Create" });
  click(await within(types).findByText("Document"));
  return screen.findByRole("group", { name: "Document templates" });
}

async function openPendingCatalog() {
  const app = createTestRuntime(context);
  const catalog = buildBuiltinTemplatesResponse();
  const former = catalog.documents[0]!;
  const current = catalog.documents[1]!;
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  const delivered = context.mocks.deferred<void>();
  context.mocks.api(
    builtinTemplatesContract.get,
    async ({ request, respond }) => {
      if (!started.settled()) {
        started.resolve(request.signal);
      }
      await release.promise;
      const response = respond(200, { ...catalog, documents: [former] });
      if (!delivered.settled()) {
        delivered.resolve();
      }
      return response;
    },
  );

  await setupPage({ context: app, path: "/" });
  const shelf = await openDocuments();
  const request = await started.promise;
  expect(shelf).toHaveAttribute("aria-busy", "true");

  // The old workspace's response is still in flight when the next one opens.
  context.mocks.api(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, { ...catalog, documents: [current] });
  });

  async function checkLateResponse() {
    const useCurrent = "Use template " + current.title;
    await expect(findAction("button", useCurrent)).resolves.toBeEnabled();
    release.resolve();
    await delivered.promise;

    click(await findAction("button", "All capabilities"));
    await waitFor(() => {
      expect(
        screen.queryByRole("group", { name: "Document templates" }),
      ).toBeNull();
    });
    const latest = await openDocuments();
    await expect(
      findAction("button", useCurrent, latest),
    ).resolves.toBeEnabled();
    expect(
      queryAction("button", "Use template " + former.title, latest),
    ).toBeNull();
  }
  return { app, request, checkLateResponse };
}

test("Switching workspaces keeps the new document templates when the old catalog arrives late", async () => {
  const pending = await openPendingCatalog();
  expect(pending.request.aborted).toBeFalsy();
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.organization({
      activeOrg: { id: "org_next", name: "New workspace" },
      memberships: [{ id: "org_next" }],
    });
    clerk.stateChanged();
  });
  await pending.checkLateResponse();
});

test("Switching accounts in the same workspace ignores the former member's pending catalog", async () => {
  const pending = await openPendingCatalog();
  expect(pending.request.aborted).toBeFalsy();
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(
      { id: "next-member", fullName: "Next member" },
      { token: "next-session" },
    );
    clerk.stateChanged();
  });
  await pending.checkLateResponse();
});

test("A replacement app cannot receive a late document catalog from the disposed app", async () => {
  const { app, checkLateResponse } = await openPendingCatalog();
  app.dispose();
  cleanup();
  expect(
    screen.queryByRole("group", { name: "Document templates" }),
  ).toBeNull();
  await setupPage({ context: createTestRuntime(context), path: "/" });
  await openDocuments();
  await checkLateResponse();
});

test("A failed built-in catalog can be retried in the same session without losing the draft", async () => {
  const catalog = buildBuiltinTemplatesResponse();
  const recovery = context.mocks.deferred<void>();
  let available = false;
  context.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    if (!available) {
      return respond(500, {
        error: {
          code: "REQUEST_FAILED",
          message: "The catalog is temporarily unavailable",
        },
      });
    }
    await recovery.promise;
    return respond(200, catalog);
  });
  await setupPage({
    context,
    host: "app.okou.ai",
    path: "/",
    featureSwitches: { [FeatureSwitchKey.PresentationTemplatePage]: true },
  });
  await fill(await screen.findByLabelText("Message"), "Keep this brief.");
  await clickComposerAddMenuItem("Create");
  const shelf = await screen.findByRole("group", {
    name: "Presentation templates",
  });
  await within(shelf).findByText("Couldn't load templates.");
  await fill(await screen.findByLabelText("Search templates"), deck.title);
  expect(within(shelf).queryByText("No matching templates")).toBeNull();

  available = true;
  click(await findAction("button", "Retry", shelf));
  await waitFor(() => {
    expect(shelf).toHaveAttribute("aria-busy", "true");
  });
  expect(queryAction("button", "Retry", shelf)).toBeNull();
  recovery.resolve();
  await expect(findAction("button", deck.title, shelf)).resolves.toBeEnabled();
  expect(screen.getByLabelText("Search templates")).toHaveValue(deck.title);
  expect(shelf).not.toHaveAttribute("aria-busy");

  available = false;
  const types = await screen.findByRole("tablist", { name: "Create" });
  click(await within(types).findByText("Document"));
  const documents = await screen.findByRole("group", {
    name: "Document templates",
  });
  await expect(
    findAction("button", catalog.documents[0]!.title, documents),
  ).resolves.toBeEnabled();
  expect(screen.getByLabelText("Message")).toHaveTextContent(
    "Keep this brief.",
  );
});

test("Christmas Studio keeps local designs available while retrying the catalog", async () => {
  const app = createTestRuntime(context);
  const pending = app.mocks.deferred<void>();
  const release = app.mocks.deferred<void>();
  let retrying = false;
  app.mocks.api(builtinTemplatesContract.get, async ({ respond }) => {
    if (!retrying) {
      return respond(500, {
        error: { code: "REQUEST_FAILED", message: "Catalog unavailable" },
      });
    }
    pending.resolve();
    await release.promise;
    return respond(200, buildBuiltinTemplatesResponse());
  });
  await setupPage({
    context: app,
    path: "/",
    featureSwitches: {
      [FeatureSwitchKey.HolidayTemplates]: true,
      [FeatureSwitchKey.NewYear]: false,
    },
  });
  click(await findAction("button", "Christmas Studio"));
  const studio = await screen.findByRole("region", {
    name: "Christmas Studio",
  });
  const retry = await findAction("button", "Retry", studio);
  await expect(
    findAction("button", "Starlit tree", studio),
  ).resolves.toBeEnabled();
  await expect(
    findAction("button", "Make a card · Winter wishes", studio),
  ).resolves.toBeEnabled();

  retrying = true;
  retry.focus();
  await userEvent.keyboard("{Enter}");
  await pending.promise;
  expect(studio).toHaveAttribute("aria-busy", "true");
  await expect(
    findAction("button", "Starlit tree", studio),
  ).resolves.toBeEnabled();
  release.resolve();
  await waitFor(() => {
    expect(studio).not.toHaveAttribute("aria-busy", "true");
  });
});
