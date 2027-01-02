import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import {
  artifactCatalogContract,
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
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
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
const FIRST_ID = "a0000000-0000-4000-a000-000000000001";
const SECOND_ID = "a0000000-0000-4000-a000-000000000002";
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
  serveArtifactDirectory(context, [
    artifact({ title: "legacy-plan.txt" }),
    artifact({
      id: SECOND_ID,
      kind: "image",
      title: "launch-image.png",
      createdAt: "2026-02-01T00:00:00Z",
      updatedAt: "2026-11-21T12:00:00Z",
    }),
  ]);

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
  serveArtifactDirectory(context, [artifact({ title: "View selection.txt" })]);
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

test("Local search finds off-page titles and clears immediately", async () => {
  const first = artifact({ title: "Current.txt" });
  const last = artifact({ id: SECOND_ID, title: "Archived launch.txt" });
  serveArtifactDirectory(context, acrossPages(first, last));
  await setupLibraryPage();
  await findArtifactAction(first.title);
  expect(screen.queryByText(last.title)).toBeNull();
  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  fireEvent.change(search, { target: { value: " LAUNCH " } });
  await findArtifactAction(last.title);
  expect(screen.queryByText(first.title)).toBeNull();
  fireEvent.change(search, { target: { value: "  " } });
  await findArtifactAction(first.title);
  expect(screen.queryByText(last.title)).toBeNull();
});

test("Created order reverses filtered rows and survives the switch to list view", async () => {
  serveArtifactDirectory(context, [
    artifact({ title: "Launch A", kind: "image" }),
    artifact({
      id: SECOND_ID,
      title: "Launch B",
      kind: "image",
      createdAt: "2026-03-01T00:00:00Z",
    }),
  ]);
  await setupLibraryPage("/artifacts?tab=image&q=launch");
  await findArtifactAction("Launch A");
  const titles = () => {
    return within(getCatalogMain())
      .getAllByRole("article")
      .map((card) => {
        return card.getAttribute("aria-label");
      });
  };
  await waitFor(() => {
    expect(titles()).toStrictEqual(["Launch B", "Launch A"]);
  });
  click(getCreatedSortButton());
  await waitFor(() => {
    expect(titles()).toStrictEqual(["Launch A", "Launch B"]);
  });
  await showList();
  expect(queryParams().get("direction")).toBe("asc");
  expect(queryParams().get("q")).toBe("launch");
  expect(queryParams().get("tab")).toBe("image");
});
test("Cards open with Enter and Space, switch previews, and return focus without changing the Library query or scroll", async () => {
  const first = textDetail(FIRST_ID, "launch-plan.txt");
  const second = textDetail(SECOND_ID, "launch-checklist.txt");
  serveArtifactDirectory(context, [first, second]);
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
  serveArtifactDirectory(context, [detail]);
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

test("Shared chats remain native external links to their shared-thread identity", async () => {
  serveArtifactDirectory(context, [
    artifact({
      kind: "shared-thread",
      title: "Weekly launch review",
      sharedThreadId: SHARED_THREAD_ID,
    }),
  ]);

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
  serveArtifactDirectory(context, [
    summary,
    artifact({ id: SECOND_ID, title: "another-plan.txt" }),
  ]);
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
  serveArtifactDirectory(context, [artifact({ title: "restricted-plan.txt" })]);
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
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(
      200,
      artifactSnapshot(deleted.settled() ? [first] : [first, second]),
    );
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
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(200, artifactSnapshot(removed ? [keep] : [keep, remove]));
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
    const renamed = { ...keep, title: "renamed.txt" };
    const remove = artifact({ id: SECOND_ID, title: "remove-on-confirm.txt" });
    const deleting = context.mocks.deferred<void>();
    const releaseDelete = context.mocks.deferred<void>();
    const refreshStarted = context.mocks.deferred<void>();
    const releaseRefresh = context.mocks.deferred<void>();
    let refreshing = false;
    let files = [keep, remove];
    context.mocks.api(artifactSyncContract.read, async ({ respond }) => {
      if (refreshing) {
        if (!refreshStarted.settled()) {
          refreshStarted.resolve();
        }
        await releaseRefresh.promise;
      }
      return respond(200, artifactSnapshot(files));
    });
    context.mocks.api(
      artifactCatalogContract.delete,
      async ({ params, respond }) => {
        expect(params.artifactId).toBe(remove.id);
        deleting.resolve();
        await releaseDelete.promise;
        files = [renamed];
        return respond(200, { deleted: true });
      },
    );

    await setupLibraryPage();
    await expect(findArtifactAction(remove.title)).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(
        context.mocks.ably.hasSubscription("artifact:changed"),
      ).toBeTruthy();
    });
    click(getButtonByName("More artifact actions", rowFor(remove.title)));
    const menu = await screen.findByRole("menu");
    const item = getDeleteMenuItem(menu);
    expect(item).not.toHaveAttribute("aria-disabled", "true");
    click(item);

    const confirmation = { name: `Delete ${remove.title}?` };
    const getAction = (label: string) => {
      return getButtonByName(label, screen.getByRole("dialog", confirmation));
    };
    const submitDelete = async () => {
      click(getAction("Delete"));
      await deleting.promise;
      await waitFor(() => {
        expect(getAction("Deleting…")).toBeDisabled();
      });
    };
    await screen.findByRole("dialog", confirmation);
    expect(getAction("Delete")).toBeEnabled();
    if (deletePending) {
      await submitDelete();
    }

    refreshing = true;
    await act(() => {
      context.mocks.ably.trigger("artifact:changed", { artifactId: keep.id });
    });
    await refreshStarted.promise;
    expect(getCatalogViewport()).not.toHaveAttribute("aria-busy", "true");
    expect(
      within(getCatalogViewport()).getByText(keep.title),
    ).toBeInTheDocument();
    const label = deletePending ? "Deleting…" : "Delete";
    expect(getAction(label)).toHaveProperty("disabled", deletePending);
    files = [renamed, remove];
    releaseRefresh.resolve();

    // The target title is already visible before the refresh is applied.
    await waitFor(() => {
      expect(
        within(getCatalogViewport()).getByText(renamed.title),
      ).toBeInTheDocument();
    });
    expect(
      within(getCatalogViewport()).getByText(remove.title),
    ).toBeInTheDocument();
    expect(getAction(label)).toHaveProperty("disabled", deletePending);
    if (!deletePending) {
      await submitDelete();
    }
    refreshing = false;
    releaseDelete.resolve();

    await expect(
      screen.findByText("Artifact deleted"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(
        screen.queryByRole("dialog", confirmation),
      ).not.toBeInTheDocument();
      expect(screen.queryByText(remove.title)).not.toBeInTheDocument();
      expect(
        getButtonByName(`Preview ${renamed.title}`, getCatalogViewport()),
      ).toBeEnabled();
    });
  },
);

test("An empty unfiltered Library explains where artifacts will appear", async () => {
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

test("An empty Library's picture follows the system into dark mode", async () => {
  const media = context.mocks.browser.matchMedia(() => {
    return false;
  });
  await setupLibraryPage();

  await screen.findByRole("heading", { name: "No artifacts found" });
  const picture = getCatalogMain().querySelector("img");
  expect(picture).toHaveAttribute(
    "src",
    expect.stringMatching(/\/empty-artifact-[0-9a-f]+\.webp$/u),
  );

  media.setMatches((query) => {
    return query === "(prefers-color-scheme: dark)";
  });
  await waitFor(() => {
    expect(picture).toHaveAttribute(
      "src",
      expect.stringMatching(/\/empty-artifact-dark-[0-9a-f]+\.webp$/u),
    );
  });
});

test("Clearing an empty keyword and category intersection restores All without resetting the chosen order", async () => {
  serveArtifactDirectory(context, [
    artifact({ title: "Available launch plan.txt" }),
  ]);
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

test.each(["grid", "list"] as const)(
  "The %s mounts newly visible actions on scroll and keeps each artifact reachable",
  async (view) => {
    const artifacts = Array.from({ length: 8 }, (_, i) => {
      return artifact({
        id: `a0000000-0000-4000-a000-00000000010${i}`,
        title: `Artifact ${i}.txt`,
        createdAt: new Date(Date.UTC(2026, 0, 10 - i)).toISOString(),
      });
    });
    serveArtifactDirectory(context, artifacts);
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
  serveArtifactDirectory(
    context,
    titles.map((title, index) => {
      return artifact({
        id: `a0000000-0000-4000-a000-00000000010${index}`,
        title,
        createdAt: new Date(Date.UTC(2026, 0, 10 - index)).toISOString(),
      });
    }),
  );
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
  serveArtifactDirectory(context, [first]);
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
