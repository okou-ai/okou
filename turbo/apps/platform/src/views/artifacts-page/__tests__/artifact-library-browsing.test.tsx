import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  artifactCatalogContract,
  type ArtifactCatalogCategory,
  type ArtifactCatalogKind,
  type ArtifactDetail,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import {
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { HttpResponse } from "msw";
import { beforeEach, expect, test, vi } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "../../okou-page/__tests__/chat-composer-test-helpers.ts";
import {
  continuityThread,
  installContinuityWorkspace,
} from "../../okou-page/__tests__/chat-continuity-test-helpers.ts";
import { findEnabledButton } from "../../okou-page/__tests__/chat-run-test-fixtures.ts";
import { mockChatLifecycle } from "../../okou-page/__tests__/chat-test-helpers.ts";
import { project } from "../../okou-page/__tests__/project-editor-fixtures.ts";
import {
  artifact,
  acrossPages,
  findArtifactAction,
  getButtonByName,
  getCatalogMain,
  getCatalogViewport,
  getRadioByName,
  mockArtifactCatalogViewport,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
beforeEach(mockArtifactCatalogViewport);
const FIRST_ID = "a0000000-0000-4000-a000-000000000101";
const SECOND_ID = "a0000000-0000-4000-a000-000000000102";
const THIRD_ID = "a0000000-0000-4000-a000-000000000103";
const FOURTH_ID = "a0000000-0000-4000-a000-000000000104";
const SOURCE_THREAD_ID = "b0000000-0000-4000-a000-000000000101";

function setupLibraryPage(path = "/artifacts") {
  return setupPage({
    context,
    path,
  });
}

function categoryTab(name: string): HTMLElement {
  const list = screen.getByRole("tablist", { name: "Type" });
  const tab = queryAllByRoleFast("tab", list).find((candidate) => {
    return candidate.textContent?.trim() === name;
  });
  if (!tab) {
    throw new Error(`Expected category tab "${name}"`);
  }
  return tab;
}

function linkByName(name: string, container: ParentNode): HTMLElement {
  const link = queryAllByRoleFast("link", container).find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
  if (!link) {
    throw new Error(`Expected link "${name}"`);
  }
  return link;
}

function menuItemByName(name: string, menu: HTMLElement): HTMLElement {
  const item = queryAllByRoleFast("menuitem", menu).find((candidate) => {
    return (
      candidate.getAttribute("aria-label") === name ||
      candidate.textContent?.trim() === name
    );
  });
  if (!item) {
    throw new Error(`Expected menu item "${name}"`);
  }
  return item;
}

function itemFor(title: string): HTMLElement {
  const item = getButtonByName(
    `Preview ${title}`,
    getCatalogViewport(),
  ).closest<HTMLElement>("article, tr");
  if (!item) {
    throw new Error(`Expected Library item "${title}"`);
  }
  return item;
}

test.each(["workspace", "project"] as const)(
  "Add to chat prepares the selected Library artifact in a new %s conversation without sending it",
  async (scope) => {
    const collection = project("Research");
    const projectId = scope === "project" ? collection.id : null;
    const existing = continuityThread(950, 1, "Existing conversation");
    const { pageOptions } = installContinuityWorkspace(context, {
      caseId: 950,
      threads: [existing],
    });
    const sent = context.mocks.deferred<UserMessageDocument | undefined>();
    mockChatLifecycle(context, {
      threadId: existing.id,
      onSendRequest(body) {
        sent.resolve(body.userMessage);
      },
    });
    context.mocks.api(projectsContract.snapshot, ({ respond }) => {
      return respond(200, {
        projects: [collection],
        latestEventId: null,
        latestSeqId: 0,
      });
    });

    const title = "Quarterly report.txt";
    const first = artifact({
      id: FIRST_ID,
      title,
      createdAt: "2026-05-01T00:00:00Z",
      chatReference: { projectId },
    });
    const second = artifact({
      id: SECOND_ID,
      title,
      chatReference: { projectId },
    });
    serveArtifactDirectory(context, [first, second]);
    context.mocks.api(
      artifactCatalogContract.get,
      ({ params, query, respond }) => {
        expect(params.artifactId).toBe(SECOND_ID);
        expect(query.forChat).toBe("1");
        return respond(200, {
          ...second,
          kind: "file",
          file: {
            id: FOURTH_ID,
            url: "https://artifacts.example.test/report.txt",
            filename: title,
            contentType: "text/plain",
            size: 42,
            previewImageUrl: null,
          },
        });
      },
    );
    await setupPage({
      context,
      path: `/chats/${existing.id}`,
      ...pageOptions,
    });
    click(linkByName("Artifacts", document.body));
    const cards = await screen.findAllByRole("article", { name: title });
    click(getButtonByName("More artifact actions", cards[1]!));
    const menu = await screen.findByRole("menu");
    click(menuItemByName("Add to chat", menu));

    await waitFor(() => {
      expect(window.location.pathname).toBe(
        projectId ? `/projects/${projectId}` : "/",
      );
    });
    const editor = await findComposerEditor();
    await waitFor(() => {
      expect(editor.querySelector("[data-artifact-mention]")).toHaveAttribute(
        "data-artifact-mention",
        SECOND_ID,
      );
      expect(editor).toHaveTextContent(title);
    });
    expect(sent.settled()).toBeFalsy();
    click(await findEnabledButton("Send"));
    expect((await sent.promise)?.parts).toContainEqual({
      type: "artifact",
      artifactId: SECOND_ID,
      titleSnapshot: title,
    });
  },
);

test("Add to chat stays in the Library when the selected reference has become unavailable", async () => {
  const title = "Deleted report.txt";
  serveArtifactDirectory(context, [
    artifact({ title, chatReference: { projectId: null } }),
  ]);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Artifact not found" },
    });
  });
  await setupLibraryPage();
  await findArtifactAction(title);
  click(getButtonByName("More artifact actions", itemFor(title)));
  click(menuItemByName("Add to chat", await screen.findByRole("menu")));
  await expect(
    screen.findByText("This artifact is no longer available."),
  ).resolves.toBeInTheDocument();
  expect(window.location.pathname).toBe("/artifacts");
});

const CATEGORIES = [
  {
    category: "document",
    label: "Documents & PDF",
    title: "launch-report.pdf",
    kind: "file",
  },
  {
    category: "presentation",
    label: "Presentations",
    title: "launch-deck",
    kind: "presentation",
  },
  {
    category: "website",
    label: "Websites",
    title: "launch-website",
    kind: "hosted-site",
  },
  {
    category: "spreadsheet",
    label: "Spreadsheets",
    title: "launch-budget.xlsx",
    kind: "file",
  },
  {
    category: "image",
    label: "Images",
    title: "launch-cover.png",
    kind: "image",
  },
  {
    category: "video",
    label: "Videos",
    title: "launch-demo.mp4",
    kind: "file",
  },
  {
    category: "audio",
    label: "Audio",
    title: "launch-recording.mp3",
    kind: "file",
  },
  {
    category: "other",
    label: "Other",
    title: "launch-assets.zip",
    kind: "file",
  },
] as const satisfies readonly {
  readonly category: ArtifactCatalogCategory;
  readonly label: string;
  readonly title: string;
  readonly kind: ArtifactCatalogKind;
}[];

test("Returning to a category resets local pagination", async () => {
  const docs = acrossPages(
    artifact({ category: "document", title: "Current.txt" }),
    artifact({ id: SECOND_ID, category: "document", title: "Archived.txt" }),
  );
  serveArtifactDirectory(context, [
    ...docs,
    artifact({
      id: THIRD_ID,
      category: "image",
      title: "launch-cover.png",
      kind: "image",
    }),
  ]);
  await setupLibraryPage("/artifacts?category=document");
  await findArtifactAction("Current.txt");
  click(getButtonByName("Load more", getCatalogViewport()));
  await findArtifactAction("Archived.txt");
  click(categoryTab("Images"));
  await findArtifactAction("launch-cover.png");
  click(categoryTab("Documents & PDF"));
  await findArtifactAction("Current.txt");
  expect(screen.queryByText("Archived.txt")).toBeNull();
});

test("Category changes keep the search term in the URL", async () => {
  serveArtifactDirectory(
    context,
    CATEGORIES.map(({ category, title, kind }) => {
      return artifact({ id: crypto.randomUUID(), category, title, kind });
    }),
  );
  await setupLibraryPage("/artifacts?category=document");
  await findArtifactAction("launch-report.pdf");
  fireEvent.change(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
    { target: { value: "launch" } },
  );
  for (const choice of CATEGORIES) {
    click(categoryTab(choice.label));
    await findArtifactAction(choice.title);
    const params = new URLSearchParams(location.search);
    expect(params.get("category")).toBe(choice.category);
    expect(params.get("q")).toBe("launch");
  }
});

test("Category deep links and browser history restore the selected semantic tab and its results", async () => {
  serveArtifactDirectory(
    context,
    CATEGORIES.map(({ category }) => {
      return artifact({
        id: crypto.randomUUID(),
        category,
        title: "launch-" + category + ".txt",
      });
    }),
  );

  await setupLibraryPage("/artifacts?category=document&q=launch&direction=asc");

  await expect(
    findArtifactAction("launch-document.txt"),
  ).resolves.toBeInTheDocument();
  expect(categoryTab("Documents & PDF")).toHaveAttribute(
    "aria-selected",
    "true",
  );
  click(categoryTab("Audio"));

  await expect(
    findArtifactAction("launch-audio.txt"),
  ).resolves.toBeInTheDocument();
  expect(categoryTab("Audio")).toHaveAttribute("aria-selected", "true");
  window.history.back();

  await expect(
    findArtifactAction("launch-document.txt"),
  ).resolves.toBeInTheDocument();
  expect(categoryTab("Documents & PDF")).toHaveAttribute(
    "aria-selected",
    "true",
  );
  window.history.forward();

  await expect(
    findArtifactAction("launch-audio.txt"),
  ).resolves.toBeInTheDocument();
  expect(categoryTab("Audio")).toHaveAttribute("aria-selected", "true");
  expect(
    screen.getByRole("searchbox", { name: "Search artifacts" }),
  ).toHaveValue("launch");
});

test("A chosen list or grid view survives actual sidebar navigation away from and back to the Library", async () => {
  serveArtifactDirectory(context, [
    artifact({ id: FIRST_ID, title: "Remembered view.txt" }),
  ]);

  await setupLibraryPage();

  await expect(
    findArtifactAction("Remembered view.txt"),
  ).resolves.toBeInTheDocument();
  expect(getRadioByName("Grid view", getCatalogMain())).toHaveAttribute(
    "aria-checked",
    "true",
  );
  for (const view of ["List view", "Grid view"]) {
    click(getRadioByName(view, getCatalogMain()));
    await waitFor(() => {
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
    });
    expect(
      screen.getByRole(view === "List view" ? "table" : "article", {
        name: view === "List view" ? undefined : "Remembered view.txt",
      }),
    ).toBeInTheDocument();
    click(
      linkByName(
        "Workflows",
        screen.getByRole("navigation", { name: "Sidebar" }),
      ),
    );

    await expect(
      screen.findByRole("heading", { name: "Workflows", level: 1 }),
    ).resolves.toBeInTheDocument();
    expect(window.location.pathname).toBe("/workflows");
    click(
      linkByName(
        "Artifacts",
        screen.getByRole("navigation", { name: "Sidebar" }),
      ),
    );

    await expect(
      findArtifactAction("Remembered view.txt"),
    ).resolves.toBeInTheDocument();
    expect(window.location.pathname).toBe("/artifacts");
    await waitFor(() => {
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
    });
    expect(
      screen.getByRole(view === "List view" ? "table" : "article", {
        name: view === "List view" ? undefined : "Remembered view.txt",
      }),
    ).toBeInTheDocument();
  }
});

test("View preferences belong to the active workspace and are restored after switching back", async () => {
  const alpha = { id: "org_library_alpha", name: "Library Alpha" };
  const beta = { id: "org_library_beta", name: "Library Beta" };
  const memberships = [alpha, beta].map((organization) => {
    return { id: `membership-${organization.id}`, organization };
  });
  serveArtifactDirectory(context, [
    artifact({ id: FIRST_ID, title: "Workspace view.txt" }),
  ]);

  async function visit(activeOrg: typeof alpha) {
    const runtime = createTestRuntime(context, {
      preserveStorageOnDispose: true,
    });
    await setupPage({
      context: runtime,
      path: "/artifacts",
      auth: {
        user: { id: "library-reader", fullName: "Library Reader" },
        organization: { activeOrg, memberships },
      },
    });
    await findArtifactAction("Workspace view.txt");
    return runtime;
  }

  const first = await visit(alpha);
  click(getRadioByName("List view", getCatalogMain()));
  await screen.findByRole("table");
  first.dispose();
  cleanup();

  const second = await visit(beta);
  expect(getRadioByName("Grid view", getCatalogMain())).toHaveAttribute(
    "aria-checked",
    "true",
  );
  second.dispose();
  cleanup();

  await visit(alpha);
  expect(getRadioByName("List view", getCatalogMain())).toHaveAttribute(
    "aria-checked",
    "true",
  );
  expect(screen.getByRole("table")).toBeInTheDocument();
});

test.each(["Grid view", "List view"] as const)(
  "%s keeps source navigation in the actions menu with separate preview and usable deletion for unavailable sources",
  async (view) => {
    const summary = artifact({
      id: FIRST_ID,
      title: "sourced-report.txt",
      category: "document",
      sourceChatThread: { id: SOURCE_THREAD_ID, title: "Launch planning" },
    });
    const detail: ArtifactDetail = {
      ...artifact({ id: FIRST_ID, title: "sourced-report.txt" }),
      kind: "file",
      file: {
        id: FIRST_ID,
        filename: "sourced-report.txt",
        contentType: "text/plain",
        size: 1024,
        url: "https://artifacts.example.test/sourced-report.txt",
        previewImageUrl: null,
      },
    };
    const unavailable = artifact({
      id: SECOND_ID,
      title: "source-unavailable.txt",
    });
    let deleted = false;
    context.mocks.api(artifactSyncContract.read, ({ respond }) => {
      return respond(
        200,
        artifactSnapshot(deleted ? [summary] : [summary, unavailable]),
      );
    });
    context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
      expect(params.artifactId).toBe(SECOND_ID);
      deleted = true;
      return respond(200, { deleted: true });
    });
    context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
      expect(params.artifactId).toBe(FIRST_ID);
      return respond(200, detail);
    });
    context.mocks.http.get(
      "https://artifacts.example.test/sourced-report.txt",
      () => {
        return HttpResponse.text("The source report preview");
      },
    );

    await setupLibraryPage();

    await expect(
      findArtifactAction("sourced-report.txt"),
    ).resolves.toBeInTheDocument();
    click(getRadioByName(view, getCatalogMain()));
    await expect(
      screen.findByRole(view === "List view" ? "table" : "article", {
        name: view === "List view" ? undefined : "sourced-report.txt",
      }),
    ).resolves.toBeInTheDocument();
    expect(itemFor("sourced-report.txt")).not.toHaveTextContent(
      "Launch planning",
    );
    click(
      getButtonByName(
        "More artifact actions",
        itemFor("source-unavailable.txt"),
      ),
    );
    const unavailableMenu = await screen.findByRole("menu");
    click(menuItemByName("Delete", unavailableMenu));
    const confirmation = await screen.findByRole("dialog", {
      name: "Delete source-unavailable.txt?",
    });
    click(getButtonByName("Delete", confirmation));

    await expect(
      screen.findByText("Artifact deleted"),
    ).resolves.toBeInTheDocument();
    await waitFor(() => {
      expect(confirmation).not.toBeInTheDocument();
      expect(
        within(getCatalogViewport()).queryByText("source-unavailable.txt"),
      ).not.toBeInTheDocument();
    });
    click(
      getButtonByName(
        "Preview sourced-report.txt",
        itemFor("sourced-report.txt"),
      ),
    );
    const sidebar = await screen.findByTestId("artifact-sidebar");
    await expect(
      within(sidebar).findByText("The source report preview"),
    ).resolves.toBeInTheDocument();
    click(getButtonByName("Close artifact", sidebar));
    await waitFor(() => {
      expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    });

    click(
      getButtonByName("More artifact actions", itemFor("sourced-report.txt")),
    );
    const menu = await screen.findByRole("menu");
    const sourceLabel = "Open source";
    const source = menuItemByName(sourceLabel, menu);
    expect(source.tagName).toBe("A");
    expect(source).toHaveRole("menuitem");
    expect(source).toHaveAttribute("href", `/chats/${SOURCE_THREAD_ID}`);
    expect(source).toHaveAccessibleName(sourceLabel);
    expect(source).toHaveTextContent(sourceLabel);
    expect(menuItemByName("Delete", menu)).toBeInTheDocument();
    expect(window.location.pathname).toBe("/artifacts");
    expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
    fireEvent.pointerDown(source, { button: 0 });
    const allowNativeNavigation = fireEvent.click(source);
    expect(allowNativeNavigation).toBeFalsy();

    await waitFor(() => {
      expect(window.location.pathname).toBe(`/chats/${SOURCE_THREAD_ID}`);
      expect(menu).not.toBeInTheDocument();
    });
    expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();

    window.history.back();
    await expect(
      findArtifactAction("sourced-report.txt"),
    ).resolves.toBeInTheDocument();
    expect(window.location.pathname).toBe("/artifacts");
  },
);

test("Both views group artifacts by local date", async () => {
  mockNow(new Date("2026-11-26T01:00:00Z"), context.signal);
  context.mocks.data.userPreferences({
    timezone: "America/Los_Angeles",
    locale: "en-US",
  });
  serveArtifactDirectory(context, [
    artifact({
      id: FIRST_ID,
      title: "Latest today.txt",
      createdAt: "2026-11-26T00:30:00Z",
    }),
    artifact({
      id: SECOND_ID,
      title: "Earlier today.txt",
      createdAt: "2026-11-25T20:00:00Z",
    }),
    artifact({
      id: THIRD_ID,
      title: "Yesterday locally.txt",
      createdAt: "2026-11-25T07:30:00Z",
    }),
    artifact({
      id: FOURTH_ID,
      title: "Older locally.txt",
      createdAt: "2026-11-24T07:30:00Z",
    }),
  ]);
  await setupLibraryPage();

  await expect(
    findArtifactAction("Latest today.txt"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByRole("region", { name: "Today" })).toContainElement(
    itemFor("Latest today.txt"),
  );

  await expect(
    findArtifactAction("Older locally.txt"),
  ).resolves.toBeInTheDocument();
  for (const view of ["Grid view", "List view"]) {
    click(getRadioByName(view, getCatalogMain()));
    await waitFor(() => {
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
    });
    const today = screen.getByRole("region", { name: "Today" });
    expect(
      screen.getAllByRole("heading", { name: "Today", level: 2 }),
    ).toHaveLength(1);
    expect(today).toContainElement(itemFor("Latest today.txt"));
    expect(today).toContainElement(itemFor("Earlier today.txt"));
    const yesterday = screen.getByRole("region", { name: "Yesterday" });
    expect(
      within(yesterday).getByRole("heading", { name: "Yesterday", level: 2 }),
    ).toBeInTheDocument();
    expect(yesterday).toContainElement(itemFor("Yesterday locally.txt"));
    const older = screen.getByRole("region", { name: "November 23, 2026" });
    expect(
      within(older).getByRole("heading", {
        name: "November 23, 2026",
        level: 2,
      }),
    ).toBeInTheDocument();
    expect(older).toContainElement(itemFor("Older locally.txt"));
  }
});

test("Scrolling within two viewport heights of the end loads the next Library page", async () => {
  serveArtifactDirectory(
    context,
    acrossPages(
      artifact({ title: "Newest.txt" }),
      artifact({ id: SECOND_ID, title: "Older.txt" }),
    ),
  );
  await setupLibraryPage();
  await expect(findArtifactAction("Newest.txt")).resolves.toBeInTheDocument();

  const viewport = getCatalogViewport();
  Object.defineProperties(viewport, {
    scrollHeight: { configurable: true, value: 5000 },
    clientHeight: { configurable: true, value: 500 },
    scrollTop: { configurable: true, value: 3600 },
  });
  fireEvent.scroll(viewport);

  await expect(findArtifactAction("Older.txt")).resolves.toBeInTheDocument();
});

test("Missing and broken thumbnails retain meaningful file or media fallbacks and usable preview actions", async () => {
  const brokenUrl = "https://images.example.test/unavailable-cover.png";
  serveArtifactDirectory(context, [
    artifact({
      id: FIRST_ID,
      title: "No cover report.pdf",
      category: "document",
    }),
    artifact({
      id: SECOND_ID,
      title: "Broken image.png",
      kind: "image",
      category: "image",
      thumbnail: { url: brokenUrl },
    }),
  ]);

  await setupLibraryPage();

  await expect(
    findArtifactAction("No cover report.pdf"),
  ).resolves.toBeInTheDocument();
  const document = screen.getByRole("article", { name: "No cover report.pdf" });
  expect(
    within(document).getByTestId("artifact-catalog-file-preview-icon"),
  ).toHaveTextContent("PDF");
  expect(
    getButtonByName("Preview No cover report.pdf", document),
  ).toBeEnabled();
  const image = screen.getByRole("article", { name: "Broken image.png" });
  const thumbnail = await within(image).findByTestId(
    "artifact-catalog-thumbnail",
  );
  expect(thumbnail).toHaveAttribute("src", brokenUrl);
  fireEvent.error(thumbnail);

  await expect(
    within(image).findByRole("img", { name: "Image artifact" }),
  ).resolves.toBeInTheDocument();
  expect(getButtonByName("Preview Broken image.png", image)).toBeEnabled();
  expect(within(image).getByText("Broken image.png")).toBeInTheDocument();
});

test("The library uses no catalog requests on cold start, search, filtering or reconnect", async () => {
  const photo = artifact({
    id: FIRST_ID,
    kind: "image",
    category: "image",
    title: "Offline photo.png",
    thumbnail: { url: artifactReferencePath(FIRST_ID, "cover.png") },
  });
  const document = artifact({
    id: SECOND_ID,
    category: "document",
    title: "Offline notes.txt",
  });
  const requests: unknown[] = [];
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    requests.push(query);
    return respond(200, { artifacts: [], nextCursor: null });
  });
  let renamed = false;
  const replacement = { ...photo, title: "Renamed photo.png" };
  const cover = "https://covers.example.test/preview.png";
  context.mocks.api(artifactLibraryPreviewsContract.resolve, ({ respond }) => {
    return respond(200, {
      previews: [
        {
          artifactId: FIRST_ID,
          url: cover,
          expiresAt: "2099-01-01T00:00:00Z",
          contentType: "image/png",
        },
      ],
    });
  });
  context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
    const upserts = [];
    if (query.since === undefined) {
      upserts.push(
        { artifact: photo, threadId: null },
        { artifact: document, threadId: null },
      );
    } else if (renamed && Number(query.since) === 2) {
      upserts.push({ artifact: replacement, threadId: null });
    }
    return respond(200, {
      userId: "test-user-123",
      orgId: "org_default",
      throughSeq: renamed ? 3 : 2,
      more: false,
      reset: query.since === undefined,
      upserts,
      deletes: [],
    });
  });
  await setupLibraryPage();
  await findArtifactAction(document.title);
  const card = screen.getByRole("article", { name: photo.title });
  await expect(
    within(card).findByTestId("artifact-catalog-thumbnail"),
  ).resolves.toHaveAttribute("src", cover);
  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  fireEvent.change(search, { target: { value: "PHOTO" } });
  await waitFor(() => {
    expect(getCatalogMain()).not.toHaveTextContent(document.title);
    expect(getCatalogMain()).toHaveTextContent(photo.title);
  });
  fireEvent.change(search, { target: { value: "" } });
  await findArtifactAction(document.title);
  click(categoryTab("Images"));
  await findArtifactAction(photo.title);
  await waitFor(() => {
    return expect(getCatalogMain()).not.toHaveTextContent(document.title);
  });
  renamed = true;
  window.dispatchEvent(new Event("online"));
  await findArtifactAction(replacement.title);
  expect(getCatalogMain()).not.toHaveTextContent(photo.title);
  expect(requests).toHaveLength(0);
});

test("Try again restores the local artifact list and live changes after storage recovers", async () => {
  const open = indexedDB.open.bind(indexedDB);
  let unavailable = true;
  vi.spyOn(indexedDB, "open").mockImplementation((name, version) => {
    if (unavailable && name.startsWith("okou-artifacts-")) {
      throw new DOMException("Storage unavailable", "InvalidStateError");
    }
    return open(name, version);
  });
  const recovered = artifact({
    id: FIRST_ID,
    title: "Recovered local notes.txt",
  });
  const files = [recovered];
  serveArtifactDirectory(context, files);
  await setupLibraryPage();
  const alert = await screen.findByRole("alert");
  unavailable = false;
  click(getButtonByName("Try again", alert));
  await expect(
    findArtifactAction(recovered.title),
  ).resolves.toBeInTheDocument();

  const added = artifact({ id: SECOND_ID, title: "Added after retry.txt" });
  files.push(added);
  context.mocks.ably.trigger("artifact:changed", { artifactId: added.id });
  await expect(findArtifactAction(added.title)).resolves.toBeInTheDocument();
});

test.each(["first read", "directory write", "favorites write"] as const)(
  "Try again restores the directory and stars after IndexedDB aborts its %s",
  async (operation) => {
    const transaction = IDBDatabase.prototype.transaction;
    let unavailable = true;
    vi.spyOn(IDBDatabase.prototype, "transaction").mockImplementation(function (
      this: IDBDatabase,
      ...args
    ) {
      const tx = transaction.apply(this, args);
      if (
        unavailable &&
        this.name.startsWith("okou-artifacts-") &&
        (operation === "first read"
          ? tx.mode === "readonly"
          : tx.mode === "readwrite" &&
            tx.objectStoreNames.contains("artifacts") ===
              (operation === "directory write"))
      ) {
        queueMicrotask(() => {
          tx.abort();
        });
      }
      return tx;
    });
    const recovered = artifact({
      id: FIRST_ID,
      title: "Recovered from cache.txt",
    });
    context.mocks.api(artifactSyncContract.read, ({ respond }) => {
      return respond(200, {
        ...artifactSnapshot([recovered]),
        favorites: {
          reset: true,
          throughSeq: 1,
          more: false,
          upserts: [
            { artifactId: FIRST_ID, createdAt: "2026-12-01T10:10:10.000000Z" },
          ],
          deletes: [],
        },
      });
    });
    await setupLibraryPage();
    const alert = await screen.findByRole("alert");
    expect(
      within(alert).getByText("Couldn't load artifacts."),
    ).toBeInTheDocument();
    unavailable = false;
    click(getButtonByName("Try again", alert));
    await findArtifactAction(recovered.title);
    await waitFor(() => {
      expect(
        getButtonByName("Remove from favorites", getCatalogViewport()),
      ).toBeEnabled();
    });
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  },
);

test("Try again recovers a failed first personal sync without a reconnect", async () => {
  const legacyRequests: unknown[] = [];
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    legacyRequests.push(query);
    return respond(200, { artifacts: [], nextCursor: null });
  });
  let unavailable = true;
  const recovered = artifact({ id: FIRST_ID, title: "Recovered notes.txt" });
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    if (unavailable) {
      return respond(400, {
        error: { code: "BAD_REQUEST", message: "Directory unavailable" },
      });
    }
    return respond(200, {
      userId: "test-user-123",
      orgId: "org_default",
      throughSeq: 1,
      reset: true,
      more: false,
      upserts: [{ artifact: recovered, threadId: null }],
      deletes: [],
    });
  });
  await setupLibraryPage();
  const alert = await screen.findByRole("alert");
  expect(
    within(alert).getByText("Couldn't load artifacts."),
  ).toBeInTheDocument();
  unavailable = false;
  click(getButtonByName("Try again", alert));
  await findArtifactAction(recovered.title);
  expect(legacyRequests).toHaveLength(0);
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
});
