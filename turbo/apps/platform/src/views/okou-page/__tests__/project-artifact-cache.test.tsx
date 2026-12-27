import {
  artifactMentionCandidatesContract,
  type ArtifactMentionCandidate,
  type ArtifactMentionCandidatesResponse,
} from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import type { ChatThreadSnapshotProjection } from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  continuitySidebarLink,
  continuityThread,
  installContinuityWorkspace,
} from "./chat-continuity-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { project } from "./project-editor-fixtures.ts";

const context = testContext();

function artifactWorkspace(caseId: number) {
  const atlas = project("Atlas"),
    beacon = project("Beacon");
  const first = {
      ...continuityThread(caseId, 1, "Atlas writing desk"),
      projectId: atlas.id,
    },
    sibling = {
      ...continuityThread(caseId, 2, "Atlas research desk"),
      projectId: atlas.id,
    },
    other = {
      ...continuityThread(caseId, 3, "Beacon writing desk"),
      projectId: beacon.id,
    };
  const threads = [first, sibling, other];
  const workspace = installContinuityWorkspace(context, { caseId, threads });
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [atlas, beacon],
      latestEventId: null,
      latestSeqId: 1,
    });
  });
  context.mocks.api(projectsContract.threads, ({ params, respond }) => {
    return respond(200, {
      threads: threads.filter((thread) => {
        return thread.projectId === params.id;
      }),
      nextAfter: null,
    });
  });
  return {
    atlas,
    beacon,
    first,
    sibling,
    other,
    threads,
    ...workspace,
    pageOptions: {
      ...workspace.pageOptions,
      auth: {
        ...workspace.pageOptions.auth,
        user: {
          ...workspace.pageOptions.auth.user,
          id: "user_3EWY21Oe3f15kfs3yYmbGgDb3NV",
        },
      },
    },
  };
}

function artifact(
  title: string,
  source: ChatThreadSnapshotProjection,
): ArtifactMentionCandidate {
  return {
    id: crypto.randomUUID(),
    title,
    kind: "presentation",
    sourceChatThread: { id: source.id, title: source.title },
  };
}

interface CatalogRequest {
  readonly projectId: string;
  readonly keyword: string | undefined;
  readonly cursor: string | undefined;
  readonly limit: number;
}

function mockCatalogs(
  threads: readonly ChatThreadSnapshotProjection[],
  response: (request: CatalogRequest) => ArtifactMentionCandidatesResponse,
  unavailable?: () => boolean,
  /** Holds a request's response until the returned promise settles. */
  hold?: (request: CatalogRequest) => Promise<unknown> | undefined,
) {
  // Observe only the HTTP budget; menu assertions establish the page result.
  const requests: CatalogRequest[] = [];
  context.mocks.api(
    artifactMentionCandidatesContract.list,
    async ({ params, query, respond }) => {
      const projectId = threads.find((thread) => {
        return thread.id === params.id;
      })?.projectId;
      if (!projectId) {
        throw new Error("Artifact candidates require a Project Chat");
      }
      const request = {
        projectId,
        keyword: query.keyword,
        cursor: query.cursor,
        limit: query.limit,
      };
      requests.push(request);
      await hold?.(request);
      if (unavailable?.()) {
        return respond(503, {
          error: {
            code: "UNAVAILABLE",
            message: "Artifact catalog unavailable",
          },
        });
      }
      return respond(200, response(request));
    },
  );
  return requests;
}

async function openChat(
  thread: ChatThreadSnapshotProjection,
  projectName: string,
) {
  const toggle = await findFastControl(
    "button",
    "Show or hide chats in " + projectName,
  );
  if (toggle.getAttribute("aria-expanded") !== "true") {
    click(toggle);
  }
  const link = await waitFor(() => {
    return continuitySidebarLink(thread.id);
  });
  click(link);
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + thread.id);
    expect(screen.getByTestId("chat-thread-header-title")).toHaveTextContent(
      thread.title!,
    );
    expect(screen.queryByTestId("chat-thread-suggestion-menu")).toBeNull();
  });
  return await findComposerEditor();
}

async function findArtifactMenu(title: string) {
  return await waitFor(() => {
    const panel = screen.getByTestId("chat-thread-suggestion-menu");
    expect(within(panel).getByText(title)).toBeInTheDocument();
    return panel;
  });
}

async function dismissMentions(text: string) {
  const editor = await findComposerEditor();
  await fill(editor, text);
  await waitFor(() => {
    expect(editor).toHaveTextContent(text);
    expect(screen.queryByTestId("chat-thread-suggestion-menu")).toBeNull();
  });
}

async function openProjectArtifactPage(caseId: number) {
  const workspace = artifactWorkspace(caseId);
  const { atlas, first, sibling, other } = workspace;
  const atlasPlan = artifact("Atlas launch plan", sibling),
    atlasMetrics = artifact("Atlas metrics", first),
    beaconPlan = artifact("Beacon launch plan", other);
  const requests = mockCatalogs(workspace.threads, ({ projectId }) => {
    return {
      projectId,
      artifacts:
        projectId === atlas.id ? [atlasPlan, atlasMetrics] : [beaconPlan],
      nextCursor: null,
    };
  });
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
  });
  const editor = await findComposerEditor();
  expect(screen.getByTestId("chat-thread-header-title")).toHaveTextContent(
    first.title!,
  );
  expect(requests).toHaveLength(0);
  return { workspace, editor, atlasPlan, atlasMetrics, beaconPlan, requests };
}

test("loads a complete Project directory on first mention and reuses it while typing and switching Chats", async () => {
  const { workspace, editor, atlasPlan, atlasMetrics, requests } =
    await openProjectArtifactPage(950);
  const { atlas, sibling } = workspace;
  await fill(editor, "Review @");
  let panel = await findArtifactMenu(atlasPlan.title);
  expect(within(panel).getByText(atlasMetrics.title)).toBeInTheDocument();
  expect(requests).toStrictEqual([
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
  ]);

  await userEvent.setup({ delay: null }).keyboard("metrics");
  await waitFor(() => {
    const filteredPanel = screen.getByTestId("chat-thread-suggestion-menu");
    expect(editor).toHaveTextContent("Review @metrics");
    expect(
      within(filteredPanel).getByText(atlasMetrics.title),
    ).toBeInTheDocument();
    expect(within(filteredPanel).queryByText(atlasPlan.title)).toBeNull();
  });
  await dismissMentions("Atlas draft");
  await fill(editor, "Again @atlas");
  await findArtifactMenu(atlasPlan.title);
  expect(requests).toHaveLength(1);

  const siblingEditor = await openChat(sibling, atlas.name);
  await fill(siblingEditor, "@");
  panel = await findArtifactMenu(atlasPlan.title);
  expect(within(panel).getByText(atlasMetrics.title)).toBeInTheDocument();
  expect(requests).toHaveLength(1);
});

test("reuses the first Project directory after switching to another Project and back", async () => {
  const { workspace, editor, atlasPlan, atlasMetrics, beaconPlan, requests } =
    await openProjectArtifactPage(955);
  const { atlas, beacon, first, other } = workspace;
  await fill(editor, "@");
  let panel = await findArtifactMenu(atlasPlan.title);
  expect(within(panel).getByText(atlasMetrics.title)).toBeInTheDocument();
  expect(requests).toHaveLength(1);
  // Keep the restored draft from opening a mention on return.
  await dismissMentions("Atlas draft");

  const otherEditor = await openChat(other, beacon.name);
  expect(requests).toHaveLength(1);
  await fill(otherEditor, "@");
  panel = await findArtifactMenu(beaconPlan.title);
  expect(within(panel).queryByText(atlasPlan.title)).toBeNull();
  expect(requests).toHaveLength(2);

  const returningEditor = await openChat(first, atlas.name);
  await fill(returningEditor, "@");
  panel = await findArtifactMenu(atlasPlan.title);
  expect(within(panel).getByText(atlasMetrics.title)).toBeInTheDocument();
  expect(within(panel).queryByText(beaconPlan.title)).toBeNull();
  expect(requests).toHaveLength(2);
});

test("a catalog notice refreshes an inactive Project on return without loading its unmounted menu", async () => {
  const workspace = artifactWorkspace(951);
  const { atlas, beacon, first, other } = workspace;
  let atlasArtifact = artifact("Atlas original outline", first),
    beaconArtifact = artifact("Beacon original outline", other);
  const requests = mockCatalogs(workspace.threads, ({ projectId }) => {
    return {
      projectId,
      artifacts: [projectId === atlas.id ? atlasArtifact : beaconArtifact],
      nextCursor: null,
    };
  });
  await setupPage({
    context,
    path: "/chats/" + other.id,
    ...workspace.pageOptions,
  });
  await fill(await findComposerEditor(), "@");
  await findArtifactMenu(beaconArtifact.title);
  await dismissMentions("Beacon draft");
  await fill(await openChat(first, atlas.name), "@");
  await findArtifactMenu(atlasArtifact.title);

  atlasArtifact = { ...atlasArtifact, title: "Atlas revised outline" };
  beaconArtifact = { ...beaconArtifact, title: "Beacon revised outline" };
  context.mocks.ably.trigger("chatArtifactCatalogChanged:" + other.id, {});
  // This visible refresh synchronizes the preceding user-channel notice.
  context.mocks.ably.trigger("chatArtifactCatalogChanged:" + first.id, {});
  let panel = await findArtifactMenu(atlasArtifact.title);
  expect(within(panel).queryByText(beaconArtifact.title)).toBeNull();
  expect(
    requests.filter((request) => {
      return request.projectId === beacon.id;
    }),
  ).toHaveLength(1);

  await dismissMentions("Atlas draft");
  const returningEditor = await openChat(other, beacon.name);
  expect(
    requests.filter((request) => {
      return request.projectId === beacon.id;
    }),
  ).toHaveLength(1);
  await fill(returningEditor, "@");
  panel = await findArtifactMenu(beaconArtifact.title);
  expect(within(panel).queryByText("Beacon original outline")).toBeNull();
  expect(within(panel).queryByText(atlasArtifact.title)).toBeNull();
  expect(
    requests.filter((request) => {
      return request.projectId === beacon.id;
    }),
  ).toHaveLength(2);
});

test("typing searches beyond the first lightweight page when the Project directory is incomplete", async () => {
  const workspace = artifactWorkspace(952);
  const { atlas, first, sibling } = workspace;
  const firstPage = [artifact("Catalog item 001", first)];
  const beyondFirstPage = artifact("Zephyr revenue model", sibling);
  const search = context.mocks.deferred<undefined>();
  const requests = mockCatalogs(
    workspace.threads,
    ({ projectId, keyword }) => {
      return {
        projectId,
        artifacts: keyword ? [beyondFirstPage] : firstPage,
        nextCursor: keyword ? null : "next-artifact-page",
      };
    },
    undefined,
    ({ keyword }) => {
      return keyword ? search.promise : undefined;
    },
  );
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
  });
  const editor = await findComposerEditor();
  await fill(editor, "@");
  let panel = await findArtifactMenu("Catalog item 001");
  expect(within(panel).queryByText(beyondFirstPage.title)).toBeNull();
  expect(requests).toStrictEqual([
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
  ]);

  // Until the debounced search answers, the menu holds a placeholder rather
  // than claiming the loaded page's lack of matches is the result — including
  // during the typing pause before the search is sent.
  let claimedNoResults = false;
  const observer = new MutationObserver(() => {
    if (
      document.querySelector(
        '[data-testid="chat-thread-suggestion-menu"] [role="status"]',
      )
    ) {
      claimedNoResults = true;
    }
  });
  observer.observe(document.body, { childList: true, subtree: true });
  await fill(editor, "@Zephyr");
  await waitFor(() => {
    expect(requests).toHaveLength(2);
  });
  const pending = screen.getByTestId("chat-thread-suggestion-menu");
  expect(
    within(pending).getByTestId("chat-thread-suggestion-loading"),
  ).toBeInTheDocument();
  observer.disconnect();
  expect(claimedNoResults).toBeFalsy();
  search.resolve(undefined);
  panel = await findArtifactMenu(beyondFirstPage.title);
  expect(within(panel).queryByText("Catalog item 001")).toBeNull();
  expect(requests).toStrictEqual([
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
    { projectId: atlas.id, keyword: "Zephyr", cursor: undefined, limit: 100 },
  ]);
});

test("an unchanged keyword query searches beyond page one when a catalog notice makes the directory incomplete", async () => {
  const workspace = artifactWorkspace(953);
  const { atlas, first, sibling } = workspace;
  const originalPlan = artifact("Atlas original plan", first),
    beyondFirstPage = artifact("Atlas expansion plan", sibling);
  const firstPage = [artifact("Catalog item 001", first)];
  let complete = true;
  const refresh = context.mocks.deferred<undefined>();
  const requests = mockCatalogs(
    workspace.threads,
    ({ projectId, keyword }) => {
      return {
        projectId,
        artifacts: keyword
          ? [beyondFirstPage]
          : complete
            ? [originalPlan]
            : firstPage,
        nextCursor: keyword || complete ? null : "next-artifact-page",
      };
    },
    undefined,
    ({ keyword }) => {
      return !keyword && !complete ? refresh.promise : undefined;
    },
  );
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
  });
  const editor = await findComposerEditor();
  await fill(editor, "@plan");
  await findArtifactMenu(originalPlan.title);
  expect(requests).toStrictEqual([
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
  ]);

  complete = false;
  context.mocks.ably.trigger("chatArtifactCatalogChanged:" + first.id, {});
  // While the same query refreshes, its rows (and the selection over them)
  // hold still instead of collapsing to a placeholder.
  await waitFor(() => {
    expect(requests).toHaveLength(2);
  });
  const refreshing = screen.getByTestId("chat-thread-suggestion-menu");
  expect(within(refreshing).getByText(originalPlan.title)).toBeInTheDocument();
  expect(
    within(refreshing).queryByTestId("chat-thread-suggestion-loading"),
  ).toBeNull();
  refresh.resolve(undefined);
  // No editor action follows the notice: the open query must reconcile itself.
  const panel = await findArtifactMenu(beyondFirstPage.title);
  expect(editor).toHaveTextContent("@plan");
  expect(within(panel).queryByText(originalPlan.title)).toBeNull();
  expect(requests).toStrictEqual([
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
    { projectId: atlas.id, keyword: "plan", cursor: undefined, limit: 100 },
  ]);
});

test("reopening a mention retries a failed directory once and reuses the recovered catalog", async () => {
  const workspace = artifactWorkspace(954);
  const { atlas, first, sibling } = workspace;
  const recoveredPlan = artifact("Atlas recovered plan", sibling);
  let catalogAvailable = false;
  const requests = mockCatalogs(
    workspace.threads,
    ({ projectId }) => {
      return { projectId, artifacts: [recoveredPlan], nextCursor: null };
    },
    () => {
      return !catalogAvailable;
    },
  );
  await setupPage({
    context,
    path: "/chats/" + first.id,
    ...workspace.pageOptions,
  });
  const editor = await findComposerEditor();
  await fill(editor, "@");
  // The failing HTTP boundary is observable even though there are no artifact rows.
  await waitFor(() => {
    expect(editor).toHaveTextContent("@");
    expect(requests).toStrictEqual([
      {
        projectId: atlas.id,
        keyword: undefined,
        cursor: undefined,
        limit: 100,
      },
    ]);
  });
  await expect(
    screen.findByText("Artifact catalog unavailable"),
  ).resolves.toBeInTheDocument();
  await dismissMentions("Recovery draft");
  expect(requests).toHaveLength(1);

  catalogAvailable = true;
  await fill(editor, "@");
  await findArtifactMenu(recoveredPlan.title);
  expect(requests).toStrictEqual([
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
    { projectId: atlas.id, keyword: undefined, cursor: undefined, limit: 100 },
  ]);

  await dismissMentions("Recovered draft");
  await fill(editor, "@plan");
  await findArtifactMenu(recoveredPlan.title);
  expect(requests).toHaveLength(2);
});

test("Switching chats while Project artifacts load lets the new composer select a match for its own keyword", async () => {
  const { atlas, first, sibling, pageOptions } = artifactWorkspace(957);
  const directory = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  const current = artifact("Nimbus analysis", sibling);
  const previous = artifact("Orchid plan", first);
  context.mocks.api(
    artifactMentionCandidatesContract.list,
    async ({ query, request, respond, withSignal }) => {
      if (!query.keyword) {
        if (!directory.settled()) {
          directory.resolve(request.signal);
        }
        await withSignal(release.promise);
        return respond(200, {
          projectId: atlas.id,
          artifacts: [],
          nextCursor: "another-page",
        });
      }
      return respond(200, {
        projectId: atlas.id,
        artifacts: [query.keyword === "Nimbus" ? current : previous],
        nextCursor: null,
      });
    },
  );
  await setupPage({ context, ...pageOptions, path: "/chats/" + first.id });
  const original = await findComposerEditor();
  try {
    await fill(original, "Compare @Orchid");
    const pending = await directory.promise;
    const replacement = await openChat(sibling, atlas.name);
    expect(replacement).not.toHaveTextContent("Compare @Orchid");
    await fill(replacement, "Review @Nimbus");
    await expect(
      screen.findByTestId("chat-thread-suggestion-loading"),
    ).resolves.toBeInTheDocument();
    expect(replacement).toHaveTextContent("Review @Nimbus");
    expect(pending.aborted).toBeFalsy();
  } finally {
    release.resolve();
  }
  const menu = await findArtifactMenu(current.title);
  expect(within(menu).queryByText(previous.title)).toBeNull();
  await userEvent.setup({ delay: null }).keyboard("{Enter}");
  const editor = await findComposerEditor();
  expect(editor).toHaveTextContent("Review Nimbus analysis");
  expect(editor).not.toHaveTextContent("Orchid");
});

test("Rapidly replacing a partial directory search retires the previous keyword", async () => {
  const { atlas, first, pageOptions } = artifactWorkspace(958);
  const older = artifact("Orchid plan", first);
  const newer = artifact("Nimbus report", first);
  const searching = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    artifactMentionCandidatesContract.list,
    async ({ query, respond }) => {
      if (query.keyword === "Orchid") {
        searching.resolve();
        await release.promise;
      }
      return respond(200, {
        projectId: atlas.id,
        artifacts: query.keyword
          ? [query.keyword === "Orchid" ? older : newer]
          : [],
        nextCursor: query.keyword ? null : "another-page",
      });
    },
  );
  await setupPage({ context, ...pageOptions, path: "/chats/" + first.id });
  const editor = await findComposerEditor();
  try {
    await fill(editor, "@Orchid");
    await searching.promise;
    await fill(editor, "@Nimbus");
    await findArtifactMenu(newer.title);
  } finally {
    await act(() => {
      release.resolve();
      return release.promise;
    });
  }
  await userEvent.setup({ delay: null }).keyboard("{Enter}");
  expect(editor).toHaveTextContent(newer.title);
  expect(editor).not.toHaveTextContent(older.title);
});

test.each(["directory", "keyword search"] as const)(
  "A late Project %s cannot expose a previous session’s files in the mention menu",
  async (phase) => {
    const { first, sibling, atlas, pageOptions } = artifactWorkspace(959);
    const reading = context.mocks.deferred<void>();
    const release = context.mocks.deferred<void>();
    const older = artifact("Atlas original", first);
    let replaced = false;
    context.mocks.api(
      artifactMentionCandidatesContract.list,
      async ({ query, respond }) => {
        if (phase === "keyword search" && !query.keyword) {
          return respond(200, {
            projectId: atlas.id,
            artifacts: [],
            nextCursor: "another-page",
          });
        }
        const previous = !replaced;
        if (previous) {
          reading.resolve();
          await release.promise;
        }
        return respond(200, {
          projectId: atlas.id,
          artifacts: previous ? [older] : [],
          nextCursor: null,
        });
      },
    );
    const text = phase === "directory" ? "Find @" : "Find @Atlas";
    await setupPage({ context, ...pageOptions, path: "/chats/" + first.id });
    try {
      const editor = await findComposerEditor();
      await fill(editor, text);
      await reading.promise;
      replaced = true;
      const clerk = context.mocks.clerk();
      act(() => {
        clerk.user(pageOptions.auth.user, {
          id: "new-project-session",
          token: "new",
        });
        clerk.stateChanged();
      });
      await fill(
        await findComposerEditor(),
        phase === "directory" ? "Review @" : "Review @Atlas",
      );
      const menu = await screen.findByTestId("chat-thread-suggestion-menu");
      await within(menu).findByText(sibling.title!);
    } finally {
      await act(() => {
        release.resolve();
        return release.promise;
      });
    }
    const menu = screen.getByTestId("chat-thread-suggestion-menu");
    expect(within(menu).queryByText(older.title)).toBeNull();
    click(within(menu).getByText(sibling.title!));
    await expect(findComposerEditor()).resolves.toHaveTextContent(
      sibling.title!,
    );
  },
);
