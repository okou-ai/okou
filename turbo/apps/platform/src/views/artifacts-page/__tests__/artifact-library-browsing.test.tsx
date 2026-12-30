import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  artifactCatalogContract,
  type ArtifactCatalogCategory,
  type ArtifactCatalogKind,
  type ArtifactDetail,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { beforeEach, expect, test } from "vitest";

import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { mockedClerk } from "../../../__tests__/mock-auth.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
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
      chatReference: { projectId },
    });
    const second = artifact({
      id: SECOND_ID,
      title,
      chatReference: { projectId },
    });
    context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
      return respond(200, { artifacts: [first, second], nextCursor: null });
    });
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
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ title, chatReference: { projectId: null } })],
      nextCursor: null,
    });
  });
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

test.each(["Grid view", "List view"])(
  "Returning to a category starts at its fresh first page in %s",
  async (view) => {
    const first = artifact({ id: FIRST_ID, title: "Current brief.txt" });
    const second = artifact({ id: SECOND_ID, title: "Earlier brief.txt" });
    const third = artifact({ id: THIRD_ID, title: "Archived brief.txt" });
    const image = artifact({
      id: FOURTH_ID,
      title: "Cover.png",
      kind: "image",
    });
    const documentCursors: (string | undefined)[] = [];
    context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
      if (query.category === "image") {
        return respond(200, { artifacts: [image], nextCursor: null });
      }
      documentCursors.push(query.cursor);
      if (query.cursor === "archive") {
        return respond(200, { artifacts: [third], nextCursor: null });
      }
      return respond(200, {
        artifacts: [query.cursor ? second : first],
        nextCursor: query.cursor ? "archive" : "earlier",
      });
    });
    await setupLibraryPage("/artifacts?category=document");
    await findArtifactAction(first.title);
    click(getRadioByName(view, getCatalogMain()));
    await waitFor(() => {
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
    });
    const viewport = getCatalogViewport();
    click(getButtonByName("Load more", viewport));
    await findArtifactAction(second.title);
    Object.defineProperties(viewport, {
      scrollHeight: { configurable: true, value: 5000 },
      clientHeight: { configurable: true, value: 500 },
    });
    viewport.scrollTop = 480;
    fireEvent.scroll(viewport);
    click(categoryTab("Images"));
    await findArtifactAction(image.title);
    expect(getCatalogViewport().scrollTop).toBe(0);
    click(categoryTab("Documents & PDF"));
    await findArtifactAction(first.title);
    expect(screen.queryByText(second.title)).toBeNull();
    expect(getCatalogViewport().scrollTop).toBe(0);
    expect(documentCursors).toStrictEqual([undefined, "earlier", undefined]);
    click(getButtonByName("Load more", getCatalogViewport()));
    await findArtifactAction(second.title);
    click(getButtonByName("Load more", getCatalogViewport()));
    await findArtifactAction(third.title);
    expect(documentCursors).toStrictEqual([
      undefined,
      "earlier",
      undefined,
      "earlier",
      "archive",
    ]);
  },
);

test("Semantic categories request server-filtered pages while legacy kind URLs and the search query remain usable", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    expect(query).toStrictEqual({
      limit: 60,
      ...(query.category ? { category: query.category } : {}),
      ...(query.kind ? { kind: "file" } : {}),
      keyword: "launch",
      direction: "asc",
      ...(query.cursor ? { cursor: "older-images" } : {}),
    });
    if (query.category) {
      const choice = CATEGORIES.find((candidate) => {
        return candidate.category === query.category;
      });
      if (!choice) {
        throw new Error("Expected a supported browsing category");
      }
      return respond(200, {
        artifacts: [
          artifact({
            id: query.cursor ? THIRD_ID : SECOND_ID,
            kind: choice.kind,
            category: choice.category,
            title: query.cursor ? "launch-archived-cover.png" : choice.title,
          }),
        ],
        nextCursor:
          query.category === "image" && !query.cursor ? "older-images" : null,
      });
    }
    return respond(200, {
      artifacts: [
        artifact({
          id: FIRST_ID,
          title: query.kind
            ? "launch-legacy-file.txt"
            : "launch-all-results.txt",
        }),
      ],
      nextCursor: query.kind ? "unloaded-legacy-page" : null,
    });
  });

  await setupLibraryPage("/artifacts?tab=file&q=launch&direction=asc");

  await expect(
    findArtifactAction("launch-legacy-file.txt"),
  ).resolves.toBeInTheDocument();
  for (const choice of CATEGORIES) {
    click(categoryTab(choice.label));

    await expect(findArtifactAction(choice.title)).resolves.toBeInTheDocument();
    expect(categoryTab(choice.label)).toHaveAttribute("aria-selected", "true");
    const params = new URLSearchParams(window.location.search);
    expect(params.get("category")).toBe(choice.category);
    expect(params.has("tab")).toBeFalsy();
    expect(params.get("q")).toBe("launch");
    expect(params.get("direction")).toBe("asc");
  }
  click(categoryTab("Images"));
  await expect(
    findArtifactAction("launch-cover.png"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Load more", getCatalogViewport()));
  await expect(
    findArtifactAction("launch-archived-cover.png"),
  ).resolves.toBeInTheDocument();
  expect(
    getButtonByName("Preview launch-cover.png", getCatalogViewport()),
  ).toBeInTheDocument();
  click(categoryTab("All"));

  await expect(
    findArtifactAction("launch-all-results.txt"),
  ).resolves.toBeInTheDocument();
  expect(categoryTab("All")).toHaveAttribute("aria-selected", "true");
  expect(
    new URLSearchParams(window.location.search).has("category"),
  ).toBeFalsy();
});

test("Category deep links and browser history restore the selected semantic tab and its results", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    expect(query).toStrictEqual({
      limit: 60,
      category: query.category,
      keyword: "launch",
      direction: "asc",
    });
    return respond(200, {
      artifacts: [
        artifact({
          id: FIRST_ID,
          title: `launch-${query.category}.txt`,
          category: query.category,
        }),
      ],
      nextCursor: null,
    });
  });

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
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ id: FIRST_ID, title: "Remembered view.txt" })],
      nextCursor: null,
    });
  });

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
  const clerk = context.mocks.clerk();
  mockedClerk.setActive.mockImplementation(({ organization }) => {
    const next = [alpha, beta].find((candidate) => {
      return candidate.id === organization;
    });
    if (!next) {
      throw new Error("Expected a Library workspace selection");
    }
    mockedClerk.sessionGetToken.mockResolvedValue(next.id);
    clerk.organization({ activeOrg: next, memberships });
    clerk.stateChanged();
    return Promise.resolve();
  });
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ id: FIRST_ID, title: "Workspace view.txt" })],
      nextCursor: null,
    });
  });

  await setupPage({
    context,
    path: "/artifacts",
    auth: {
      user: { id: "library-reader", fullName: "Library Reader" },
      session: { token: alpha.id },
      organization: { activeOrg: alpha, memberships },
    },
  });

  await expect(
    findArtifactAction("Workspace view.txt"),
  ).resolves.toBeInTheDocument();
  click(getRadioByName("List view", getCatalogMain()));
  await expect(screen.findByRole("table")).resolves.toBeInTheDocument();
  for (const workspace of [beta, alpha]) {
    click(getButtonByName("Switch workspace"));
    const menu = await screen.findByRole("menu");
    click(within(menu).getByText(workspace.name));

    await waitFor(() => {
      expect(window.location.pathname).toBe("/");
      expect(menu).not.toBeInTheDocument();
      expect(
        within(getButtonByName("Switch workspace")).getByRole("img", {
          name: workspace.name,
        }),
      ).toBeInTheDocument();
    });
    click(
      linkByName(
        "Artifacts",
        screen.getByRole("navigation", { name: "Sidebar" }),
      ),
    );

    const view = workspace.id === beta.id ? "Grid view" : "List view";
    await waitFor(() => {
      expect(window.location.pathname).toBe("/artifacts");
      expect(
        getButtonByName("Preview Workspace view.txt", getCatalogViewport()),
      ).toBeInTheDocument();
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
      expect(
        screen.getByRole(view === "List view" ? "table" : "article", {
          name: view === "List view" ? undefined : "Workspace view.txt",
        }),
      ).toBeInTheDocument();
    });
  }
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
    context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
      return respond(200, {
        artifacts: deleted ? [summary] : [summary, unavailable],
        nextCursor: null,
      });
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

test("Local date groups combine accumulated pages in both views without page-local or UTC-date groups", async () => {
  mockNow(new Date("2026-11-26T01:00:00Z"), context.signal);
  context.mocks.data.userPreferences({
    timezone: "America/Los_Angeles",
    locale: "en-US",
  });
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    return respond(200, {
      artifacts: query.cursor
        ? [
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
          ]
        : [
            artifact({
              id: FIRST_ID,
              title: "Latest today.txt",
              createdAt: "2026-11-26T00:30:00Z",
            }),
          ],
      nextCursor: query.cursor ? null : "earlier-dates",
    });
  });

  await setupLibraryPage();

  await expect(
    findArtifactAction("Latest today.txt"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByRole("region", { name: "Today" })).toContainElement(
    itemFor("Latest today.txt"),
  );
  click(getButtonByName("Load more", getCatalogViewport()));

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

test("A date group continued by a whole later page stays one section until the next date", async () => {
  mockNow(new Date("2026-11-26T20:00:00Z"), context.signal);
  context.mocks.data.userPreferences({ timezone: "UTC", locale: "en-US" });
  const pages = new Map([
    [
      undefined,
      {
        artifacts: [
          artifact({
            id: FIRST_ID,
            title: "Evening.txt",
            createdAt: "2026-11-26T18:00:00Z",
          }),
        ],
        nextCursor: "afternoon",
      },
    ],
    [
      "afternoon",
      {
        artifacts: [
          artifact({
            id: SECOND_ID,
            title: "Afternoon.txt",
            createdAt: "2026-11-26T14:00:00Z",
          }),
        ],
        nextCursor: "morning",
      },
    ],
    [
      "morning",
      {
        artifacts: [
          artifact({
            id: THIRD_ID,
            title: "Morning.txt",
            createdAt: "2026-11-26T08:00:00Z",
          }),
          artifact({
            id: FOURTH_ID,
            title: "Last night.txt",
            createdAt: "2026-11-25T22:00:00Z",
          }),
        ],
        nextCursor: null,
      },
    ],
  ]);
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    const page = pages.get(query.cursor);
    if (!page) {
      throw new Error(`Unexpected Library cursor ${String(query.cursor)}`);
    }
    return respond(200, page);
  });

  await setupLibraryPage();

  await expect(findArtifactAction("Evening.txt")).resolves.toBeInTheDocument();
  click(getButtonByName("Load more", getCatalogViewport()));
  await expect(
    findArtifactAction("Afternoon.txt"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Load more", getCatalogViewport()));
  await expect(
    findArtifactAction("Last night.txt"),
  ).resolves.toBeInTheDocument();

  for (const view of ["Grid view", "List view"]) {
    click(getRadioByName(view, getCatalogMain()));
    await waitFor(() => {
      expect(getRadioByName(view, getCatalogMain())).toHaveAttribute(
        "aria-checked",
        "true",
      );
    });
    expect(
      screen.getAllByRole("heading", { name: "Today", level: 2 }),
    ).toHaveLength(1);
    const today = screen.getByRole("region", { name: "Today" });
    for (const title of ["Evening.txt", "Afternoon.txt", "Morning.txt"]) {
      expect(today).toContainElement(itemFor(title));
    }
    expect(screen.getByRole("region", { name: "Yesterday" })).toContainElement(
      itemFor("Last night.txt"),
    );
  }
});

test("a category switch cancels paging and leaves the cursor usable on return", async () => {
  const pending = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  const cursors: string[] = [];
  context.mocks.api(
    artifactCatalogContract.list,
    async ({ query, request, respond }) => {
      if (query.category === "image") {
        return respond(200, {
          artifacts: [
            artifact({ id: THIRD_ID, kind: "image", title: "Cover.png" }),
          ],
          nextCursor: null,
        });
      }
      if (!query.cursor) {
        return respond(200, {
          artifacts: [artifact({ id: FIRST_ID, title: "Current.txt" })],
          nextCursor: "older",
        });
      }
      cursors.push(query.cursor);
      if (!pending.settled()) {
        pending.resolve(request.signal);
        await release.promise;
        return respond(200, {
          artifacts: [artifact({ id: FOURTH_ID, title: "Stale.txt" })],
          nextCursor: null,
        });
      }
      return respond(200, {
        artifacts: [artifact({ id: SECOND_ID, title: "Retried.txt" })],
        nextCursor: null,
      });
    },
  );
  await setupLibraryPage("/artifacts?category=document");
  await findArtifactAction("Current.txt");
  click(getButtonByName("Load more", getCatalogViewport()));
  const signal = await pending.promise;
  try {
    click(categoryTab("Images"));
    await findArtifactAction("Cover.png");
    expect(signal.aborted).toBeTruthy();
    click(categoryTab("Documents & PDF"));
    await findArtifactAction("Current.txt");
    click(getButtonByName("Load more", getCatalogViewport()));
    await findArtifactAction("Retried.txt");
    expect(cursors).toStrictEqual(["older", "older"]);
  } finally {
    release.resolve();
  }
  expect(screen.queryByText("Stale.txt")).toBeNull();
});

test("Scrolling within two viewport heights of the end loads the next Library page", async () => {
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    return respond(
      200,
      query.cursor === "older"
        ? {
            artifacts: [artifact({ id: SECOND_ID, title: "Older.txt" })],
            nextCursor: null,
          }
        : {
            artifacts: [artifact({ id: FIRST_ID, title: "Newest.txt" })],
            nextCursor: "older",
          },
    );
  });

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
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [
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
      ],
      nextCursor: null,
    });
  });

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

test("An enabled library uses no catalog requests on cold start, search, filtering or reconnect", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, { enabled: [FeatureSwitchKey.ArtifactLocalSync] });
  });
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

test("Try again recovers a failed first personal sync without a reconnect", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, { enabled: [FeatureSwitchKey.ArtifactLocalSync] });
  });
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
