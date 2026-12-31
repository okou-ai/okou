import { openArtifactCache } from "../../../signals/external/artifact-idb.ts";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import {
  artifactFavoritesContract,
  type ArtifactFavorite,
  type ArtifactFavoriteDetail,
} from "@okouai/api-contracts/contracts/artifact-favorites";
import { act, screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { beforeEach, expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  fileArtifactDetail,
  hostedSiteArtifactDetail,
} from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";
import {
  artifact,
  acrossPages,
  findArtifactAction,
  getButtonByName,
  getCatalogMain,
  getCatalogViewport,
  getRadioByName,
  queryButtonByName,
  mockArtifactCatalogViewport,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
beforeEach(mockArtifactCatalogViewport);
const OWN_ID = "a0000000-0000-4000-a000-000000000001";
const SHARED_ID = "a0000000-0000-4000-a000-000000000002";
const UNAVAILABLE_ID = "a0000000-0000-4000-a000-000000000003";

function menuItem(name: string, menu: HTMLElement): HTMLElement {
  const item = queryAllByRoleFast("menuitem", menu).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!item) {
    throw new Error(`Expected menu item "${name}"`);
  }
  return item;
}

function favoritesToggle(): HTMLElement {
  return getButtonByName("Favorites", getCatalogMain());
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

function favorite(
  artifactId: string,
  title: string | null,
  createdAt: string,
): ArtifactFavorite {
  return {
    artifactId,
    createdAt,
    artifact: title ? artifact({ id: artifactId, title }) : null,
  };
}

test.each(["Grid view", "List view"])(
  "Library direct stars toggle favorites in %s while preserving loaded pages, preview, and collection",
  async (view) => {
    let favorited = false;
    const document = artifact({ id: OWN_ID, title: "Launch plan.txt" });
    const firstPage = artifact({ id: SHARED_ID, title: "Launch brief.txt" });
    let version = 0;
    const legacy: string[] = [];
    context.mocks.api(artifactFavoritesContract.status, ({ respond }) => {
      legacy.push("status");
      return respond(200, { favorites: {} });
    });
    context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
      const directory = artifactSnapshot(acrossPages(firstPage, document));
      const changed = query.favoritesSince !== version;
      return respond(200, {
        ...directory,
        reset: query.since === undefined,
        upserts: query.since === undefined ? directory.upserts : [],
        favorites: {
          reset: query.favoritesSince === -1,
          throughSeq: version,
          more: false,
          upserts:
            changed && favorited
              ? [
                  {
                    artifactId: OWN_ID,
                    createdAt: "2026-11-27T12:00:00.000000Z",
                  },
                ]
              : [],
          deletes: changed && !favorited && version > 0 ? [OWN_ID] : [],
        },
      });
    });
    context.mocks.api(artifactFavoritesContract.create, ({ body, respond }) => {
      expect(body).toStrictEqual({ artifactId: OWN_ID });
      favorited = true;
      version++;
      return respond(200, { artifactId: OWN_ID, favorited: true });
    });
    context.mocks.api(
      artifactFavoritesContract.remove,
      ({ params, respond }) => {
        expect(params.artifactId).toBe(OWN_ID);
        favorited = false;
        version++;
        return respond(200, { artifactId: OWN_ID, favorited: false });
      },
    );
    await setupPage({ context, path: "/artifacts" });
    await expect(
      findArtifactAction(firstPage.title),
    ).resolves.toBeInTheDocument();
    const viewport = getCatalogViewport();
    click(getButtonByName("Load more", viewport));
    await expect(
      findArtifactAction(document.title),
    ).resolves.toBeInTheDocument();
    if (view === "List view") {
      click(getRadioByName(view, getCatalogMain()));
    }
    await waitFor(() => {
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
    });
    for (const [action, result, pressed, message] of [
      [
        "Add to favorites",
        "Remove from favorites",
        "true",
        "Added to favorites",
      ],
      [
        "Remove from favorites",
        "Add to favorites",
        "false",
        "Removed from favorites",
      ],
    ] as const) {
      const item = getButtonByName(
        `Preview ${document.title}`,
        viewport,
      ).closest<HTMLElement>("article, tr");
      if (!item) {
        throw new Error("Expected the appended Library item");
      }
      const star = getButtonByName(action, item);
      expect(star).toHaveAttribute(
        "aria-pressed",
        pressed === "true" ? "false" : "true",
      );
      expect(star).toBeEnabled();
      click(star);
      await waitFor(() => {
        const updatedItem = getButtonByName(
          `Preview ${document.title}`,
          viewport,
        ).closest<HTMLElement>("article, tr");
        if (!updatedItem) {
          throw new Error("Expected the appended Library item");
        }
        const updatedStar = getButtonByName(result, updatedItem);
        expect(updatedStar).toHaveAttribute("aria-pressed", pressed);
        expect(updatedStar).toBeEnabled();
      });
      await expect(screen.findByText(message)).resolves.toBeInTheDocument();
      expect(
        getButtonByName(`Preview ${firstPage.title}`, viewport),
      ).toBeInTheDocument();
      expect(getButtonByName("More artifact actions", item)).toBeEnabled();
      expect(favoritesToggle()).toHaveAttribute("aria-pressed", "false");
      expect(location.pathname).toBe("/artifacts");
      expect(legacy).toStrictEqual([]);
      expect(location.search).toBe("");
      expect(
        screen.queryByRole("complementary", { name: "Artifact" }),
      ).not.toBeInTheDocument();
      expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    }
  },
);

test("A restart shows cached personal favorites before the first response and hides a removed target on replay", async () => {
  const document = artifact({ id: OWN_ID, title: "Travel plan.txt" });
  const other = artifact({ id: UNAVAILABLE_ID, title: "Not starred.txt" });
  const userId = "test-user-123";
  const orgId = "org_default";
  const cache = await openArtifactCache({ userId, orgId }, context.signal);
  await cache.save(undefined, {
    userId,
    orgId,
    throughSeq: 2,
    rows: [document, other].map((artifact) => {
      return { artifact, threadId: null };
    }),
  });
  const when = "2026-12-01T10:10:10.000000Z";
  await cache.saveFavorites(undefined, {
    throughSeq: 7,
    rows: new Map([
      [OWN_ID, when],
      [SHARED_ID, when],
    ]),
  });
  cache.close();

  const release = context.mocks.deferred<void>();
  const reads: string[] = [];
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    reads.push("list");
    return respond(200, { favorites: [], nextCursor: null });
  });
  context.mocks.api(artifactFavoritesContract.status, ({ respond }) => {
    reads.push("status");
    return respond(200, { favorites: {} });
  });
  context.mocks.api(artifactSyncContract.read, async ({ query, respond }) => {
    await release.promise;
    return respond(200, {
      userId,
      orgId,
      more: false,
      reset: false,
      throughSeq: 3,
      upserts: [],
      deletes: query.since === 2 ? [OWN_ID] : [],
      favorites: {
        reset: false,
        throughSeq: 7,
        more: false,
        upserts: [],
        deletes: [],
      },
    });
  });
  await setupPage({ context, path: "/artifacts?collection=favorites" });
  await findArtifactAction(document.title);
  expect(within(getCatalogViewport()).getAllByRole("article")).toHaveLength(1);
  expect(getCatalogMain()).not.toHaveTextContent(other.title);
  release.resolve();
  await waitFor(() => {
    expect(getCatalogMain()).not.toHaveTextContent(document.title);
  });
  expect(reads).toStrictEqual([]);
});

test("Favorites joins only owned rows, sorts by saved time and id, and replays changes on reconnect", async () => {
  const another = "a0000000-0000-4000-a000-000000000004";
  const newer = "a0000000-0000-4000-a000-000000000005";
  const rows = [
    artifact({ id: OWN_ID, title: "Sketch A.png", category: "image" }),
    artifact({ id: another, title: "Sketch B.png", category: "image" }),
    artifact({ id: newer, title: "Sketch C.png", category: "image" }),
    artifact({
      id: "a0000000-0000-4000-a000-000000000006",
      title: "Sketch.txt",
      category: "document",
    }),
    artifact({
      id: "a0000000-0000-4000-a000-000000000007",
      title: "Unrelated.png",
      category: "image",
    }),
  ];
  const onlineReads: string[] = [];
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    onlineReads.push("list");
    return respond(200, { favorites: [], nextCursor: null });
  });
  let version = 7;
  context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
    const directory = artifactSnapshot(rows);
    const reset = query.favoritesSince === -1;
    const ids = [
      ...rows.map((row) => {
        return row.id;
      }),
      SHARED_ID,
      UNAVAILABLE_ID,
    ];
    const changed = query.favoritesSince !== version;
    return respond(200, {
      ...directory,
      reset: query.since === undefined,
      upserts: query.since === undefined ? directory.upserts : [],
      favorites: {
        reset,
        throughSeq: version,
        more: false,
        upserts: reset
          ? ids.map((artifactId) => {
              return {
                artifactId,
                createdAt:
                  artifactId === OWN_ID
                    ? "2026-11-29T10:00:00.000001Z"
                    : "2026-11-29T10:00:00.000000Z",
              };
            })
          : [],
        deletes: changed && !reset ? [OWN_ID, newer] : [],
      },
    });
  });
  await setupPage({
    context,
    path: "/artifacts?collection=favorites&category=image&q=sketch",
  });
  await findArtifactAction("Sketch B.png");
  function titles() {
    return within(getCatalogViewport())
      .getAllByRole("article")
      .map((card) => {
        return card.getAttribute("aria-label");
      });
  }
  expect(titles()).toStrictEqual([
    "Sketch A.png",
    "Sketch C.png",
    "Sketch B.png",
  ]);
  version = 9;
  window.dispatchEvent(new Event("online"));
  await waitFor(() => {
    expect(titles()).toStrictEqual(["Sketch B.png"]);
  });
  expect(onlineReads).toStrictEqual([]);
});

test("Library shows both pages while star statuses are pending and retries a failed status on revisit", async () => {
  const firstPage = artifact({
    id: OWN_ID,
    title: "Launch assets.zip",
    category: "other",
  });
  const nextPage = artifact({
    id: SHARED_ID,
    title: "Launch plan.txt",
    category: "document",
  });
  const releaseFirst = context.mocks.deferred<void>();
  const releaseNext = context.mocks.deferred<void>();
  let failNextStatus = true;
  serveArtifactDirectory(context, acrossPages(firstPage, nextPage));
  context.mocks.api(
    artifactFavoritesContract.status,
    async ({ query, respond }) => {
      const ids = query.artifactIds.split(",");
      if (ids.includes(OWN_ID)) {
        await releaseFirst.promise;
      }
      if (query.artifactIds === SHARED_ID && failNextStatus) {
        await releaseNext.promise;
        failNextStatus = false;
        return respond(503, {
          error: {
            code: "INTERNAL_SERVER_ERROR",
            message: "Favorite status unavailable",
          },
        });
      }
      return respond(200, {
        favorites: Object.fromEntries(
          ids.map((id) => {
            return [id, id === SHARED_ID];
          }),
        ),
      });
    },
  );

  const previewUrl = "https://files.example.test/launch-plan.txt";
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      fileArtifactDetail(nextPage, {
        contentType: "text/plain",
        fileId: SHARED_ID,
        filename: nextPage.title,
        url: previewUrl,
      }),
    );
  });
  context.mocks.http.get(previewUrl, () => {
    return HttpResponse.text("The launch plan preview");
  });
  context.mocks.api(artifactFavoritesContract.resolve, ({ respond }) => {
    return respond(200, { artifactId: SHARED_ID, favorited: true });
  });

  await setupPage({ context, path: "/artifacts" });
  await expect(findArtifactAction(firstPage.title)).resolves.toBeEnabled();
  const viewport = getCatalogViewport();
  expect(queryButtonByName("Add to favorites", viewport)).toBeUndefined();
  click(getButtonByName("Load more", viewport));

  await expect(findArtifactAction(nextPage.title)).resolves.toBeEnabled();
  expect(queryButtonByName("Remove from favorites", viewport)).toBeUndefined();
  click(getButtonByName(`Preview ${nextPage.title}`, viewport));
  await expect(
    screen.findByText("The launch plan preview"),
  ).resolves.toBeVisible();
  click(
    getButtonByName("Close artifact", screen.getByTestId("artifact-sidebar")),
  );
  releaseFirst.resolve();
  releaseNext.resolve();
  await expect(
    screen.findByText("Favorite status unavailable"),
  ).resolves.toBeVisible();
  expect(getButtonByName(`Preview ${nextPage.title}`, viewport)).toBeEnabled();
  expect(queryButtonByName("Remove from favorites", viewport)).toBeUndefined();

  click(categoryTab("Images"));
  await waitFor(() => {
    expect(
      queryButtonByName(`Preview ${nextPage.title}`, viewport),
    ).toBeUndefined();
  });
  click(categoryTab("Documents & PDF"));
  await expect(findArtifactAction(nextPage.title)).resolves.toBeEnabled();
  await waitFor(() => {
    expect(getButtonByName("Remove from favorites", viewport)).toBeEnabled();
  });
});

test("A missing cover falls back to the website icon without an error toast and the favorite still opens", async () => {
  const site = artifact({
    id: SHARED_ID,
    kind: "hosted-site",
    title: "Shared dashboard",
    thumbnail: { url: artifactReferencePath(OWN_ID, "cover.png") },
  });
  const requested = context.mocks.deferred<void>();
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    return respond(200, {
      favorites: [
        { artifactId: site.id, createdAt: site.createdAt, artifact: site },
      ],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    requested.resolve();
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Artifact unavailable" },
    });
  });
  context.mocks.api(artifactFavoritesContract.get, ({ respond }) => {
    return respond(200, {
      ...hostedSiteArtifactDetail(site, {
        siteId: site.id,
        slug: "dashboard",
        url: "https://pv-dashboard.okou.app/",
      }),
      isOwner: false,
    });
  });
  await setupPage({ context, path: "/artifacts?collection=favorites" });
  await requested.promise;
  click(await findArtifactAction(site.title));
  await expect(
    screen.findByTestId("artifact-sidebar"),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByTestId("artifact-catalog-kind-cover-hosted-site"),
  ).toBeInTheDocument();
  expect(screen.queryByText("Artifact unavailable")).not.toBeInTheDocument();
});

test("Returning to Favorites waits for fresh access before showing a shared card", async () => {
  const title = "Shared cover.png";
  const initialCover = "https://covers.example.test/initial.png";
  const renewedCover = "https://covers.example.test/renewed.png";
  const renewStarted = context.mocks.deferred<void>();
  const releaseRenewal = context.mocks.deferred<void>();
  let reads = 0;
  context.mocks.api(artifactFavoritesContract.list, async ({ respond }) => {
    reads += 1;
    const thumbnail = reads === 1 ? initialCover : renewedCover;
    if (thumbnail === renewedCover) {
      renewStarted.resolve();
      await releaseRenewal.promise;
    }
    return respond(200, {
      favorites: [
        {
          ...favorite(SHARED_ID, title, "2026-11-27T10:00:00Z"),
          artifact: artifact({
            id: SHARED_ID,
            title,
            kind: "image",
            thumbnail: { url: thumbnail },
          }),
        },
      ],
      nextCursor: null,
    });
  });
  serveArtifactDirectory(context, [artifact({ title: "Own notes.txt" })]);
  await setupPage({
    context,
    path: "/artifacts?collection=favorites",
  });
  const cover = () => {
    return within(screen.getByRole("article", { name: title })).getByTestId(
      "artifact-catalog-thumbnail",
    );
  };
  await waitFor(() => {
    expect(cover()).toHaveAttribute("src", initialCover);
  });
  click(favoritesToggle());
  await findArtifactAction("Own notes.txt");
  click(favoritesToggle());
  await renewStarted.promise;
  expect(screen.queryByRole("article", { name: title })).toBeNull();
  releaseRenewal.resolve();
  await waitFor(() => {
    expect(cover()).toHaveAttribute("src", renewedCover);
  });
  expect(reads).toBe(2);
});

test("Library menus toggle a favorite and only the toast action opens Favorites", async () => {
  let favorited = false;
  const document = artifact({ id: OWN_ID, title: "Launch plan.txt" });
  serveArtifactDirectory(context, [document]);
  context.mocks.api(artifactFavoritesContract.status, ({ query, respond }) => {
    expect(query.artifactIds).toBe(OWN_ID);
    return respond(200, { favorites: { [OWN_ID]: favorited } });
  });
  context.mocks.api(artifactFavoritesContract.create, ({ body, respond }) => {
    expect(body).toStrictEqual({ artifactId: OWN_ID });
    favorited = true;
    return respond(200, { artifactId: OWN_ID, favorited: true });
  });
  context.mocks.api(artifactFavoritesContract.remove, ({ params, respond }) => {
    expect(params.artifactId).toBe(OWN_ID);
    favorited = false;
    return respond(200, { artifactId: OWN_ID, favorited: false });
  });
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    return respond(200, {
      favorites: favorited
        ? [favorite(OWN_ID, document.title, "2026-11-27T10:00:00Z")]
        : [],
      nextCursor: null,
    });
  });
  await setupPage({ context, path: "/artifacts" });
  await expect(findArtifactAction(document.title)).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toBeEnabled();
  const card = screen.getByRole("article", { name: document.title });
  click(getButtonByName("More artifact actions", card));
  let menu = await screen.findByRole("menu");
  click(menuItem("Add to favorites", menu));
  await expect(
    screen.findByText("Added to favorites"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/artifacts");
  expect(new URLSearchParams(location.search).get("collection")).toBeNull();
  click(getButtonByName("View favorites"));
  await waitFor(() => {
    expect(favoritesToggle()).toHaveAttribute("aria-pressed", "true");
  });
  await expect(findArtifactAction(document.title)).resolves.toBeInTheDocument();
  expect(getRadioByName("Grid view", getCatalogMain())).toHaveAttribute(
    "aria-checked",
    "true",
  );
  expect(
    within(getCatalogViewport()).queryByText("Favorited"),
  ).not.toBeInTheDocument();
  click(
    getButtonByName(
      "More artifact actions",
      screen.getByRole("article", { name: document.title }),
    ),
  );
  menu = await screen.findByRole("menu");
  click(menuItem("Remove from favorites", menu));
  await expect(
    screen.findByText("Removed from favorites"),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("No favorites yet"),
  ).resolves.toBeInTheDocument();
});

test.each(["Grid view", "List view"])(
  "Favorites verifies owner actions and confirms deletion in %s",
  async (view) => {
    const document = artifact({ id: OWN_ID, title: "My brief.txt" });
    const sourceId = "a0000000-0000-4000-a000-000000000010";
    const requested = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    let deleted = false;
    context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
      return respond(200, {
        favorites: [
          favorite(
            OWN_ID,
            deleted ? null : document.title,
            "2026-11-27T10:00:00Z",
          ),
        ],
        nextCursor: null,
      });
    });
    context.mocks.api(
      artifactCatalogContract.get,
      async ({ params, respond }) => {
        expect(params.artifactId).toBe(OWN_ID);
        if (!requested.settled()) {
          requested.resolve();
        }
        await release.promise;
        return respond(200, {
          ...fileArtifactDetail(document, {
            contentType: "text/plain",
            fileId: OWN_ID,
            filename: document.title,
            url: "https://files.example.test/my-brief.txt",
          }),
          sourceChatThreadId: sourceId,
        });
      },
    );
    context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
      expect(params.artifactId).toBe(OWN_ID);
      deleted = true;
      return respond(200, { deleted: true });
    });
    await setupPage({
      context,
      path: "/artifacts?collection=favorites",
    });
    await expect(
      findArtifactAction(document.title),
    ).resolves.toBeInTheDocument();
    click(getRadioByName(view, getCatalogMain()));
    await waitFor(() => {
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
    });
    const item = getButtonByName(
      `Preview ${document.title}`,
      getCatalogViewport(),
    ).closest<HTMLElement>("article, tr");
    if (!item) {
      throw new Error("Expected the favorite item");
    }
    const trigger = getButtonByName("More artifact actions", item);
    click(trigger);
    let menu = await screen.findByRole("menu");
    await requested.promise;
    expect(
      queryAllByRoleFast("menuitem", menu).map((action) => {
        return action.textContent?.trim();
      }),
    ).toStrictEqual(["Remove from favorites"]);
    release.resolve();
    await waitFor(() => {
      expect(menuItem("Delete", menu)).toBeInTheDocument();
    });
    expect(
      queryAllByRoleFast("menuitem", menu).map((action) => {
        return action.textContent?.trim();
      }),
    ).toStrictEqual(["Remove from favorites", "Open source", "Delete"]);
    const source = menuItem("Open source", menu);
    expect(source.tagName).toBe("A");
    expect(source).toHaveAttribute("href", `/chats/${sourceId}`);
    click(menuItem("Delete", menu));
    const cancelled = await screen.findByRole("dialog", {
      name: `Delete ${document.title}?`,
    });
    click(getButtonByName("Cancel", cancelled));
    await waitFor(() => {
      expect(cancelled).not.toBeInTheDocument();
      expect(trigger).toHaveFocus();
    });
    click(trigger);
    menu = await screen.findByRole("menu");
    await waitFor(() => {
      expect(menuItem("Delete", menu)).toBeInTheDocument();
    });
    click(menuItem("Delete", menu));
    const confirmation = await screen.findByRole("dialog", {
      name: `Delete ${document.title}?`,
    });
    click(getButtonByName("Delete", confirmation));
    await expect(
      screen.findByText("Artifact deleted"),
    ).resolves.toBeInTheDocument();
    await expect(
      screen.findByText("Unavailable artifact"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(confirmation).not.toBeInTheDocument();
      expect(getCatalogViewport()).toHaveFocus();
    });
    expect(favoritesToggle()).toHaveAttribute("aria-pressed", "true");
  },
);

test("A shared favorite never inherits the previous owner's menu actions and can still be removed", async () => {
  const own = artifact({ id: OWN_ID, title: "My brief.txt" });
  const shared = artifact({ id: SHARED_ID, title: "Shared research.txt" });
  const sourceId = "a0000000-0000-4000-a000-000000000010";
  const releaseDenial = context.mocks.deferred<void>();
  const denied = context.mocks.deferred<void>();
  let removed = false;
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    return respond(200, {
      favorites: [
        favorite(OWN_ID, own.title, "2026-11-27T10:00:00Z"),
        ...(removed
          ? []
          : [favorite(SHARED_ID, shared.title, "2026-11-27T12:00:00Z")]),
      ],
      nextCursor: null,
    });
  });
  context.mocks.api(
    artifactCatalogContract.get,
    async ({ params, respond }) => {
      if (params.artifactId === SHARED_ID) {
        await releaseDenial.promise;
        denied.resolve();
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Artifact not found" },
        });
      }
      return respond(200, {
        ...fileArtifactDetail(own, {
          contentType: "text/plain",
          fileId: OWN_ID,
          filename: own.title,
          url: "https://files.example.test/my-brief.txt",
        }),
        sourceChatThreadId: sourceId,
      });
    },
  );
  context.mocks.api(artifactFavoritesContract.remove, ({ params, respond }) => {
    expect(params.artifactId).toBe(SHARED_ID);
    removed = true;
    return respond(200, { artifactId: SHARED_ID, favorited: false });
  });
  await setupPage({
    context,
    path: "/artifacts?collection=favorites",
  });
  await expect(findArtifactAction(own.title)).resolves.toBeInTheDocument();
  const ownTrigger = getButtonByName(
    "More artifact actions",
    screen.getByRole("article", { name: own.title }),
  );
  click(ownTrigger);
  const ownMenu = await screen.findByRole("menu");
  await waitFor(() => {
    expect(menuItem("Delete", ownMenu)).toBeInTheDocument();
  });
  expect(
    queryAllByRoleFast("menuitem", ownMenu).map((action) => {
      return action.textContent?.trim();
    }),
  ).toStrictEqual(["Remove from favorites", "Open source", "Delete"]);
  expect(menuItem("Open source", ownMenu)).toHaveAttribute(
    "href",
    `/chats/${sourceId}`,
  );
  click(ownTrigger);
  click(
    getButtonByName(
      "More artifact actions",
      screen.getByRole("article", { name: shared.title }),
    ),
  );
  const sharedMenu = await screen.findByRole("menu");
  expect(
    queryAllByRoleFast("menuitem", sharedMenu).map((action) => {
      return action.textContent?.trim();
    }),
  ).toStrictEqual(["Remove from favorites"]);
  await act(async () => {
    releaseDenial.resolve();
    await denied.promise;
  });
  expect(sharedMenu).toBeInTheDocument();
  expect(
    queryAllByRoleFast("menuitem", sharedMenu).map((action) => {
      return action.textContent?.trim();
    }),
  ).toStrictEqual(["Remove from favorites"]);
  click(menuItem("Remove from favorites", sharedMenu));
  await expect(
    screen.findByText("Removed from favorites"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(
      screen.queryByRole("article", { name: shared.title }),
    ).not.toBeInTheDocument();
  });
  expect(screen.getByRole("article", { name: own.title })).toBeInTheDocument();
});

test("Favorites keeps own, shared, and unavailable entries in favorite order and removes unavailable entries without target access", async () => {
  let entries = [
    favorite(SHARED_ID, "Shared research.txt", "2026-11-27T12:00:00Z"),
    favorite(UNAVAILABLE_ID, null, "2026-11-27T11:00:00Z"),
    favorite(OWN_ID, "My brief.txt", "2026-11-27T10:00:00Z"),
  ];
  context.mocks.api(artifactFavoritesContract.list, ({ query, respond }) => {
    expect(query.limit).toBe(50);
    return respond(200, { favorites: entries, nextCursor: null });
  });
  context.mocks.api(artifactFavoritesContract.remove, ({ params, respond }) => {
    expect(params.artifactId).toBe(UNAVAILABLE_ID);
    entries = entries.filter((entry) => {
      return entry.artifactId !== params.artifactId;
    });
    return respond(200, { artifactId: params.artifactId, favorited: false });
  });
  await setupPage({
    context,
    path: "/artifacts?collection=favorites",
  });
  await expect(
    findArtifactAction("Shared research.txt"),
  ).resolves.toBeInTheDocument();
  expect(
    within(getCatalogViewport())
      .getAllByRole("article")
      .map((card) => {
        return card.getAttribute("aria-label");
      }),
  ).toStrictEqual([
    "Shared research.txt",
    "Unavailable artifact",
    "My brief.txt",
  ]);
  const unavailable = screen.getByRole("article", {
    name: "Unavailable artifact",
  });
  click(getButtonByName("More artifact actions", unavailable));
  const menu = await screen.findByRole("menu");
  expect(
    queryAllByRoleFast("menuitem", menu).map((item) => {
      return item.textContent?.trim();
    }),
  ).toStrictEqual(["Remove from favorites"]);
  click(menuItem("Remove from favorites", menu));
  await expect(
    screen.findByText("Removed from favorites"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(
      screen.queryByRole("article", { name: "Unavailable artifact" }),
    ).not.toBeInTheDocument();
  });
  click(getRadioByName("List view", getCatalogMain()));
  await expect(screen.findByRole("table")).resolves.toBeInTheDocument();
  expect(
    within(screen.getByRole("table"))
      .getAllByRole("row")
      .slice(1)
      .map((row) => {
        return row.textContent;
      }),
  ).toStrictEqual([
    expect.stringContaining("Shared research.txt"),
    expect.stringContaining("My brief.txt"),
  ]);
});

test("A shared favorite uses viewer-authorized detail without Delete, Share, or Drive management", async () => {
  const shared = artifact({
    id: SHARED_ID,
    kind: "image",
    title: "Shared sketch.png",
  });
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    return respond(200, {
      favorites: [
        {
          artifactId: SHARED_ID,
          createdAt: "2026-11-27T12:00:00Z",
          artifact: shared,
        },
      ],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactFavoritesContract.get, ({ params, respond }) => {
    expect(params.artifactId).toBe(SHARED_ID);
    const detail: ArtifactFavoriteDetail = {
      id: SHARED_ID,
      title: shared.title,
      thumbnail: null,
      createdAt: "2026-01-01T00:00:00Z",
      updatedAt: "2026-01-01T00:00:00Z",
      kind: "image",
      model: null,
      provider: null,
      isOwner: false,
      file: {
        id: SHARED_ID,
        filename: shared.title,
        contentType: "image/png",
        size: 100,
        url: "https://files.example.test/shared-sketch.png",
        previewImageUrl: null,
      },
    };
    return respond(200, detail);
  });
  context.mocks.api(artifactFavoritesContract.status, ({ query, respond }) => {
    expect(query.artifactIds).toBe(SHARED_ID);
    return respond(200, { favorites: { [SHARED_ID]: true } });
  });
  await setupPage({
    context,
    path: "/artifacts?collection=favorites",
  });
  click(await findArtifactAction(shared.title));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(sidebar).findByRole("img", { name: shared.title }),
  ).resolves.toBeInTheDocument();
  const reader = await within(sidebar).findByTestId(
    "artifact-sidebar-open-external",
  );
  expect(reader).toHaveAttribute(
    "href",
    artifactReferencePath(SHARED_ID, shared.title),
  );
  expect(queryButtonByName("Share artifact", sidebar)).toBeUndefined();
  await waitFor(() => {
    expect(getButtonByName("More artifact actions", sidebar)).toBeEnabled();
  });
  click(getButtonByName("More artifact actions", sidebar));
  let menu = await screen.findByRole("menu");
  expect(
    queryAllByRoleFast("menuitem", menu).map((item) => {
      return item.textContent?.trim();
    }),
  ).toStrictEqual(["Remove from favorites"]);
  click(getButtonByName("More artifact actions", sidebar));
  click(getButtonByName("Download artifact", sidebar));
  menu = await screen.findByRole("menu");
  expect(
    queryAllByRoleFast("menuitem", menu).map((item) => {
      return item.textContent?.trim();
    }),
  ).toStrictEqual(["Download"]);
});

test("A copied favorite preview in the regular library checks current access and favorite status", async () => {
  const site = artifact({
    id: SHARED_ID,
    kind: "hosted-site",
    title: "Shared dashboard",
  });

  context.mocks.api(artifactFavoritesContract.get, ({ respond }) => {
    return respond(200, {
      ...hostedSiteArtifactDetail(site, {
        siteId: site.id,
        slug: "dashboard",
        url: "https://pv-dashboard.okou.app/",
      }),
      isOwner: false,
    });
  });
  context.mocks.api(artifactFavoritesContract.status, ({ respond }) => {
    return respond(200, { favorites: { [SHARED_ID]: false } });
  });
  await setupPage({
    context,
    path:
      "/artifacts?pnl_type=artifact&pnl_artifactSource=favorite&pnl_artifactId=" +
      site.id,
  });
  const sidebar = await screen.findByTestId("artifact-sidebar");
  expect(queryButtonByName("Share artifact", sidebar)).toBeUndefined();
  await waitFor(() => {
    expect(getButtonByName("More artifact actions", sidebar)).toBeEnabled();
  });
  click(getButtonByName("More artifact actions", sidebar));
  expect(
    menuItem("Add to favorites", await screen.findByRole("menu")),
  ).toBeInTheDocument();
});

test("Favorites preserves category and search filters and lets an empty filtered page continue with its cursor", async () => {
  context.mocks.api(artifactFavoritesContract.list, ({ query, respond }) => {
    expect(query.category).toBe("image");
    expect(query.keyword).toBe("sketch");
    if (!query.cursor) {
      return respond(200, { favorites: [], nextCursor: "next-readable-page" });
    }
    expect(query.cursor).toBe("next-readable-page");
    return respond(200, {
      favorites: [
        favorite(SHARED_ID, "Matching sketch.png", "2026-11-27T12:00:00Z"),
      ],
      nextCursor: null,
    });
  });
  await setupPage({
    context,
    path: "/artifacts?collection=favorites&category=image&q=sketch",
  });
  await expect(
    screen.findByText("Load more to keep browsing your favorites."),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toHaveValue("sketch");
  click(getButtonByName("Load more", getCatalogViewport()));
  await expect(
    findArtifactAction("Matching sketch.png"),
  ).resolves.toBeInTheDocument();
});

test("Switching collections shows the loading skeleton until the new collection answers, and Favorites disables sorting", async () => {
  const document = artifact({ id: OWN_ID, title: "Launch plan.txt" });
  const favoritesRequested = context.mocks.deferred<void>();
  const favoritesAnswered = context.mocks.deferred<void>();
  let title = "Obsolete prefetch.txt";
  serveArtifactDirectory(
    context,
    acrossPages(document, artifact({ id: SHARED_ID })),
  );
  context.mocks.api(artifactFavoritesContract.status, ({ respond }) => {
    return respond(200, { favorites: { [OWN_ID]: false } });
  });
  context.mocks.api(artifactFavoritesContract.list, async ({ respond }) => {
    const requestedTitle = title;
    if (!favoritesRequested.settled()) {
      favoritesRequested.resolve();
    }
    await favoritesAnswered.promise;
    return respond(200, {
      favorites: [favorite(SHARED_ID, requestedTitle, "2026-11-27T10:00:00Z")],
      nextCursor: null,
    });
  });
  await setupPage({ context, path: "/artifacts" });
  await expect(findArtifactAction(document.title)).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toBeEnabled();
  expect(getButtonByName("Load more", getCatalogMain())).toBeInTheDocument();

  expect(favoritesRequested.settled()).toBeFalsy();
  title = "Starred brief.txt";
  click(favoritesToggle());
  await favoritesRequested.promise;

  // Neither the previous collection nor a premature empty state stands in
  // for Favorites while they load.
  await waitFor(() => {
    expect(favoritesToggle()).toHaveAttribute("aria-pressed", "true");
    expect(
      screen.getByRole("status", { name: "Loading artifacts" }),
    ).toBeVisible();
  });
  expect(
    queryButtonByName(`Preview ${document.title}`, getCatalogViewport()),
  ).toBeUndefined();
  expect(queryButtonByName("Load more", getCatalogMain())).toBeUndefined();
  expect(screen.queryByText("No favorites yet")).not.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toBeDisabled();

  favoritesAnswered.resolve();
  await expect(
    findArtifactAction("Starred brief.txt"),
  ).resolves.toBeInTheDocument();
  expect(
    screen.queryByRole("status", { name: "Loading artifacts" }),
  ).not.toBeInTheDocument();
  expect(favoritesToggle()).toHaveAttribute("aria-pressed", "true");
  expect(screen.queryByText("Obsolete prefetch.txt")).not.toBeInTheDocument();

  click(favoritesToggle());
  await expect(findArtifactAction(document.title)).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toBeEnabled();
});

test("Paging through Library does not fetch Favorites and a failed first visit can be retried", async () => {
  const first = artifact({ title: "Latest list.txt" });
  const second = artifact({ id: crypto.randomUUID(), title: "Older list.txt" });
  let attempts = 0;
  serveArtifactDirectory(context, acrossPages(first, second));
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    attempts++;
    if (attempts === 1) {
      return respond(503, {
        error: {
          code: "INTERNAL_SERVER_ERROR",
          message: "Favorites unavailable",
        },
      });
    }
    return respond(200, {
      favorites: [
        favorite(SHARED_ID, "Recovered favorite.txt", "2026-11-27T10:00:00Z"),
      ],
      nextCursor: null,
    });
  });
  await setupPage({ context, path: "/artifacts" });
  await findArtifactAction(first.title);
  click(getButtonByName("Load more", getCatalogViewport()));
  await findArtifactAction(second.title);
  expect(attempts).toBe(0);
  expect(screen.queryByText("Couldn't load artifacts.")).toBeNull();
  click(favoritesToggle());
  await screen.findByText("Couldn't load artifacts.");
  click(getButtonByName("Try again", getCatalogViewport()));
  await expect(
    findArtifactAction("Recovered favorite.txt"),
  ).resolves.toBeEnabled();
});

test("Returning to an interrupted Favorites category reloads its first page", async () => {
  const pending = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const saved = favorite(OWN_ID, "Saved notes.txt", "2026-11-27T10:00:00Z");
  const old = favorite(SHARED_ID, "Old brief.txt", "2026-11-27T11:00:00Z");
  const revised = favorite(SHARED_ID, "Revised brief.txt", old.createdAt);
  let brief = old;
  context.mocks.api(
    artifactFavoritesContract.list,
    async ({ query, respond }) => {
      const item =
        query.category === "document" && !query.cursor ? brief : saved;
      if (item === old) {
        pending.resolve();
        await release.promise;
      }
      return respond(200, {
        favorites: [item],
        nextCursor: item === revised ? "older" : null,
      });
    },
  );
  await setupPage({ context, path: "/artifacts?collection=favorites" });
  await findArtifactAction("Saved notes.txt");
  click(categoryTab("Documents & PDF"));
  await pending.promise;
  click(categoryTab("All"));
  await findArtifactAction("Saved notes.txt");
  brief = revised;
  click(categoryTab("Documents & PDF"));
  await expect(findArtifactAction("Revised brief.txt")).resolves.toBeEnabled();
  release.resolve();
  click(getButtonByName("Load more", getCatalogViewport()));
  await findArtifactAction("Saved notes.txt");
  expect(screen.getByText("Revised brief.txt")).toBeInTheDocument();
});

test("A token refresh keeps the current Library entry available", async () => {
  const user = { id: "library-owner", fullName: "Library owner" };
  serveArtifactDirectory(context, [
    artifact({ id: OWN_ID, title: "Meeting notes.txt" }),
  ]);
  await setupPage({
    context,
    path: "/artifacts",
    auth: { user, session: { id: "library-session", token: "original" } },
  });
  await findArtifactAction("Meeting notes.txt");
  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(user, { id: "library-session", token: "renewed" });
    clerk.stateChanged();
  });
  expect(
    getButtonByName("Preview Meeting notes.txt", getCatalogViewport()),
  ).toBeEnabled();
});

test("Changing accounts cancels a pending Library deletion before the page reloads", async () => {
  const previous = artifact({ id: OWN_ID, title: "Old file.txt" });
  const pending = context.mocks.deferred<AbortSignal>();
  const finish = context.mocks.deferred<void>();
  serveArtifactDirectory(context, [previous]);
  context.mocks.api(
    artifactCatalogContract.delete,
    async ({ request, respond }) => {
      pending.resolve(request.signal);
      await finish.promise;
      return respond(200, { deleted: true });
    },
  );
  await setupPage({
    context,
    path: "/artifacts",
  });
  await findArtifactAction(previous.title);
  const row = screen.getByRole("article", { name: previous.title });
  click(getButtonByName("More artifact actions", row));
  click(menuItem("Delete", await screen.findByRole("menu")));
  const name = `Delete ${previous.title}?`;
  const dialog = await screen.findByRole("dialog", { name });
  click(getButtonByName("Delete", dialog));
  const signal = await pending.promise;
  expect(getButtonByName("Deleting…", dialog)).toBeDisabled();

  const clerk = context.mocks.clerk();
  act(() => {
    clerk.user(
      { id: "other", fullName: "Other" },
      { id: "new-session", token: "new" },
    );
    clerk.stateChanged();
  });
  finish.resolve();
  expect(signal.aborted).toBeTruthy();
  expect(screen.queryByRole("dialog", { name })).toBeNull();
  expect(row).not.toBeInTheDocument();
});
