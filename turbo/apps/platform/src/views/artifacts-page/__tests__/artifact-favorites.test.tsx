import { openArtifactCache } from "../../../signals/external/artifact-idb.ts";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import {
  artifactFavoritesContract,
  type ArtifactFavoriteDetail,
} from "@okouai/api-contracts/contracts/artifact-favorites";
import { act, screen, waitFor, within } from "@testing-library/react";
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

test("A missing cover falls back to the website icon without an error toast and the favorite still opens", async () => {
  const site = artifact({
    id: SHARED_ID,
    kind: "hosted-site",
    title: "My dashboard",
    thumbnail: { url: artifactReferencePath(OWN_ID, "cover.png") },
  });
  const requested = context.mocks.deferred<void>();
  serveArtifactDirectory(context, [site], null, [site.id]);
  context.mocks.api(artifactLibraryPreviewsContract.resolve, ({ respond }) => {
    requested.resolve();
    return respond(200, { previews: [] });
  });
  context.mocks.api(artifactFavoritesContract.get, ({ respond }) => {
    return respond(200, {
      ...hostedSiteArtifactDetail(site, {
        siteId: site.id,
        slug: "dashboard",
        url: "https://pv-dashboard.okou.app/",
      }),
      isOwner: true,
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

test("Library menus toggle a favorite and only the toast action opens Favorites", async () => {
  let favorited = false;
  const document = artifact({ id: OWN_ID, title: "Launch plan.txt" });
  let throughSeq = 0;
  context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
    const page = artifactSnapshot([document], null, favorited ? [OWN_ID] : []);
    return respond(200, {
      ...page,
      reset: query.since === undefined,
      upserts: query.since === undefined ? page.upserts : [],
      favorites: { ...page.favorites!, throughSeq },
    });
  });
  context.mocks.api(artifactFavoritesContract.create, ({ body, respond }) => {
    expect(body).toStrictEqual({ artifactId: OWN_ID });
    throughSeq++;
    favorited = true;
    return respond(200, { artifactId: OWN_ID, favorited: true });
  });
  context.mocks.api(artifactFavoritesContract.remove, ({ params, respond }) => {
    expect(params.artifactId).toBe(OWN_ID);
    throughSeq++;
    favorited = false;
    return respond(200, { artifactId: OWN_ID, favorited: false });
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
    context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
      const page = artifactSnapshot([document], null, [OWN_ID]);
      if (query.since === undefined) {
        return respond(200, page);
      }
      return respond(200, {
        ...page,
        reset: false,
        throughSeq: deleted ? 2 : 1,
        upserts: [],
        deletes: deleted && query.since === 1 ? [OWN_ID] : [],
        favorites: { ...page.favorites!, reset: false, upserts: [] },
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
      screen.findByText("No favorites yet"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(confirmation).not.toBeInTheDocument();
      expect(getCatalogViewport()).toHaveFocus();
    });
    expect(favoritesToggle()).toHaveAttribute("aria-pressed", "true");
  },
);

test("An owner lookup that now fails cannot inherit the previous row's actions or prevent unstarring", async () => {
  const own = artifact({ id: OWN_ID, title: "My brief.txt" });
  const shared = artifact({ id: SHARED_ID, title: "Removed research.txt" });
  const sourceId = "a0000000-0000-4000-a000-000000000010";
  const releaseDenial = context.mocks.deferred<void>();
  const denied = context.mocks.deferred<void>();
  let removed = false;
  context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
    const page = artifactSnapshot([own, shared], null, [OWN_ID, SHARED_ID]);
    if (query.since === undefined) {
      return respond(200, page);
    }
    return respond(200, {
      ...page,
      reset: false,
      upserts: [],
      favorites: {
        reset: false,
        throughSeq: removed ? 3 : 2,
        more: false,
        upserts: [],
        deletes: removed && query.favoritesSince === 2 ? [SHARED_ID] : [],
      },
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

test("A shared favorite uses viewer-authorized detail without Delete, Share, or Drive management", async () => {
  const shared = artifact({
    id: SHARED_ID,
    kind: "image",
    title: "Shared sketch.png",
  });
  serveArtifactDirectory(context, [], null, [SHARED_ID]);
  let revoked = false;
  context.mocks.api(artifactFavoritesContract.get, ({ params, respond }) => {
    expect(params.artifactId).toBe(SHARED_ID);
    if (revoked) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Artifact not found" },
      });
    }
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
  await setupPage({
    context,
    path:
      "/artifacts?collection=favorites&pnl_type=artifact&pnl_artifactSource=favorite&pnl_artifactId=" +
      SHARED_ID,
  });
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

  // The favorite still exists. Only the fresh detail lookup can revoke the open preview.
  revoked = true;
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: SHARED_ID });
  });
  await screen.findByText("This artifact is no longer available.");
  expect(screen.queryByRole("img", { name: shared.title })).toBeNull();
  expect(screen.queryByTestId("artifact-sidebar-open-external")).toBeNull();
  expect(screen.queryByText(shared.title)).toBeNull();
  expect(screen.getByText("No favorites yet")).toBeInTheDocument();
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

test("Favorites filters a multi-page directory locally and disables creation sorting", async () => {
  const document = artifact({ id: OWN_ID, title: "Launch plan.txt" });
  const saved = artifact({ id: SHARED_ID, title: "Starred brief.txt" });
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(
      200,
      artifactSnapshot(acrossPages(document, saved), null, [saved.id]),
    );
  });
  await setupPage({ context, path: "/artifacts" });
  await findArtifactAction(document.title);
  expect(getButtonByName("Load more", getCatalogMain())).toBeInTheDocument();
  click(favoritesToggle());
  await findArtifactAction(saved.title);
  expect(
    queryButtonByName(`Preview ${document.title}`, getCatalogViewport()),
  ).toBeUndefined();
  expect(queryButtonByName("Load more", getCatalogMain())).toBeUndefined();
  expect(screen.queryByText("No favorites yet")).not.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toBeDisabled();
  click(favoritesToggle());
  await expect(findArtifactAction(document.title)).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toBeEnabled();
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
