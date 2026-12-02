import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  artifactFavoritesContract,
  type ArtifactFavorite,
  type ArtifactFavoriteDetail,
} from "@okouai/api-contracts/contracts/artifact-favorites";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { act, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";

import {
  click,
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
  queryButtonByName,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
const OWN_ID = "a0000000-0000-4000-a000-000000000001";
const SHARED_ID = "a0000000-0000-4000-a000-000000000002";
const UNAVAILABLE_ID = "a0000000-0000-4000-a000-000000000003";
const features = Object.freeze({
  [FeatureSwitchKey.ArtifactLibrary]: true,
});

function menuItem(name: string, menu: HTMLElement): HTMLElement {
  const item = queryAllByRoleFast("menuitem", menu).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!item) {
    throw new Error(`Expected menu item "${name}"`);
  }
  return item;
}

function collection(name: string): HTMLElement {
  return getButtonByName(
    name,
    screen.getByRole("group", { name: "Artifact collections" }),
  );
}

function libraryItem(title: string): HTMLElement {
  const item = getButtonByName(
    `Preview ${title}`,
    getCatalogViewport(),
  ).closest<HTMLElement>("article, tr");
  if (!item) {
    throw new Error(`Expected the Library item "${title}"`);
  }
  return item;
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
  "Library shows initial and appended cards while favorite status is pending in %s",
  async (view) => {
    const firstStatus = context.mocks.deferred<void>();
    const appendedStatus = context.mocks.deferred<void>();
    const firstPage = artifact({ id: OWN_ID, title: "Launch brief.txt" });
    const nextPage = artifact({ id: SHARED_ID, title: "Launch plan.txt" });
    const unknown = artifact({ id: UNAVAILABLE_ID, title: "Launch notes.txt" });
    context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
      return respond(200, {
        artifacts: query.cursor ? [nextPage, unknown] : [firstPage],
        nextCursor: query.cursor ? null : "launch-plan-page",
      });
    });
    context.mocks.api(
      artifactFavoritesContract.status,
      async ({ query, respond }) => {
        const ids = query.artifactIds.split(",");
        await (ids.includes(OWN_ID)
          ? firstStatus.promise
          : appendedStatus.promise);
        return respond(200, {
          favorites: Object.fromEntries(
            ids
              .filter((id) => {
                return id !== UNAVAILABLE_ID;
              })
              .map((id) => {
                return [id, id === OWN_ID];
              }),
          ),
        });
      },
    );

    await setupPage({ context, path: "/artifacts", featureSwitches: features });
    await expect(
      findArtifactAction(firstPage.title),
    ).resolves.toBeInTheDocument();
    if (view === "List view") {
      click(getButtonByName(view, getCatalogMain()));
    }
    await waitFor(() => {
      expect(getButtonByName(view, getCatalogMain())).toHaveAttribute(
        "aria-pressed",
        "true",
      );
    });
    const trigger = getButtonByName(
      "More artifact actions",
      libraryItem(firstPage.title),
    );
    click(trigger);
    const menu = await screen.findByRole("menu");
    expect(menuItem("Favorites", menu)).toHaveAttribute(
      "aria-disabled",
      "true",
    );
    expect(menuItem("Favorites", menu)).toHaveAttribute("aria-busy", "true");
    expect(menuItem("Delete", menu)).toBeInTheDocument();
    click(trigger);
    click(getButtonByName("Load more", getCatalogViewport()));

    await expect(
      findArtifactAction(nextPage.title),
    ).resolves.toBeInTheDocument();
    for (const artifact of [firstPage, nextPage, unknown]) {
      const item = libraryItem(artifact.title);
      const pending = getButtonByName("Favorites", item);
      expect(pending).toBeDisabled();
      expect(pending).toHaveAttribute("aria-busy", "true");
      expect(pending).not.toHaveAttribute("aria-pressed");
      expect(queryButtonByName("Add to favorites", item)).toBeUndefined();
      expect(queryButtonByName("Remove from favorites", item)).toBeUndefined();
      expect(getButtonByName(`Preview ${artifact.title}`, item)).toBeEnabled();
    }

    firstStatus.resolve();
    await waitFor(() => {
      const star = getButtonByName(
        "Remove from favorites",
        libraryItem(firstPage.title),
      );
      expect(star).toBeEnabled();
      expect(star).toHaveAttribute("aria-pressed", "true");
    });
    expect(
      getButtonByName("Favorites", libraryItem(nextPage.title)),
    ).toBeDisabled();
    appendedStatus.resolve();
    await waitFor(() => {
      const star = getButtonByName(
        "Add to favorites",
        libraryItem(nextPage.title),
      );
      expect(star).toBeEnabled();
      expect(star).toHaveAttribute("aria-pressed", "false");
    });
    const unknownItem = libraryItem(unknown.title);
    expect(queryButtonByName("Favorites", unknownItem)).toBeUndefined();
    expect(queryButtonByName("Add to favorites", unknownItem)).toBeUndefined();
    expect(
      queryButtonByName("Remove from favorites", unknownItem),
    ).toBeUndefined();
    expect(getButtonByName("More artifact actions", unknownItem)).toBeEnabled();
    expect(
      getButtonByName("Remove from favorites", libraryItem(firstPage.title)),
    ).toHaveAttribute("aria-pressed", "true");
  },
);

test.each(["Grid view", "List view"])(
  "Library direct stars toggle favorites in %s while preserving loaded pages, preview, and collection",
  async (view) => {
    let favorited = false;
    const document = artifact({ id: OWN_ID, title: "Launch plan.txt" });
    const firstPage = artifact({ id: SHARED_ID, title: "Launch brief.txt" });
    context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
      return respond(200, {
        artifacts: query.cursor ? [document] : [firstPage],
        nextCursor: query.cursor ? null : "launch-plan-page",
      });
    });
    context.mocks.api(
      artifactFavoritesContract.status,
      ({ query, respond }) => {
        return respond(200, {
          favorites: Object.fromEntries(
            query.artifactIds.split(",").map((id) => {
              return [id, id === OWN_ID && favorited];
            }),
          ),
        });
      },
    );
    context.mocks.api(artifactFavoritesContract.create, ({ body, respond }) => {
      expect(body).toStrictEqual({ artifactId: OWN_ID });
      favorited = true;
      return respond(200, { artifactId: OWN_ID, favorited: true });
    });
    context.mocks.api(
      artifactFavoritesContract.remove,
      ({ params, respond }) => {
        expect(params.artifactId).toBe(OWN_ID);
        favorited = false;
        return respond(200, { artifactId: OWN_ID, favorited: false });
      },
    );
    await setupPage({ context, path: "/artifacts", featureSwitches: features });
    await expect(
      findArtifactAction(firstPage.title),
    ).resolves.toBeInTheDocument();
    const viewport = getCatalogViewport();
    click(getButtonByName("Load more", viewport));
    await expect(
      findArtifactAction(document.title),
    ).resolves.toBeInTheDocument();
    if (view === "List view") {
      click(getButtonByName(view, getCatalogMain()));
    }
    await waitFor(() => {
      expect(getButtonByName(view, getCatalogMain())).toHaveAttribute(
        "aria-pressed",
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
      await waitFor(() => {
        expect(getButtonByName(action, item)).toBeEnabled();
      });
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
      expect(collection("Your artifacts")).toHaveAttribute(
        "aria-pressed",
        "true",
      );
      expect(collection("Favorites")).toHaveAttribute("aria-pressed", "false");
      expect(location.pathname).toBe("/artifacts");
      expect(location.search).toBe("");
      expect(
        screen.queryByRole("complementary", { name: "Artifact" }),
      ).not.toBeInTheDocument();
      expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    }
  },
);

test("Library appends a page despite favorite status failure and recovers only its favorite actions", async () => {
  const firstPage = artifact({ id: OWN_ID, title: "Launch brief.txt" });
  const nextPage = artifact({ id: SHARED_ID, title: "Launch plan.txt" });
  const recoveredStatus = context.mocks.deferred<void>();
  let statusUnavailable = true;
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    return respond(200, {
      artifacts: query.cursor ? [nextPage] : [firstPage],
      nextCursor: query.cursor ? null : "launch-plan-page",
    });
  });
  context.mocks.api(
    artifactFavoritesContract.status,
    async ({ query, respond }) => {
      const ids = query.artifactIds.split(",");
      if (ids.includes(SHARED_ID)) {
        if (statusUnavailable) {
          return respond(503, {
            error: {
              code: "INTERNAL_SERVER_ERROR",
              message: "Favorite status unavailable",
            },
          });
        }
        await recoveredStatus.promise;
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

  await setupPage({ context, path: "/artifacts", featureSwitches: features });
  await expect(
    findArtifactAction(firstPage.title),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(
      getButtonByName("Add to favorites", libraryItem(firstPage.title)),
    ).toBeEnabled();
  });
  click(getButtonByName("Load more", getCatalogViewport()));

  await expect(findArtifactAction(nextPage.title)).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(
      getButtonByName("Try again", libraryItem(nextPage.title)),
    ).toBeEnabled();
  });
  expect(
    getButtonByName("Add to favorites", libraryItem(firstPage.title)),
  ).toBeEnabled();
  const nextItem = libraryItem(nextPage.title);
  expect(queryButtonByName("Add to favorites", nextItem)).toBeUndefined();
  expect(queryButtonByName("Remove from favorites", nextItem)).toBeUndefined();
  expect(getButtonByName(`Preview ${nextPage.title}`, nextItem)).toBeEnabled();
  click(getButtonByName("More artifact actions", nextItem));
  const menu = await screen.findByRole("menu");
  expect(menuItem("Try again", menu)).toBeInTheDocument();
  click(menuItem("Delete", menu));
  const confirmation = await screen.findByRole("dialog", {
    name: `Delete ${nextPage.title}?`,
  });
  click(getButtonByName("Cancel", confirmation));
  await waitFor(() => {
    expect(confirmation).not.toBeInTheDocument();
  });

  statusUnavailable = false;
  click(getButtonByName("Try again", libraryItem(nextPage.title)));
  await waitFor(() => {
    expect(
      getButtonByName("Favorites", libraryItem(nextPage.title)),
    ).toBeDisabled();
  });
  expect(
    getButtonByName(`Preview ${firstPage.title}`, getCatalogViewport()),
  ).toBeEnabled();
  expect(
    getButtonByName(`Preview ${nextPage.title}`, getCatalogViewport()),
  ).toBeEnabled();
  recoveredStatus.resolve();
  await waitFor(() => {
    const star = getButtonByName(
      "Remove from favorites",
      libraryItem(nextPage.title),
    );
    expect(star).toBeEnabled();
    expect(star).toHaveAttribute("aria-pressed", "true");
  });
  expect(
    getButtonByName("Add to favorites", libraryItem(firstPage.title)),
  ).toBeEnabled();
});

test("Library menus toggle a favorite and only the toast action opens Favorites", async () => {
  let favorited = false;
  const document = artifact({ id: OWN_ID, title: "Launch plan.txt" });
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [document], nextCursor: null });
  });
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
  await setupPage({ context, path: "/artifacts", featureSwitches: features });
  await expect(findArtifactAction(document.title)).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toBeEnabled();
  const card = screen.getByRole("article", { name: document.title });
  click(getButtonByName("More artifact actions", card));
  let menu = await screen.findByRole("menu");
  await waitFor(() => {
    expect(menuItem("Add to favorites", menu)).not.toHaveAttribute(
      "aria-disabled",
      "true",
    );
  });
  click(menuItem("Add to favorites", menu));
  await expect(
    screen.findByText("Added to favorites"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/artifacts");
  expect(new URLSearchParams(location.search).get("collection")).toBeNull();
  click(getButtonByName("View favorites"));
  await waitFor(() => {
    expect(collection("Favorites")).toHaveAttribute("aria-pressed", "true");
  });
  await expect(findArtifactAction(document.title)).resolves.toBeInTheDocument();
  expect(getButtonByName("Grid view", getCatalogMain())).toHaveAttribute(
    "aria-pressed",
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
      featureSwitches: features,
    });
    await expect(
      findArtifactAction(document.title),
    ).resolves.toBeInTheDocument();
    click(getButtonByName(view, getCatalogMain()));
    await waitFor(() => {
      expect(getButtonByName(view, getCatalogMain())).toHaveAttribute(
        "aria-pressed",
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
    expect(collection("Favorites")).toHaveAttribute("aria-pressed", "true");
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
    featureSwitches: features,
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
    featureSwitches: features,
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
  click(getButtonByName("List view", getCatalogMain()));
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
  await setupPage({
    context,
    path: "/artifacts?collection=favorites",
    featureSwitches: features,
  });
  click(await findArtifactAction(shared.title));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(sidebar).findByRole("img", { name: shared.title }),
  ).resolves.toBeInTheDocument();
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

async function openExistingArtifactPage(
  featureSwitches: Partial<Record<FeatureSwitchKey, boolean>>,
) {
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ title: "Existing deck", kind: "presentation" })],
      nextCursor: null,
    });
  });
  await setupPage({
    context,
    path: "/artifacts?collection=favorites",
    featureSwitches,
  });
  await expect(
    findArtifactAction("Existing deck"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Favorites")).not.toBeInTheDocument();
}

test("The existing gallery stays usable when Artifact Library is disabled", async () => {
  await openExistingArtifactPage({
    [FeatureSwitchKey.ArtifactLibrary]: false,
  });
  expect(queryButtonByName("More artifact actions")).toBeUndefined();
  expect(queryButtonByName("Add to favorites")).toBeUndefined();
  expect(queryButtonByName("Remove from favorites")).toBeUndefined();
  expect(getButtonByName("Show presentation artifacts")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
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
    featureSwitches: features,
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
