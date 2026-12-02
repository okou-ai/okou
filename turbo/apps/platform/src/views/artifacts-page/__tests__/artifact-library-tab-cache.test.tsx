import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifact,
  findArtifactAction,
  getButtonByName,
  getCatalogMain,
  getCatalogViewport,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
const FIRST_ID = "a0000000-0000-4000-a000-000000000201";
const SECOND_ID = "a0000000-0000-4000-a000-000000000202";
const THIRD_ID = "a0000000-0000-4000-a000-000000000203";
const IMAGE_ID = "a0000000-0000-4000-a000-000000000204";

function setupLibraryPage(path = "/artifacts?category=document") {
  return setupPage({
    context,
    path,
    featureSwitches: { [FeatureSwitchKey.ArtifactLibrary]: true },
  });
}

function categoryTab(name: string): HTMLElement {
  const tab = queryAllByRoleFast(
    "tab",
    screen.getByRole("tablist", { name: "Type" }),
  ).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!tab) {
    throw new Error(`Expected category tab "${name}"`);
  }
  return tab;
}

function sidebarLink(name: string): HTMLElement {
  const link = queryAllByRoleFast(
    "link",
    screen.getByRole("navigation", { name: "Sidebar" }),
  ).find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
  if (!link) {
    throw new Error(`Expected sidebar link "${name}"`);
  }
  return link;
}

test.each(["Grid view", "List view"])(
  "Returning to a tab restores loaded pages and scroll, and can continue browsing in %s",
  async (view) => {
    const unavailable = context.mocks.deferred<void>();
    let offline = false;
    const first = artifact({ id: FIRST_ID, title: "Current brief.txt" });
    const second = artifact({ id: SECOND_ID, title: "Earlier brief.txt" });
    const third = artifact({ id: THIRD_ID, title: "Archived brief.txt" });
    const image = artifact({
      id: IMAGE_ID,
      title: "Launch cover.png",
      category: "image",
      kind: "image",
    });
    context.mocks.api(
      artifactCatalogContract.list,
      async ({ query, respond }) => {
        if (query.category === "image") {
          return respond(200, { artifacts: [image], nextCursor: null });
        }
        if (offline && !query.cursor) {
          await unavailable.promise;
        }
        return respond(200, {
          artifacts: [
            query.cursor === "archived-briefs"
              ? third
              : query.cursor === "earlier-briefs"
                ? second
                : first,
          ],
          nextCursor:
            query.cursor === "archived-briefs"
              ? null
              : query.cursor === "earlier-briefs"
                ? "archived-briefs"
                : "earlier-briefs",
        });
      },
    );
    await setupLibraryPage();
    await expect(findArtifactAction(first.title)).resolves.toBeInTheDocument();
    click(getButtonByName(view, getCatalogMain()));
    await waitFor(() => {
      expect(getButtonByName(view, getCatalogMain())).toHaveAttribute(
        "aria-pressed",
        "true",
      );
    });
    click(getButtonByName("Load more", getCatalogViewport()));
    await expect(findArtifactAction(second.title)).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(getCatalogViewport()).toHaveAttribute("aria-busy", "false");
    });
    getCatalogViewport().scrollTop = 480;
    click(categoryTab("Images"));
    await expect(findArtifactAction(image.title)).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(getCatalogViewport().scrollTop).toBe(0);
    });
    getCatalogViewport().scrollTop = 80;
    offline = true;
    click(categoryTab("Documents & PDF"));
    await expect(findArtifactAction(second.title)).resolves.toBeInTheDocument();
    expect(
      getButtonByName(`Preview ${first.title}`, getCatalogViewport()),
    ).toBeInTheDocument();
    expect(screen.queryByText(image.title)).not.toBeInTheDocument();
    await waitFor(() => {
      expect(getCatalogViewport().scrollTop).toBe(480);
    });
    click(getButtonByName("Load more", getCatalogViewport()));
    await expect(findArtifactAction(third.title)).resolves.toBeInTheDocument();
    click(categoryTab("Images"));
    await expect(findArtifactAction(image.title)).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(getCatalogViewport().scrollTop).toBe(80);
    });
  },
);

test("Search and sort apply to every tab instead of restoring results from the previous query", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    const title = `${query.keyword ?? "All"} ${query.category ?? "types"} ${query.direction}.txt`;
    return respond(200, {
      artifacts: [artifact({ id: FIRST_ID, title, category: query.category })],
      nextCursor: null,
    });
  });
  await setupLibraryPage();
  await expect(
    findArtifactAction("All document desc.txt"),
  ).resolves.toBeInTheDocument();
  click(categoryTab("Images"));
  await expect(
    findArtifactAction("All image desc.txt"),
  ).resolves.toBeInTheDocument();
  await fill(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
    "Launch",
  );
  await expect(
    findArtifactAction("Launch image desc.txt"),
  ).resolves.toBeInTheDocument();
  click(categoryTab("Documents & PDF"));
  await expect(
    findArtifactAction("Launch document desc.txt"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Created Sort ascending", getCatalogMain()));
  await expect(
    findArtifactAction("Launch document asc.txt"),
  ).resolves.toBeInTheDocument();
  click(categoryTab("Images"));
  await expect(
    findArtifactAction("Launch image asc.txt"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Clear search", getCatalogMain()));
  await expect(
    findArtifactAction("All image asc.txt"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("All image desc.txt")).not.toBeInTheDocument();
});

test("Leaving Artifacts starts a fresh visit, and realtime changes refresh previously visited tabs", async () => {
  let version = "Original";
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    return respond(200, {
      artifacts: [
        artifact({
          id: FIRST_ID,
          title: `${version} ${query.category ?? "all"}.txt`,
          category: query.category,
        }),
      ],
      nextCursor: null,
    });
  });
  await setupLibraryPage();
  await expect(
    findArtifactAction("Original document.txt"),
  ).resolves.toBeInTheDocument();
  click(categoryTab("Images"));
  await expect(
    findArtifactAction("Original image.txt"),
  ).resolves.toBeInTheDocument();
  version = "Synced";
  context.mocks.ably.trigger("artifact:changed", { artifactId: FIRST_ID });
  await expect(
    findArtifactAction("Synced image.txt"),
  ).resolves.toBeInTheDocument();
  click(categoryTab("Documents & PDF"));
  await expect(
    findArtifactAction("Synced document.txt"),
  ).resolves.toBeInTheDocument();
  click(sidebarLink("Workflows"));
  await expect(
    screen.findByRole("heading", { name: "Workflows", level: 1 }),
  ).resolves.toBeInTheDocument();
  version = "New visit";
  click(sidebarLink("Artifacts"));
  await expect(
    findArtifactAction("New visit all.txt"),
  ).resolves.toBeInTheDocument();
  click(categoryTab("Documents & PDF"));
  await expect(
    findArtifactAction("New visit document.txt"),
  ).resolves.toBeInTheDocument();
});
