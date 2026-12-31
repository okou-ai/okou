import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, screen, waitFor, within } from "@testing-library/react";
import { beforeEach, expect, test } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { waitForAnimationFrame } from "../../../signals/utils.ts";
import { imageArtifactDetail } from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";
import { getAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  artifact,
  findArtifactAction,
  getButtonByName,
  getCatalogMain,
  getCatalogViewport,
  mockArtifactCatalogViewport,
  setupArtifactCatalogPage,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
beforeEach(mockArtifactCatalogViewport);

function category(name: string) {
  return getAction("tab", name, screen.getByRole("tablist", { name: "Type" }));
}

/** Let the server finish a read even when its caller has already left. */
function delayedRead() {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const replied = context.mocks.deferred<void>();
  return {
    started: started.promise,
    async hold() {
      started.resolve();
      await release.promise;
      replied.resolve();
    },
    async finish() {
      release.resolve();
      await replied.promise;
    },
  };
}

test("A directory refresh survives token renewal and stops when the account changes", async () => {
  const user = { id: "library-owner", fullName: "Library owner" };
  const file = artifact({ title: "Private plan.txt" });
  const pending = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    artifactSyncContract.read,
    async ({ request, query, respond }) => {
      const page = artifactSnapshot([file]);
      if (query.since === undefined) {
        return respond(200, page);
      }
      pending.resolve(request.signal);
      await release.promise;
      return respond(200, { ...page, reset: false, upserts: [] });
    },
  );
  await setupPage({
    context,
    path: "/artifacts",
    auth: { user, session: { id: "library-session", token: "original" } },
  });
  await findArtifactAction(file.title);
  window.dispatchEvent(new Event("online"));
  const request = await pending.promise;
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(user, { id: "library-session", token: "renewed" });
    clerk.stateChanged();
  });
  expect(request.aborted).toBeFalsy();
  await expect(findArtifactAction(file.title)).resolves.toBeEnabled();

  act(() => {
    clerk.user(
      { id: "other", fullName: "Other" },
      { id: "other-session", token: "new" },
    );
    clerk.stateChanged();
  });
  release.resolve();
  expect(request.aborted).toBeTruthy();
  expect(screen.queryByText(file.title)).not.toBeInTheDocument();
});

test("A delayed Favorites response cannot replace the reopened list", async () => {
  const reading = delayedRead();
  const plan = artifact({ title: "Work plan.txt" });
  const saved = artifact({
    id: crypto.randomUUID(),
    title: "Updated favorite.txt",
  });
  const old = { ...saved, title: "Superseded favorite.txt" };
  let current = old;

  serveArtifactDirectory(context, [plan]);
  context.mocks.api(artifactFavoritesContract.list, async ({ respond }) => {
    const item = current;
    if (item === old) {
      await reading.hold();
    }
    return respond(200, {
      favorites: [
        { artifactId: item.id, createdAt: item.createdAt, artifact: item },
      ],
      nextCursor: null,
    });
  });

  await setupArtifactCatalogPage(context);
  await findArtifactAction(plan.title);
  const toggle = () => {
    click(getButtonByName("Favorites", getCatalogMain()));
  };
  toggle();
  await screen.findByRole("status", { name: "Loading artifacts" });
  await reading.started;
  current = saved;
  toggle();
  await findArtifactAction(plan.title);

  toggle();
  await findArtifactAction(saved.title);
  await reading.finish();
  expect(screen.getByText(saved.title)).toBeVisible();
  toggle();
  await findArtifactAction(plan.title);
  toggle();
  await expect(findArtifactAction(saved.title)).resolves.toBeEnabled();
  expect(screen.queryByText(old.title)).not.toBeInTheDocument();
  expect(new URLSearchParams(location.search).get("collection")).toBe(
    "favorites",
  );
});

async function openSidebarPreview() {
  const image = artifact({ kind: "image", title: "Ridge.png" });
  const note = artifact({ id: crypto.randomUUID(), title: "Trail notes.txt" });
  serveArtifactDirectory(context, [
    { ...note, category: "document" },
    { ...image, category: "image" },
  ]);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      imageArtifactDetail(image, {
        fileId: image.id,
        filename: image.title,
        url: "https://media.example.test/ridge.png",
      }),
    );
  });

  // Sidebar focus tests need the catalog to stay interactive during preview.
  await setupPage({
    context,
    path: "/artifacts",
    featureSwitches: { [FeatureSwitchKey.ImagePreviewMode]: false },
  });
  const trigger = await findArtifactAction(image.title);
  click(trigger);
  const preview = await screen.findByTestId("artifact-sidebar");
  await within(preview).findByAltText(image.title);
  return { trigger, preview, image, note };
}

test("An immediate reopen keeps the previous preview's close from stealing focus", async () => {
  const { trigger, preview, image } = await openSidebarPreview();
  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  click(getButtonByName("Close artifact", preview));
  click(trigger);
  search.focus();

  // The pending focus restoration runs on the next paint.
  await waitForAnimationFrame(context.signal);
  const reopened = await screen.findByTestId("artifact-sidebar");
  await within(reopened).findByAltText(image.title);
  expect(search).toHaveFocus();
});

test("Closing a preview focuses the results if its card disappeared after a category change", async () => {
  const { trigger, preview, note } = await openSidebarPreview();
  click(category("Documents & PDF"));
  await findArtifactAction(note.title);
  expect(trigger).not.toBeInTheDocument();

  click(getButtonByName("Close artifact", preview));
  await waitFor(() => {
    expect(getCatalogViewport()).toHaveFocus();
  });
  expect(preview).not.toBeInTheDocument();
  expect(new URLSearchParams(location.search).get("category")).toBe("document");
});
