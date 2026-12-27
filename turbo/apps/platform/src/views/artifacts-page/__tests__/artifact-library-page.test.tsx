import {
  artifactCatalogContract,
  type ArtifactCatalogListQuery,
  type ArtifactDetail,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { beforeEach, expect, test, vi } from "vitest";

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
  getRadioByName,
  queryButtonByName,
  mockArtifactCatalogViewport,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
beforeEach(mockArtifactCatalogViewport);
const FIRST_ID = "a0000000-0000-4000-a000-000000000001";
const SECOND_ID = "a0000000-0000-4000-a000-000000000002";
const THIRD_ID = "a0000000-0000-4000-a000-000000000003";
const SHARED_THREAD_ID = "b0000000-0000-4000-a000-000000000001";

function setupLibraryPage(path = "/artifacts") {
  return setupPage({
    context,
    path,
  });
}

function queryParams() {
  return new URLSearchParams(window.location.search);
}

function rowFor(title: string): HTMLElement {
  const row = getButtonByName(
    `Preview ${title}`,
    getCatalogViewport(),
  ).closest<HTMLElement>("tr, article");
  if (!row) {
    throw new Error(`Expected an artifact row for "${title}"`);
  }
  return row;
}

function getSortHeading(name: string): HTMLElement {
  const tableHead = getCatalogViewport().querySelector("thead");
  if (!tableHead) {
    throw new Error("Expected the artifact Library table headings");
  }
  const heading = queryAllByRoleFast("columnheader", tableHead).find(
    (column) => {
      return column.textContent?.trim() === name;
    },
  );
  if (!heading) {
    throw new Error(`Expected the Library sort heading "${name}"`);
  }
  return heading;
}

function getCreatedSortButton(): HTMLElement {
  const button = queryAllByRoleFast("button", getCatalogMain()).find(
    (candidate) => {
      return candidate.textContent?.trim().startsWith("Created Sort ");
    },
  );
  if (!button) {
    throw new Error("Expected the Library creation sort control");
  }
  return button;
}

async function showList() {
  click(getRadioByName("List view", getCatalogMain()));
  await waitFor(() => {
    expect(getSortHeading("Created")).toBeInTheDocument();
  });
}

function getCategoryTab(name: string): HTMLElement {
  const tabs = screen.getByRole("tablist", { name: "Type" });
  const tab = queryAllByRoleFast("tab", tabs).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!tab) {
    throw new Error(`Expected Library category tab "${name}"`);
  }
  return tab;
}

function getDeleteMenuItem(menu: HTMLElement): HTMLElement {
  const item = queryAllByRoleFast("menuitem", menu).find((candidate) => {
    return candidate.textContent?.trim() === "Delete";
  });
  if (!item) {
    throw new Error("Expected the row's Delete menu item");
  }
  return item;
}

function textDetail(id: string, title: string): ArtifactDetail {
  return {
    ...artifact({ id, title }),
    kind: "file",
    file: {
      id,
      filename: title,
      contentType: "text/plain",
      size: 1024,
      url: `https://artifacts.example.com/${title}`,
      previewImageUrl: null,
    },
  };
}

test("The Library defaults to the All category in grid view and supports a sortable list without opening a preview", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    expect(query).toStrictEqual({
      limit: 60,
      direction: "desc",
    });
    return respond(200, {
      artifacts: [
        artifact({ title: "legacy-plan.txt" }),
        artifact({
          id: SECOND_ID,
          kind: "image",
          title: "launch-image.png",
          createdAt: "2026-02-01T00:00:00Z",
          updatedAt: "2026-11-21T12:00:00Z",
        }),
      ],
      nextCursor: null,
    });
  });

  await setupPage({ context, path: "/artifacts" });

  await expect(
    findArtifactAction("legacy-plan.txt"),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByRole("heading", { name: "Artifacts", level: 1 }),
  ).toBeInTheDocument();
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toHaveValue("");
  expect(getRadioByName("Grid view", getCatalogMain())).toHaveAttribute(
    "aria-checked",
    "true",
  );
  expect(getCategoryTab("All")).toHaveAttribute("aria-selected", "true");
  expect(
    queryAllByRoleFast(
      "tab",
      screen.getByRole("tablist", { name: "Type" }),
    ).map((tab) => {
      return tab.textContent?.trim();
    }),
  ).toStrictEqual([
    "All",
    "Documents & PDF",
    "Presentations",
    "Websites",
    "Spreadsheets",
    "Images",
    "Videos",
    "Audio",
    "Other",
  ]);
  expect(
    screen.getByRole("article", { name: "legacy-plan.txt" }),
  ).toBeInTheDocument();
  expect(
    screen.getByRole("article", { name: "launch-image.png" }),
  ).toBeInTheDocument();
  expect(screen.queryByRole("table")).not.toBeInTheDocument();
  await showList();

  expect(getRadioByName("List view", getCatalogMain())).toHaveAttribute(
    "aria-checked",
    "true",
  );
  expect(getSortHeading("Created").closest("th")).toHaveAttribute(
    "aria-sort",
    "descending",
  );
  expect(
    getButtonByName("Created Sort ascending", getCatalogMain()),
  ).toHaveTextContent("Created");
  expect(
    queryAllByRoleFast(
      "columnheader",
      getSortHeading("Created").closest("table")!,
    ).map((heading) => {
      return heading.textContent?.trim();
    }),
  ).toStrictEqual(["Name", "Created", "Type", "More artifact actions"]);
  expect(
    queryAllByRoleFast("button", getCatalogMain()).filter((button) => {
      return button.textContent?.trim().startsWith("Created Sort ");
    }),
  ).toStrictEqual([getCreatedSortButton()]);
  expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
  expect(
    screen.queryByRole("complementary", { name: "Artifact" }),
  ).not.toBeInTheDocument();

  const legacyCells = queryAllByRoleFast("cell", rowFor("legacy-plan.txt"));
  expect(legacyCells[1]?.querySelector("time")).toHaveAttribute(
    "dateTime",
    "2026-01-01T00:00:00Z",
  );
  // The row keeps its type and date under the title for narrow layouts.
  expect(
    getButtonByName("Preview launch-image.png", rowFor("launch-image.png")),
  ).toHaveTextContent(/^launch-image\.pngImage · /);
  const imageCells = queryAllByRoleFast("cell", rowFor("launch-image.png"));
  expect(imageCells[1]?.querySelector("time")).toHaveAttribute(
    "dateTime",
    "2026-02-01T00:00:00Z",
  );

  expect(
    screen.getByRole("navigation", { name: "Sidebar" }),
  ).toBeInTheDocument();

  click(getRadioByName("Grid view", getCatalogMain()));
  await expect(
    screen.findByRole("article", { name: "legacy-plan.txt" }),
  ).resolves.toBeInTheDocument();
});

test("The view chooser keeps exactly one checked choice through clicks and arrow keys", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ title: "View selection.txt" })],
      nextCursor: null,
    });
  });
  await setupLibraryPage();
  await expect(
    findArtifactAction("View selection.txt"),
  ).resolves.toBeInTheDocument();
  const grid = getRadioByName("Grid view", getCatalogMain());
  const list = getRadioByName("List view", getCatalogMain());
  const user = userEvent.setup();
  expect(grid).toHaveAttribute("aria-checked", "true");
  expect(list).toHaveAttribute("aria-checked", "false");
  click(grid);
  expect(grid).toHaveAttribute("aria-checked", "true");
  expect(list).toHaveAttribute("aria-checked", "false");

  grid.focus();
  await user.keyboard("{ArrowRight}");
  await waitFor(() => {
    expect(list).toHaveAttribute("aria-checked", "true");
    expect(grid).toHaveAttribute("aria-checked", "false");
  });
  expect(list).toHaveFocus();
  await expect(screen.findByRole("table")).resolves.toBeInTheDocument();
  click(list);
  expect(list).toHaveAttribute("aria-checked", "true");
  expect(grid).toHaveAttribute("aria-checked", "false");

  await user.keyboard("{ArrowLeft}");
  await waitFor(() => {
    expect(grid).toHaveAttribute("aria-checked", "true");
    expect(list).toHaveAttribute("aria-checked", "false");
  });
  expect(grid).toHaveFocus();
  expect(screen.queryByRole("table")).not.toBeInTheDocument();
});

test("Search debounces to the latest keyword and finds matches outside the loaded page", async () => {
  const searchQueries: ArtifactCatalogListQuery[] = [];
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    if (query.keyword) {
      searchQueries.push(query);
      return respond(200, {
        artifacts: [
          artifact({ id: SECOND_ID, title: "Archived launch plan.txt" }),
        ],
        nextCursor: null,
      });
    }
    return respond(200, {
      artifacts: [artifact({ title: "Recently created notes.txt" })],
      nextCursor: "not-yet-loaded-page",
    });
  });

  await setupLibraryPage();

  await expect(
    findArtifactAction("Recently created notes.txt"),
  ).resolves.toBeInTheDocument();
  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  for (const value of ["l", "la", "lau", "laun", "launch"]) {
    fireEvent.change(search, { target: { value } });
    expect(search).toHaveValue(value);
  }

  await expect(
    findArtifactAction("Archived launch plan.txt"),
  ).resolves.toBeInTheDocument();
  expect(searchQueries).toStrictEqual([
    {
      limit: 60,
      keyword: "launch",
      direction: "desc",
    },
  ]);
  expect(queryParams().get("q")).toBe("launch");
  expect(
    screen.queryByText("Recently created notes.txt"),
  ).not.toBeInTheDocument();
  expect(queryButtonByName("Load more", getCatalogViewport())).toBeUndefined();
});

test("Clearing search cancels an unsettled keyword rather than reviving it later", async () => {
  const keywords: string[] = [];
  let unfiltered = 0;
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    if (query.keyword) {
      keywords.push(query.keyword);
      return respond(200, {
        artifacts: [artifact({ title: "Confirmed search result.txt" })],
        nextCursor: null,
      });
    }
    unfiltered += 1;
    return respond(200, {
      artifacts: [
        artifact({
          title: unfiltered === 1 ? "Initial notes.txt" : "Restored notes.txt",
        }),
      ],
      nextCursor: null,
    });
  });

  await setupLibraryPage();

  await expect(
    findArtifactAction("Initial notes.txt"),
  ).resolves.toBeInTheDocument();
  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  fireEvent.change(search, { target: { value: "discarded" } });
  click(getButtonByName("Clear search", getCatalogMain()));
  // The clear button leaves with the query; focus stays in the field.
  expect(search).toHaveFocus();

  await expect(
    findArtifactAction("Restored notes.txt"),
  ).resolves.toBeInTheDocument();
  expect(search).toHaveValue("");
  expect(queryParams().has("q")).toBeFalsy();
  await fill(search, "confirmed");

  await expect(
    findArtifactAction("Confirmed search result.txt"),
  ).resolves.toBeInTheDocument();
  expect(keywords).toStrictEqual(["confirmed"]);
});

test("Whitespace-only search and clearing it omit the keyword from the production request", async () => {
  let title = "Initial unfiltered notes.txt";
  context.mocks.api(
    artifactCatalogContract.list,
    ({ query, request, respond }) => {
      expect(query).toStrictEqual({
        limit: 60,
        kind: "file",
        direction: "asc",
      });
      expect(new URL(request.url).searchParams.has("keyword")).toBeFalsy();
      return respond(200, {
        artifacts: [artifact({ title })],
        nextCursor: null,
      });
    },
  );

  await setupLibraryPage("/artifacts?tab=file&direction=asc");

  await expect(
    findArtifactAction("Initial unfiltered notes.txt"),
  ).resolves.toBeInTheDocument();
  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  title = "Whitespace unfiltered notes.txt";
  await fill(search, "   ");

  await expect(
    findArtifactAction("Whitespace unfiltered notes.txt"),
  ).resolves.toBeInTheDocument();
  expect(search).toHaveValue("   ");
  title = "Cleared unfiltered notes.txt";
  click(getButtonByName("Clear search", getCatalogMain()));
  expect(search).toHaveFocus();

  await expect(
    findArtifactAction("Cleared unfiltered notes.txt"),
  ).resolves.toBeInTheDocument();
  expect(search).toHaveValue("");
  expect(queryParams().has("q")).toBeFalsy();
});

test("The Created toolbar control changes the server direction without losing the keyword", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    expect(query.keyword).toBe("launch");
    expect(query.kind).toBeUndefined();
    return respond(200, {
      artifacts: [artifact({ title: `launch-${query.direction}.txt` })],
      nextCursor: null,
    });
  });

  await setupLibraryPage("/artifacts?q=launch");

  await expect(
    findArtifactAction("launch-desc.txt"),
  ).resolves.toBeInTheDocument();
  await showList();
  for (const direction of ["asc", "desc"] as const) {
    click(getCreatedSortButton());

    await expect(
      findArtifactAction(`launch-${direction}.txt`),
    ).resolves.toBeInTheDocument();
    expect(getSortHeading("Created").closest("th")).toHaveAttribute(
      "aria-sort",
      direction === "asc" ? "ascending" : "descending",
    );
    expect(queryParams().get("direction")).toBe(direction);
    expect(queryParams().get("q")).toBe("launch");
  }
});

test("The Created toolbar control retains direction, kind and keyword across grid and list views", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    expect(query.kind).toBe("image");
    expect(query.keyword).toBe("launch");
    return respond(200, {
      artifacts: [
        artifact({ kind: "image", title: `created-${query.direction}.png` }),
      ],
      nextCursor: null,
    });
  });

  await setupLibraryPage("/artifacts?tab=image&q=launch&direction=asc");

  await expect(
    findArtifactAction("created-asc.png"),
  ).resolves.toBeInTheDocument();
  await showList();
  const compactSort = getButtonByName(
    "Created Sort descending",
    getCatalogMain(),
  );
  expect(compactSort).toHaveAccessibleName("Created Sort descending");
  compactSort.focus();
  const user = userEvent.setup();
  await user.keyboard("{Enter}");

  await expect(
    findArtifactAction("created-desc.png"),
  ).resolves.toBeInTheDocument();
  expect(getSortHeading("Created").closest("th")).toHaveAttribute(
    "aria-sort",
    "descending",
  );
  click(getRadioByName("Grid view", getCatalogMain()));
  await waitFor(() => {
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });
  getCreatedSortButton().focus();
  await user.keyboard(" ");

  await expect(
    findArtifactAction("created-asc.png"),
  ).resolves.toBeInTheDocument();
  await showList();
  expect(getSortHeading("Created").closest("th")).toHaveAttribute(
    "aria-sort",
    "ascending",
  );
  expect(queryParams().get("tab")).toBe("image");
  expect(queryParams().get("q")).toBe("launch");
  expect(queryParams().get("direction")).toBe("asc");
});

test.each(["category", "direction", "search"] as const)(
  "Changing %s resets the cursor and cancels an old page while retaining the other filters",
  async (change) => {
    const pagingStarted = context.mocks.deferred<void>();
    const pagingCancelled = context.mocks.deferred<void>();
    const releaseOldPage = context.mocks.deferred<void>();
    const oldPageFinished = context.mocks.deferred<void>();
    const initialQuery = {
      limit: 60,
      kind: "file",
      keyword: "launch",
      direction: "desc",
    } satisfies ArtifactCatalogListQuery;
    const changedQuery: ArtifactCatalogListQuery = {
      limit: 60,
      ...(change === "category" ? { category: "image" } : { kind: "file" }),
      direction: change === "direction" ? "asc" : "desc",
      keyword: change === "search" ? "roadmap" : "launch",
    };
    const matchesChangedQuery = (query: ArtifactCatalogListQuery) => {
      return (
        query.kind === changedQuery.kind &&
        query.category === changedQuery.category &&
        query.keyword === changedQuery.keyword &&
        query.direction === changedQuery.direction
      );
    };
    context.mocks.api(
      artifactCatalogContract.list,
      async ({ query, request, respond }) => {
        let expectedQuery: ArtifactCatalogListQuery = matchesChangedQuery(query)
          ? changedQuery
          : initialQuery;
        if (query.cursor === "old-page") {
          expectedQuery = { ...initialQuery, cursor: "old-page" };
        } else if (query.cursor === "current-page") {
          expectedQuery = { ...changedQuery, cursor: "current-page" };
        }
        expect(query).toStrictEqual(expectedQuery);
        if (query.cursor === "old-page") {
          request.signal.addEventListener(
            "abort",
            () => {
              pagingCancelled.resolve();
            },
            { once: true },
          );
          pagingStarted.resolve();
          await releaseOldPage.promise;
          oldPageFinished.resolve();
          return respond(200, {
            artifacts: [
              artifact({ id: THIRD_ID, title: "Discarded old page.txt" }),
            ],
            nextCursor: null,
          });
        }
        if (query.cursor === "current-page") {
          return respond(200, {
            artifacts: [
              artifact({
                id: THIRD_ID,
                kind: change === "category" ? "image" : "file",
                title: "Current next page.txt",
              }),
            ],
            nextCursor: null,
          });
        }
        if (matchesChangedQuery(query)) {
          return respond(200, {
            artifacts: [
              artifact({
                id: SECOND_ID,
                kind: change === "category" ? "image" : "file",
                title: "Current filtered result.txt",
              }),
            ],
            nextCursor: "current-page",
          });
        }
        return respond(200, {
          artifacts: [artifact({ title: "Initial filtered result.txt" })],
          nextCursor: "old-page",
        });
      },
    );

    await setupLibraryPage("/artifacts?tab=file&q=launch&direction=desc");

    await expect(
      findArtifactAction("Initial filtered result.txt"),
    ).resolves.toBeInTheDocument();
    await showList();
    click(getButtonByName("Load more", getCatalogViewport()));
    await pagingStarted.promise;

    if (change === "category") {
      click(getCategoryTab("Images"));
    } else if (change === "direction") {
      click(getCreatedSortButton());
    } else {
      await fill(
        screen.getByRole("searchbox", { name: "Search artifacts" }),
        "roadmap",
      );
    }

    await expect(
      findArtifactAction("Current filtered result.txt"),
    ).resolves.toBeInTheDocument();
    await pagingCancelled.promise;
    releaseOldPage.resolve();
    await oldPageFinished.promise;
    expect(
      screen.queryByText("Initial filtered result.txt"),
    ).not.toBeInTheDocument();

    click(getButtonByName("Load more", getCatalogViewport()));

    await expect(
      findArtifactAction("Current next page.txt"),
    ).resolves.toBeInTheDocument();
    expect(
      getButtonByName(
        "Preview Current filtered result.txt",
        getCatalogViewport(),
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Discarded old page.txt"),
    ).not.toBeInTheDocument();
    expect(queryParams().get("tab")).toBe(changedQuery.kind ?? null);
    expect(queryParams().get("category")).toBe(changedQuery.category ?? null);
    expect(queryParams().get("q")).toBe(changedQuery.keyword);
    expect(queryParams().get("direction")).toBe(changedQuery.direction);
  },
);

test("Cards open with Enter and Space, switch previews, and return focus without changing the Library query or scroll", async () => {
  const first = textDetail(FIRST_ID, "launch-plan.txt");
  const second = textDetail(SECOND_ID, "launch-checklist.txt");
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [first, second], nextCursor: null });
  });
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    return respond(200, params.artifactId === FIRST_ID ? first : second);
  });
  context.mocks.http.get(
    "https://artifacts.example.com/launch-plan.txt",
    () => {
      return HttpResponse.text("First launch preview");
    },
  );
  context.mocks.http.get(
    "https://artifacts.example.com/launch-checklist.txt",
    () => {
      return HttpResponse.text("Second launch preview");
    },
  );

  await setupLibraryPage(
    "/artifacts?tab=file&q=launch&direction=asc&view=keep",
  );

  await expect(
    findArtifactAction("launch-plan.txt"),
  ).resolves.toBeInTheDocument();
  const viewport = getCatalogViewport();
  viewport.scrollTop = 320;
  const firstRow = getButtonByName("Preview launch-plan.txt", viewport);
  const secondRow = getButtonByName("Preview launch-checklist.txt", viewport);
  const user = userEvent.setup();
  firstRow.focus();
  await user.keyboard("{Enter}");

  const preview = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(preview).findByText("First launch preview"),
  ).resolves.toBeInTheDocument();
  expect(firstRow).toHaveAttribute("aria-current", "true");
  expect(
    getButtonByName("Created Sort descending", getCatalogMain()),
  ).toHaveTextContent("Created");
  await waitFor(() => {
    expect(
      getButtonByName("More artifact actions", preview),
    ).toBeInTheDocument();
  });
  for (const action of [
    "Share artifact",
    "Download artifact",
    "Enter fullscreen",
    "Close artifact",
  ]) {
    expect(getButtonByName(action, preview)).toBeInTheDocument();
  }
  click(getButtonByName("Enter fullscreen", preview));
  await waitFor(() => {
    expect(getButtonByName("Exit fullscreen", preview)).toBeInTheDocument();
  });
  click(getButtonByName("Exit fullscreen", preview));

  firstRow.focus();
  await user.keyboard("{ArrowDown}");
  expect(secondRow).toHaveFocus();
  await user.keyboard(" ");

  await expect(
    screen.findByText("Second launch preview"),
  ).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort descending", getCatalogMain()),
  ).toHaveTextContent("Created");
  expect(secondRow).toHaveAttribute("aria-current", "true");
  expect(firstRow).not.toHaveAttribute("aria-current");
  expect(queryParams().get("pnl_type")).toBe("artifact");
  expect(queryParams().get("pnl_artifactId")).toBe(SECOND_ID);
  window.history.back();
  await screen.findByText("First launch preview");
  expect(queryParams().get("pnl_artifactId")).toBe(FIRST_ID);
  window.history.forward();
  await screen.findByText("Second launch preview");
  expect(getCatalogViewport()).toBe(viewport);
  expect(queryParams().get("view")).toBe("keep");
  const switchedPreview = screen.getByTestId("artifact-sidebar");
  click(getButtonByName("Close artifact", switchedPreview));

  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    expect(secondRow).toHaveFocus();
  });
  expect(viewport.scrollTop).toBe(320);
  expect(
    getButtonByName("Created Sort descending", getCatalogMain()),
  ).toHaveTextContent("Created");
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toHaveValue("launch");
  expect(getCategoryTab("All")).toHaveAttribute("aria-selected", "true");
  expect(queryParams().get("tab")).toBe("file");
  expect(queryParams().get("q")).toBe("launch");
  expect(queryParams().get("direction")).toBe("asc");
});

test("A routed preview closes back to its original Library query", async () => {
  const detail = textDetail(FIRST_ID, "release-notes.txt");
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    expect(query).toStrictEqual({
      limit: 60,
      kind: "file",
      keyword: "release",
      direction: "asc",
    });
    return respond(200, { artifacts: [detail], nextCursor: null });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, detail);
  });
  context.mocks.http.get(
    "https://artifacts.example.com/release-notes.txt",
    () => {
      return HttpResponse.text("Release preview");
    },
  );

  await setupLibraryPage(
    `/artifacts?tab=file&q=release&direction=asc&threadId=page&pnl_extra=1&pnl_type=artifact&pnl_artifactId=${FIRST_ID}`,
  );

  const preview = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(preview).findByText("Release preview"),
  ).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Created Sort descending", getCatalogMain()),
  ).toHaveTextContent("Created");
  expect(queryParams().get("pnl_artifactId")).toBe(FIRST_ID);
  click(getButtonByName("Close artifact", preview));

  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    expect(queryParams().has("pnl_artifactId")).toBeFalsy();
  });
  await expect(
    findArtifactAction("release-notes.txt"),
  ).resolves.toBeInTheDocument();
  expect(window.location.pathname).toBe("/artifacts");
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toHaveValue("release");
  expect(
    getButtonByName("Created Sort descending", getCatalogMain()),
  ).toHaveTextContent("Created");
  expect(getCategoryTab("All")).toHaveAttribute("aria-selected", "true");
  expect(queryParams().get("tab")).toBe("file");
  expect(queryParams().get("q")).toBe("release");
  expect(queryParams().get("direction")).toBe("asc");
  expect(queryParams().get("threadId")).toBe("page");
  expect(queryParams().has("pnl_extra")).toBeFalsy();
  window.history.back();
  await screen.findByText("Release preview");
  expect(queryParams().get("pnl_extra")).toBe("1");
  window.history.forward();
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  });
});

test.each(["search", "category", "direction"] as const)(
  "Closing a routed preview after changing %s keeps the current query and does not reopen it",
  async (change) => {
    const detail = textDetail(FIRST_ID, "launch-routed.txt");
    const initialQuery = {
      limit: 60,
      kind: "file",
      keyword: "launch",
      direction: "asc",
    } satisfies ArtifactCatalogListQuery;
    const changedQuery: ArtifactCatalogListQuery = {
      limit: 60,
      ...(change === "category" ? { category: "image" } : { kind: "file" }),
      keyword: change === "search" ? "roadmap" : "launch",
      direction: change === "direction" ? "desc" : "asc",
    };
    context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
      const matchesChangedQuery =
        query.kind === changedQuery.kind &&
        query.category === changedQuery.category &&
        query.keyword === changedQuery.keyword &&
        query.direction === changedQuery.direction;
      let expectedQuery: ArtifactCatalogListQuery = matchesChangedQuery
        ? changedQuery
        : initialQuery;
      if (query.keyword === "verification") {
        expectedQuery = { ...changedQuery, keyword: "verification" };
      }
      expect(query).toStrictEqual(expectedQuery);
      if (query.keyword === "verification") {
        return respond(200, {
          artifacts: [
            artifact({
              id: THIRD_ID,
              kind: change === "category" ? "image" : "file",
              title: "verification-result.txt",
            }),
          ],
          nextCursor: null,
        });
      }
      if (matchesChangedQuery) {
        return respond(200, {
          artifacts: [
            artifact({
              id: SECOND_ID,
              kind: change === "category" ? "image" : "file",
              title: "launch roadmap filtered result.txt",
            }),
          ],
          nextCursor: null,
        });
      }
      return respond(200, { artifacts: [detail], nextCursor: null });
    });
    context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
      expect(params.artifactId).toBe(FIRST_ID);
      return respond(200, detail);
    });
    context.mocks.http.get(
      "https://artifacts.example.com/launch-routed.txt",
      () => {
        return HttpResponse.text("Routed launch preview");
      },
    );

    await setupLibraryPage(
      `/artifacts?tab=file&q=launch&direction=asc&pnl_type=artifact&pnl_artifactId=${FIRST_ID}`,
    );

    await expect(
      screen.findByText("Routed launch preview"),
    ).resolves.toBeInTheDocument();
    await showList();
    if (change === "search") {
      await fill(
        screen.getByRole("searchbox", { name: "Search artifacts" }),
        "roadmap",
      );
    } else if (change === "category") {
      click(getCategoryTab("Images"));
    } else {
      click(getCreatedSortButton());
    }

    await expect(
      findArtifactAction("launch roadmap filtered result.txt"),
    ).resolves.toBeInTheDocument();
    const preview = screen.getByTestId("artifact-sidebar");
    click(getButtonByName("Close artifact", preview));

    await waitFor(() => {
      expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
      expect(queryParams().has("pnl_artifactId")).toBeFalsy();
    });
    expect(queryParams().get("tab")).toBe(changedQuery.kind ?? null);
    expect(queryParams().get("category")).toBe(changedQuery.category ?? null);
    expect(queryParams().get("q")).toBe(changedQuery.keyword);
    expect(queryParams().get("direction")).toBe(changedQuery.direction);
    expect(
      getButtonByName(
        "Preview launch roadmap filtered result.txt",
        getCatalogViewport(),
      ),
    ).toBeInTheDocument();
    await fill(
      screen.getByRole("searchbox", { name: "Search artifacts" }),
      "verification",
    );

    await expect(
      findArtifactAction("verification-result.txt"),
    ).resolves.toBeInTheDocument();
    expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    expect(queryParams().has("pnl_artifactId")).toBeFalsy();
    expect(queryParams().get("q")).toBe("verification");
  },
);

test("Shared chats remain native external links to their shared-thread identity", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [
        artifact({
          kind: "shared-thread",
          title: "Weekly launch review",
          sharedThreadId: SHARED_THREAD_ID,
        }),
      ],
      nextCursor: null,
    });
  });

  await setupLibraryPage();

  const conversation = await findArtifactAction("Weekly launch review");
  expect(conversation).toHaveRole("link");
  expect(conversation).toHaveAccessibleName("Preview Weekly launch review");
  expect(conversation).toHaveAttribute(
    "href",
    `/share/threads/${SHARED_THREAD_ID}`,
  );
  expect(conversation).toHaveAttribute("target", "_blank");
  expect(conversation).toHaveAttribute("rel", "noopener noreferrer");
});

test("A row's Delete opens from its catalog summary and restores focus even when preview details are unavailable", async () => {
  const summary = artifact({ id: FIRST_ID, title: "launch-plan.txt" });
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [
        summary,
        artifact({ id: SECOND_ID, title: "another-plan.txt" }),
      ],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Preview unavailable" },
    });
  });

  await setupLibraryPage();

  await expect(
    findArtifactAction("launch-plan.txt"),
  ).resolves.toBeInTheDocument();
  const more = getButtonByName(
    "More artifact actions",
    rowFor("launch-plan.txt"),
  );
  click(more);
  const menu = await screen.findByRole("menu");
  expect(getDeleteMenuItem(menu)).not.toHaveAttribute("aria-disabled", "true");
  expect(getDeleteMenuItem(menu)).not.toHaveAttribute("aria-busy", "true");
  expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
  click(getDeleteMenuItem(menu));
  const cancelled = await screen.findByRole("dialog", {
    name: "Delete launch-plan.txt?",
  });
  click(getButtonByName("Cancel", cancelled));

  await waitFor(() => {
    expect(cancelled).not.toBeInTheDocument();
    expect(more).toHaveFocus();
  });
  const user = userEvent.setup();
  await user.keyboard("{Enter}");
  const reopenedMenu = await screen.findByRole("menu");
  expect(getDeleteMenuItem(reopenedMenu)).not.toHaveAttribute(
    "aria-disabled",
    "true",
  );
  click(getDeleteMenuItem(reopenedMenu));
  const escaped = await screen.findByRole("dialog", {
    name: "Delete launch-plan.txt?",
  });
  await user.keyboard("{Escape}");

  await waitFor(() => {
    expect(escaped).not.toBeInTheDocument();
    expect(more).toHaveFocus();
  });
  expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
});

test("A denied row deletion keeps the artifact and lets the user cancel", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ title: "restricted-plan.txt" })],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
    expect(params.artifactId).toBe(FIRST_ID);
    return respond(403, {
      error: { code: "FORBIDDEN", message: "Artifact unavailable" },
    });
  });

  await setupLibraryPage();

  await expect(
    findArtifactAction("restricted-plan.txt"),
  ).resolves.toBeInTheDocument();
  const more = getButtonByName(
    "More artifact actions",
    rowFor("restricted-plan.txt"),
  );
  click(more);
  const menu = await screen.findByRole("menu");
  click(getDeleteMenuItem(menu));
  const dialog = await screen.findByRole("dialog", {
    name: "Delete restricted-plan.txt?",
  });
  click(getButtonByName("Delete", dialog));

  await expect(
    screen.findByText("Artifact unavailable"),
  ).resolves.toBeInTheDocument();
  expect(getButtonByName("Delete", dialog)).toBeEnabled();
  expect(
    within(getCatalogViewport()).getByText("restricted-plan.txt"),
  ).toBeInTheDocument();
  click(getButtonByName("Cancel", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(more).toHaveFocus();
  });
});

test("A late deletion leaves the preview restored by browser Back open", async () => {
  const first = textDetail(FIRST_ID, "keep.txt");
  const second = textDetail(SECOND_ID, "remove.txt");
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const deleted = context.mocks.deferred<void>();
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: deleted.settled() ? [first] : [first, second],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    return respond(200, params.artifactId === FIRST_ID ? first : second);
  });
  context.mocks.http.get("https://artifacts.example.com/keep.txt", () => {
    return HttpResponse.text("Retained preview");
  });
  context.mocks.http.get("https://artifacts.example.com/remove.txt", () => {
    return HttpResponse.text("Outgoing preview");
  });
  context.mocks.api(
    artifactCatalogContract.delete,
    async ({ params, respond }) => {
      expect(params.artifactId).toBe(SECOND_ID);
      started.resolve();
      await release.promise;
      deleted.resolve();
      return respond(200, { deleted: true });
    },
  );

  await setupLibraryPage();
  click(await findArtifactAction(first.title));
  await screen.findByText("Retained preview");
  click(await findArtifactAction(second.title));
  await screen.findByText("Outgoing preview");
  const requestDeletion = async (title: string) => {
    const sidebar = screen.getByTestId("artifact-sidebar");
    click(
      await waitFor(() => {
        return getButtonByName("More artifact actions", sidebar);
      }),
    );
    click(getDeleteMenuItem(await screen.findByRole("menu")));
    return screen.findByRole("dialog", { name: `Delete ${title}?` });
  };
  const dialog = await requestDeletion(second.title);
  click(getButtonByName("Delete", dialog));
  await started.promise;

  window.history.back();
  await screen.findByText("Retained preview");
  expect(screen.queryByRole("dialog")).toBeNull();
  await requestDeletion(first.title);
  // Back cancels the old panel's request, but the server can still commit it.
  release.resolve();
  await deleted.promise;
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: SECOND_ID });
  });
  await waitFor(() => {
    expect(within(getCatalogViewport()).queryByText(second.title)).toBeNull();
  });
  expect(queryParams().get("pnl_artifactId")).toBe(FIRST_ID);
  const current = await screen.findByRole("dialog", {
    name: "Delete keep.txt?",
  });
  expect(getButtonByName("Delete", current)).toBeEnabled();
});

test("Row deletion retries in its own confirmation and keeps another artifact's sidebar open", async () => {
  const keep = textDetail(FIRST_ID, "keep-open.txt");
  const remove = textDetail(SECOND_ID, "remove-me.txt");
  const deleting = context.mocks.deferred<void>();
  const releaseFailure = context.mocks.deferred<void>();
  let removed = false;
  let unavailable = true;
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: removed ? [keep] : [keep, remove],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    return respond(200, params.artifactId === FIRST_ID ? keep : remove);
  });
  context.mocks.http.get("https://artifacts.example.com/keep-open.txt", () => {
    return HttpResponse.text("The retained artifact preview");
  });
  context.mocks.api(
    artifactCatalogContract.delete,
    async ({ params, respond }) => {
      expect(params.artifactId).toBe(SECOND_ID);
      if (unavailable) {
        deleting.resolve();
        await releaseFailure.promise;
        unavailable = false;
        return respond(503, {
          error: {
            code: "NOT_CONFIGURED",
            message: "Could not delete this row",
          },
        });
      }
      removed = true;
      return respond(200, { deleted: true });
    },
  );

  await setupLibraryPage("/artifacts?tab=file&q=txt&direction=asc");

  await expect(
    findArtifactAction("keep-open.txt"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Preview keep-open.txt", getCatalogViewport()));
  const preview = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(preview).findByText("The retained artifact preview"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("More artifact actions", rowFor("remove-me.txt")));
  const menu = await screen.findByRole("menu");
  expect(getDeleteMenuItem(menu)).not.toHaveAttribute("aria-disabled", "true");
  click(getDeleteMenuItem(menu));
  const dialog = await screen.findByRole("dialog", {
    name: "Delete remove-me.txt?",
  });
  click(getButtonByName("Delete", dialog));
  await deleting.promise;

  await waitFor(() => {
    expect(getButtonByName("Deleting…", dialog)).toBeDisabled();
  });
  expect(getButtonByName("Cancel", dialog)).toBeDisabled();
  const user = userEvent.setup();
  await user.keyboard("{Escape}");
  expect(dialog).toBeInTheDocument();
  releaseFailure.resolve();

  await expect(
    screen.findByText("Could not delete this row"),
  ).resolves.toBeInTheDocument();
  expect(getButtonByName("Delete", dialog)).toBeEnabled();
  expect(screen.getByTestId("artifact-sidebar")).toBeInTheDocument();
  click(getButtonByName("Delete", dialog));

  await expect(
    screen.findByText("Artifact deleted"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Delete remove-me.txt?" }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("remove-me.txt")).not.toBeInTheDocument();
    expect(getCatalogViewport()).toHaveFocus();
  });
  const retainedPreview = screen.getByTestId("artifact-sidebar");
  await expect(
    within(retainedPreview).findByText("The retained artifact preview"),
  ).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Preview keep-open.txt", getCatalogViewport()),
  ).toBeInTheDocument();
  expect(queryParams().get("tab")).toBe("file");
  expect(queryParams().get("q")).toBe("txt");
  expect(queryParams().get("direction")).toBe("asc");
});

test.each([false, true])(
  "Realtime invalidation preserves a row confirmation (DELETE pending: %s)",
  async (deletePending) => {
    const keep = artifact({ title: "keep-this.txt" });
    const remove = artifact({ id: SECOND_ID, title: "remove-on-confirm.txt" });
    const deleting = context.mocks.deferred<void>();
    const releaseDelete = context.mocks.deferred<void>();
    const refreshStarted = context.mocks.deferred<void>();
    const releaseRefresh = context.mocks.deferred<void>();
    let refreshing = false;
    let removed = false;
    context.mocks.api(artifactCatalogContract.list, async ({ respond }) => {
      if (refreshing) {
        if (!refreshStarted.settled()) {
          refreshStarted.resolve();
        }
        await releaseRefresh.promise;
      }
      return respond(200, {
        artifacts: removed ? [keep] : [keep, remove],
        nextCursor: null,
      });
    });
    context.mocks.api(
      artifactCatalogContract.delete,
      async ({ params, respond }) => {
        expect(params.artifactId).toBe(SECOND_ID);
        deleting.resolve();
        await releaseDelete.promise;
        removed = true;
        return respond(200, { deleted: true });
      },
    );

    await setupLibraryPage();

    await expect(
      findArtifactAction("remove-on-confirm.txt"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(
        context.mocks.ably.hasSubscription("artifact:changed"),
      ).toBeTruthy();
    });
    click(
      getButtonByName("More artifact actions", rowFor("remove-on-confirm.txt")),
    );
    const menu = await screen.findByRole("menu");
    expect(getDeleteMenuItem(menu)).not.toHaveAttribute(
      "aria-disabled",
      "true",
    );
    click(getDeleteMenuItem(menu));
    const dialog = await screen.findByRole("dialog", {
      name: "Delete remove-on-confirm.txt?",
    });
    if (deletePending) {
      click(getButtonByName("Delete", dialog));
      await deleting.promise;
    }
    await waitFor(() => {
      expect(
        getButtonByName(deletePending ? "Deleting…" : "Delete", dialog),
      ).toHaveProperty("disabled", deletePending);
    });

    refreshing = true;
    await act(() => {
      context.mocks.ably.trigger("artifact:changed", { artifactId: FIRST_ID });
    });
    await refreshStarted.promise;
    await waitFor(() => {
      expect(getCatalogViewport()).toHaveAttribute("aria-busy", "true");
    });
    const pendingDialog = screen.getByRole("dialog", {
      name: "Delete remove-on-confirm.txt?",
    });
    expect(pendingDialog).toBeInTheDocument();
    expect(
      getButtonByName(deletePending ? "Deleting…" : "Delete", pendingDialog),
    ).toBeInTheDocument();
    releaseRefresh.resolve();

    await expect(
      within(getCatalogViewport()).findByText("remove-on-confirm.txt"),
    ).resolves.toBeInTheDocument();
    const retainedDialog = screen.getByRole("dialog", {
      name: "Delete remove-on-confirm.txt?",
    });
    const retainedAction = getButtonByName(
      deletePending ? "Deleting…" : "Delete",
      retainedDialog,
    );
    expect(retainedAction).toHaveProperty("disabled", deletePending);
    if (!deletePending) {
      click(retainedAction);
      await deleting.promise;
    }
    await waitFor(() => {
      expect(getButtonByName("Deleting…", retainedDialog)).toBeDisabled();
    });
    refreshing = false;
    releaseDelete.resolve();

    await expect(
      screen.findByText("Artifact deleted"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", {
          name: "Delete remove-on-confirm.txt?",
        }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByText("remove-on-confirm.txt"),
      ).not.toBeInTheDocument();
    });
    expect(
      getButtonByName("Preview keep-this.txt", getCatalogViewport()),
    ).toBeInTheDocument();
  },
);

test("Loading, list failure, and retry retain the Library controls", async () => {
  const release = context.mocks.deferred<void>();
  let unavailable = true;
  context.mocks.api(artifactCatalogContract.list, async ({ respond }) => {
    if (unavailable) {
      await release.promise;
      unavailable = false;
      return respond(503, {
        error: {
          code: "INTERNAL_SERVER_ERROR",
          message: "Catalog unavailable",
        },
      });
    }
    return respond(200, {
      artifacts: [artifact({ title: "Recovered launch plan.txt" })],
      nextCursor: null,
    });
  });

  await setupLibraryPage();

  await expect(
    screen.findByRole("status", { name: "Loading artifacts" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toBeEnabled();
  expect(getCategoryTab("All")).toHaveAttribute("aria-selected", "true");
  release.resolve();

  const error = await screen.findByRole("alert");
  expect(
    within(error).getByText("Couldn't load artifacts."),
  ).toBeInTheDocument();
  click(getButtonByName("Try again", error));

  await expect(
    findArtifactAction("Recovered launch plan.txt"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
});

test("An empty unfiltered Library explains where artifacts will appear", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  });

  await setupLibraryPage();

  await expect(
    screen.findByRole("heading", { name: "No artifacts found" }),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByText("Artifacts will appear here when they are available."),
  ).toBeInTheDocument();
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toBeEnabled();
  expect(getCategoryTab("All")).toHaveAttribute("aria-selected", "true");
});

test("Clearing an empty keyword and category intersection restores All without resetting the chosen order", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    expect(query).toStrictEqual({
      limit: 60,
      ...(query.keyword === "missing"
        ? { category: "video", keyword: "missing" }
        : {}),
      direction: "asc",
    });
    if (query.keyword === "missing") {
      return respond(200, { artifacts: [], nextCursor: null });
    }
    return respond(200, {
      artifacts: [artifact({ title: "Available launch plan.txt" })],
      nextCursor: null,
    });
  });

  await setupLibraryPage("/artifacts?category=video&q=missing&direction=asc");

  await expect(
    screen.findByRole("heading", { name: "No artifacts found" }),
  ).resolves.toBeInTheDocument();
  expect(screen.getByText("Try another name or type.")).toBeInTheDocument();
  click(getButtonByName("Clear filters", getCatalogViewport()));

  await expect(
    findArtifactAction("Available launch plan.txt"),
  ).resolves.toBeInTheDocument();
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toHaveValue("");
  expect(getCategoryTab("All")).toHaveAttribute("aria-selected", "true");
  expect(queryParams().get("tab")).toBe("all");
  expect(queryParams().has("category")).toBeFalsy();
  expect(queryParams().has("q")).toBeFalsy();
  expect(queryParams().get("direction")).toBe("asc");
});

test("Load more preserves earlier rows and retries a failed next page with the complete query", async () => {
  const pageStarted = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  let failNextPage = true;
  context.mocks.api(
    artifactCatalogContract.list,
    async ({ query, respond }) => {
      expect(query).toStrictEqual({
        limit: 60,
        kind: "file",
        keyword: "launch",
        direction: "asc",
        ...(query.cursor ? { cursor: "next-launch-page" } : {}),
      });
      if (query.cursor) {
        if (failNextPage) {
          pageStarted.resolve();
          await release.promise;
          failNextPage = false;
          return respond(503, {
            error: {
              code: "INTERNAL_SERVER_ERROR",
              message: "Next page unavailable",
            },
          });
        }
        return respond(200, {
          artifacts: [
            artifact({ id: SECOND_ID, title: "launch-second-page.txt" }),
          ],
          nextCursor: null,
        });
      }
      return respond(200, {
        artifacts: [artifact({ title: "launch-first-page.txt" })],
        nextCursor: "next-launch-page",
      });
    },
  );

  await setupLibraryPage("/artifacts?tab=file&q=launch&direction=asc");

  await expect(
    findArtifactAction("launch-first-page.txt"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Load more", getCatalogViewport()));
  await pageStarted.promise;
  await waitFor(() => {
    expect(getButtonByName("Load more", getCatalogViewport())).toBeDisabled();
  });
  expect(
    getButtonByName("Preview launch-first-page.txt", getCatalogViewport()),
  ).toBeInTheDocument();
  release.resolve();

  await waitFor(() => {
    expect(getButtonByName("Try again", getCatalogViewport())).toBeEnabled();
  });
  click(getButtonByName("Try again", getCatalogViewport()));

  await expect(
    findArtifactAction("launch-second-page.txt"),
  ).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Preview launch-first-page.txt", getCatalogViewport()),
  ).toBeInTheDocument();
  expect(queryButtonByName("Load more", getCatalogViewport())).toBeUndefined();
});

test.each(["grid", "list"] as const)(
  "The %s mounts newly visible actions on scroll and keeps each artifact reachable",
  async (view) => {
    const artifacts = Array.from({ length: 8 }, (_, i) => {
      return artifact({
        id: `a0000000-0000-4000-a000-00000000010${i}`,
        title: `Artifact ${i}.txt`,
      });
    });
    context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
      return respond(200, { artifacts, nextCursor: null });
    });
    vi.mocked(HTMLElement.prototype.getBoundingClientRect).mockRestore();
    let viewportHeight = 200;
    const measure = HTMLElement.prototype.getBoundingClientRect;
    vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
      function (this: HTMLElement) {
        if (this.dataset.slot === "scroll-area-viewport") {
          return new DOMRect(0, 0, 400, viewportHeight);
        }
        if (this.dataset.artifactId) {
          const index = artifacts.findIndex(({ id }) => {
            return id === this.dataset.artifactId;
          });
          return new DOMRect(
            0,
            index * 200 - getCatalogViewport().scrollTop,
            400,
            200,
          );
        }
        return measure.call(this);
      },
    );
    await setupLibraryPage();
    if (view === "list") {
      await showList();
    }
    const first = await findArtifactAction("Artifact 0.txt");
    const last = await findArtifactAction("Artifact 7.txt");
    const actions = (control: HTMLElement) => {
      return queryButtonByName(
        "More artifact actions",
        control.closest("[data-artifact-id]")!,
      );
    };
    await waitFor(() => {
      expect(actions(first)).toBeInTheDocument();
    });
    expect(actions(last)).toBeUndefined();
    viewportHeight = 0;
    fireEvent.resize(window);
    expect(actions(last)).toBeUndefined();
    expect(actions(first)).toBeInTheDocument();
    viewportHeight = 200;
    const viewport = getCatalogViewport();
    viewport.scrollTop = 1400;
    fireEvent.scroll(viewport);
    await waitFor(() => {
      expect(actions(last)).toBeInTheDocument();
    });
    expect(actions(first)).toBeInTheDocument();
  },
);

test("Arrow keys follow the grid's rows and columns, stay vertical in the list, and leave modifier arrows to the browser", async () => {
  const titles = ["North.txt", "East.txt", "South.txt", "West.txt"];
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: titles.map((title, index) => {
        return artifact({
          id: `a0000000-0000-4000-a000-00000000010${index}`,
          title,
        });
      }),
      nextCursor: null,
    });
  });
  // happy-dom has no layout: lay the cards out as a two-column grid.
  vi.mocked(HTMLElement.prototype.getBoundingClientRect).mockRestore();
  const measure = HTMLElement.prototype.getBoundingClientRect;
  vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
    function (this: HTMLElement) {
      if (this.dataset.slot === "scroll-area-viewport") {
        return new DOMRect(0, 0, 1280, 800);
      }
      if (!Object.hasOwn(this.dataset, "artifactOpen")) {
        return measure.call(this);
      }
      const index = Array.from(
        document.querySelectorAll("[data-artifact-open]"),
      ).indexOf(this);
      return new DOMRect(
        (index % 2) * 200,
        Math.floor(index / 2) * 200,
        180,
        180,
      );
    },
  );
  await setupLibraryPage();
  await expect(findArtifactAction("West.txt")).resolves.toBeInTheDocument();
  const card = (title: string) => {
    return getButtonByName(`Preview ${title}`, getCatalogViewport());
  };
  const user = userEvent.setup();

  card("North.txt").focus();
  await user.keyboard("{ArrowRight}");
  expect(card("East.txt")).toHaveFocus();
  await user.keyboard("{ArrowDown}");
  expect(card("West.txt")).toHaveFocus();
  await user.keyboard("{ArrowLeft}");
  expect(card("South.txt")).toHaveFocus();
  await user.keyboard("{ArrowUp}");
  expect(card("North.txt")).toHaveFocus();

  // Alt/Cmd+Arrow belong to browser history; the grid must not cancel them.
  expect(
    fireEvent.keyDown(card("North.txt"), { key: "ArrowRight", altKey: true }),
  ).toBeTruthy();
  expect(
    fireEvent.keyDown(card("North.txt"), { key: "ArrowDown", metaKey: true }),
  ).toBeTruthy();
  expect(card("North.txt")).toHaveFocus();

  await showList();
  const row = (title: string) => {
    return getButtonByName(`Preview ${title}`, rowFor(title));
  };
  row("North.txt").focus();
  expect(
    fireEvent.keyDown(row("North.txt"), { key: "ArrowRight" }),
  ).toBeTruthy();
  expect(row("North.txt")).toHaveFocus();
  await user.keyboard("{ArrowDown}");
  expect(row("East.txt")).toHaveFocus();
});

test("Escape closes the preview from the results pane and returns focus to its card, while the search field keeps its own Escape", async () => {
  const first = textDetail(FIRST_ID, "launch-plan.txt");
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [first], nextCursor: null });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, first);
  });
  context.mocks.http.get(
    "https://artifacts.example.com/launch-plan.txt",
    () => {
      return HttpResponse.text("First launch preview");
    },
  );
  await setupLibraryPage();
  await expect(
    findArtifactAction("launch-plan.txt"),
  ).resolves.toBeInTheDocument();
  const card = getButtonByName("Preview launch-plan.txt", getCatalogViewport());
  const user = userEvent.setup();
  card.focus();
  await user.keyboard("{Enter}");
  const preview = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(preview).findByText("First launch preview"),
  ).resolves.toBeInTheDocument();

  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  search.focus();
  await user.keyboard("{Escape}");
  expect(search).toHaveFocus();
  expect(screen.getByTestId("artifact-sidebar")).toBeInTheDocument();

  // From another control in the pane, Escape closes the preview and hands
  // focus back to the card that opened it.
  getRadioByName("List view", getCatalogMain()).focus();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    expect(card).toHaveFocus();
  });
  expect(screen.queryByRole("table")).not.toBeInTheDocument();
});
