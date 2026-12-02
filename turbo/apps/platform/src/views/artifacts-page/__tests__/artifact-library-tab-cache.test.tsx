import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  artifactFavoritesContract,
  type ArtifactFavorite,
} from "@okouai/api-contracts/contracts/artifact-favorites";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";

import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { fileArtifactDetail } from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";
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

test("Cached Favorites renew viewer-authorized covers without blocking their loaded cards", async () => {
  const renewStarted = context.mocks.deferred<void>();
  const releaseRenew = context.mocks.deferred<void>();
  let version = "initial";
  const firstTitle = "Shared cover.png";
  const nextTitle = "Earlier shared cover.png";
  const favorite = (id: string, title: string): ArtifactFavorite => {
    return {
      artifactId: id,
      createdAt: "2026-11-27T10:00:00Z",
      artifact: artifact({
        id,
        title,
        kind: "image",
        category: "image",
        thumbnail: { url: `https://covers.example.test/${id}-${version}.png` },
      }),
    };
  };
  context.mocks.api(
    artifactFavoritesContract.list,
    async ({ query, respond }) => {
      if (version === "renewed") {
        if (!renewStarted.settled()) {
          renewStarted.resolve();
        }
        await releaseRenew.promise;
      }
      return respond(200, {
        favorites: [
          query.cursor
            ? favorite(SECOND_ID, nextTitle)
            : favorite(FIRST_ID, firstTitle),
        ],
        nextCursor: query.cursor ? null : "older-favorites",
      });
    },
  );
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ id: THIRD_ID, title: "My own notes.txt" })],
      nextCursor: null,
    });
  });
  await setupLibraryPage("/artifacts?collection=favorites");
  await expect(findArtifactAction(firstTitle)).resolves.toBeInTheDocument();
  click(getButtonByName("Load more", getCatalogViewport()));
  await expect(findArtifactAction(nextTitle)).resolves.toBeInTheDocument();
  await waitFor(() => {
    const card = screen.getByRole("article", { name: nextTitle });
    expect(
      within(card).getByTestId("artifact-catalog-thumbnail"),
    ).toHaveAttribute(
      "src",
      `https://covers.example.test/${SECOND_ID}-initial.png`,
    );
  });
  const collections = screen.getByRole("group", {
    name: "Artifact collections",
  });
  click(getButtonByName("Your artifacts", collections));
  await expect(
    findArtifactAction("My own notes.txt"),
  ).resolves.toBeInTheDocument();
  version = "renewed";
  click(getButtonByName("Favorites", collections));
  await expect(findArtifactAction(nextTitle)).resolves.toBeInTheDocument();
  await renewStarted.promise;
  expect(
    getButtonByName(`Preview ${firstTitle}`, getCatalogViewport()),
  ).toBeEnabled();
  expect(
    getButtonByName(`Preview ${nextTitle}`, getCatalogViewport()),
  ).toBeEnabled();
  releaseRenew.resolve();
  await waitFor(() => {
    const first = screen.getByRole("article", { name: firstTitle });
    const next = screen.getByRole("article", { name: nextTitle });
    expect(
      within(first).getByTestId("artifact-catalog-thumbnail"),
    ).toHaveAttribute(
      "src",
      `https://covers.example.test/${FIRST_ID}-renewed.png`,
    );
    expect(
      within(next).getByTestId("artifact-catalog-thumbnail"),
    ).toHaveAttribute(
      "src",
      `https://covers.example.test/${SECOND_ID}-renewed.png`,
    );
  });
});

test("A routed artifact takes precedence over saved scroll once, without jumping back on later paging", async () => {
  const first = artifact({ id: FIRST_ID, title: "Current notes.txt" });
  const target = artifact({ id: SECOND_ID, title: "Linked notes.txt" });
  const older = artifact({ id: THIRD_ID, title: "Older notes.txt" });
  vi.spyOn(HTMLElement.prototype, "scrollIntoView").mockImplementation(
    function (this: HTMLElement) {
      if (this.dataset.artifactId === SECOND_ID) {
        const viewport = this.closest<HTMLElement>(
          '[data-slot="scroll-area-viewport"]',
        );
        if (viewport) {
          viewport.scrollTop = 900;
        }
      }
    },
  );
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    return respond(200, {
      artifacts: [
        query.cursor === "after-target" ? older : query.cursor ? target : first,
      ],
      nextCursor:
        query.cursor === "after-target"
          ? null
          : query.cursor
            ? "after-target"
            : "target-page",
    });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      fileArtifactDetail(target, {
        fileId: SECOND_ID,
        filename: target.title,
        contentType: "text/plain",
        url: "https://files.example.test/linked-notes.txt",
      }),
    );
  });
  context.mocks.http.get("https://files.example.test/linked-notes.txt", () => {
    return HttpResponse.text("Linked notes content");
  });
  await setupLibraryPage(`/artifacts?category=document&artifact=${SECOND_ID}`);
  await expect(
    within(getCatalogViewport()).findByText(target.title),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(getCatalogViewport().scrollTop).toBe(900);
  });
  getCatalogViewport().scrollTop = 600;
  click(getButtonByName("Load more", getCatalogViewport()));
  await expect(findArtifactAction(older.title)).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(getCatalogViewport().scrollTop).toBe(600);
  });
});
