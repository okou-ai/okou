import { serveArtifactDirectory } from "../../../mocks/artifact-snapshot.ts";
import { openWorkspaceChannels } from "./sidebar-account-test-helpers.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { attachment, serveReference } from "./attachment-preview-boundaries.ts";
import {
  artifactFile,
  mockMessageArtifactDetails,
} from "./chat-attachment-test-helpers.ts";
import {
  chatListThread,
  sidebarThreadTitles,
} from "./chat-list-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  artifactSummary,
  fileArtifactDetail,
  openResourceArtifact,
} from "./chat-navigation-artifact-test-helpers.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  chatThreadMarkReadContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
import {
  mockSidebarThreadStory,
  threadLinkByTitle,
} from "./sidebar-test-helpers.tsx";

const context = testContext();
const release = chatListThread(33, "Release plan");
const incident = chatListThread(32, "Incident notes");
const archived = chatListThread(31, "Archived context", { archived: true });
const projectId = "77777777-0000-4000-8000-000000000031";
const timestamp = "2026-06-02T11:30:00Z";
const sideChatQuery = `?pnl_type=chat&pnl_threadId=${incident.id}`;
const pinnedChatQuery = sideChatQuery + "&pnl_pinned=1";

function mockLaunchProject(folder?: { connectionId: string; path: string }) {
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [
        {
          id: projectId,
          name: "Launch",
          ...folder,
          createdAt: timestamp,
          updatedAt: timestamp,
        },
      ],
      latestEventId: null,
      latestSeqId: 0,
    });
  });
}

const connectionId = "11111111-1111-4111-8111-111111111111";
function mockLocalProject() {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: connectionId,
          displayName: "Studio Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: connectionId,
              kind: "desktop",
              displayName: "Studio Mac",
              lastSeenAt: null,
            },
          ],
        },
      ],
    });
  });
  mockLaunchProject({
    connectionId,
    path: "/work/launch",
  });
}

function railLink(label: string): HTMLElement {
  const rail = screen.getByTestId("labeled-nav-rail");
  const link = queryAllByRoleFast("link", rail).find((candidate) => {
    return candidate.getAttribute("aria-label") === label;
  });
  if (!link) {
    throw new Error(`Expected rail link named "${label}"`);
  }
  return link;
}

async function openChatWorkspace(
  threads: ReturnType<typeof chatListThread>[],
  path: string,
  workspaceMode = false,
) {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 871,
    threads,
  });
  mockSidebarThreadStory(context, threads);
  await setupPage({
    context,
    ...pageOptions,
    path,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: workspaceMode,
    },
  });
  await waitFor(() => {
    expect(sidebarThreadTitles()).toContain(threads[0]!.title);
  });
}

async function goToWorkflows() {
  click(railLink("Workflows"));
  await screen.findByRole("heading", { name: "Workflows" });
  expect(window.location.pathname).toBe("/workflows");
}

function menuChoice(label: string) {
  return waitFor(() => {
    const opt = [
      ...queryAllByRoleFast("menuitem"),
      ...queryAllByRoleFast("menuitemradio"),
    ].find((element) => {
      return element.textContent?.trim().startsWith(label);
    });
    expect(opt).toBeDefined();
    return opt!;
  });
}

const pinLabel = "Pin panel";

function panelKey() {
  return { key: "B", code: "KeyB", shiftKey: true, ctrlKey: true };
}

async function startNewChat(path: string) {
  fireEvent.keyDown(document, {
    key: "O",
    code: "KeyO",
    shiftKey: true,
    ctrlKey: true,
  });
  await waitFor(() => {
    expect(location.pathname + location.search + location.hash).toBe(path);
  });
}

function newChatKey() {
  return { key: "O", code: "KeyO", metaKey: true, shiftKey: true };
}

test("a folded side chat stays unread until the reply is revealed", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 872,
    threads: [release, incident],
    chatEventRows: mockChatEventRows(
      normalizeMockChatEvents(
        [
          {
            id: crypto.randomUUID(),
            role: "assistant",
            content: "Unseen side reply",
            createdAt: timestamp,
          },
        ],
        incident.id,
      ),
    ),
  });
  const receipts: string[] = [];
  context.mocks.api(chatThreadsContract.indicators, ({ respond }) => {
    return respond(200, {
      threads: { [incident.id]: "unread" },
      unreadAt: { [incident.id]: timestamp },
    });
  });
  context.mocks.api(
    chatThreadMarkReadContract.markRead,
    ({ params, respond }) => {
      receipts.push(params.id);
      return respond(200, { lastReadAt: timestamp });
    },
  );
  await setupPage({
    context,
    ...pageOptions,
    path: `/chats/${release.id}?pnl_type=chat&pnl_threadId=${incident.id}&pnl_collapsed=1`,
  });
  const reply = await screen.findByText("Unseen side reply");
  expect(reply).not.toBeVisible();
  expect(receipts).toStrictEqual([]);
  expect(threadLinkByTitle("Incident notes")).toHaveAccessibleName(
    "Incident notes Unread",
  );
  fireEvent.keyDown(document, panelKey());
  await waitFor(() => {
    expect(reply).toBeVisible();
    expect(receipts).toStrictEqual([incident.id]);
    expect(threadLinkByTitle("Incident notes")).toHaveAccessibleName(
      "Incident notes",
    );
  });
});

test("Cmd+Shift+B keeps the same side chat and history entry while folding and unfolding", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  const path = `/chats/${release.id}?pnl_type=chat&pnl_threadId=${incident.id}`;
  await openChatWorkspace([release, incident], path);
  const pane = await screen.findByTestId("chat-thread-sidebar-pane");
  const editor = await within(pane).findByRole("textbox", { name: "Message" });
  const entries = window.history.length;
  const key = { ...panelKey(), ctrlKey: false, metaKey: true };
  fireEvent.keyDown(editor, key);
  await waitFor(() => {
    expect(pane).toHaveAttribute("hidden");
  });
  expect(editor).toBeInTheDocument();
  expect(location.pathname + location.search).toBe(path + "&pnl_collapsed=1");
  expect(queryFastControl("button", "Panel tabs")).toBeNull();
  fireEvent.keyDown(document, { ...key, repeat: true });
  expect(pane).toHaveAttribute("hidden");
  fireEvent.keyDown(document, key);
  await waitFor(() => {
    expect(within(pane).getByRole("textbox", { name: "Message" })).toBe(editor);
  });
  expect(location.pathname + location.search).toBe(path);
  expect(window.history).toHaveLength(entries);
});

test("A side chat offers only sharing, pinning and the panel toggle while the main chat keeps its tools", async () => {
  mockLocalProject();
  const path = "/chats/" + release.id + sideChatQuery;
  await openChatWorkspace(
    [release, { ...incident, projectId, muted: true }],
    path,
    true,
  );
  const pane = await screen.findByTestId("chat-thread-sidebar-pane");
  const share = await findFastControl("button", "Share messages", pane);
  const sideHeader = share.closest("header")!;
  expect(sideHeader).toHaveTextContent(incident.title!);
  expect(
    queryAllByRoleFast("button", sideHeader).map((button) => {
      return button.getAttribute("aria-label");
    }),
  ).toStrictEqual(["Share messages", pinLabel, "Toggle right panel"]);
  const more = await findFastControl("button", "More actions");
  expect(pane).not.toContainElement(more);
  click(share);
  click(await findFastControl("button", "Cancel", sideHeader));
  click(await findFastControl("button", "Toggle right panel", pane));
  await waitFor(() => {
    expect(pane).toHaveAttribute("hidden");
  });
  await expect(
    findFastControl("button", "Panel tabs"),
  ).resolves.toHaveTextContent("1");
  click(
    await findFastControl(
      "button",
      "Toggle right panel",
      more.closest("header")!,
    ),
  );
  await waitFor(() => {
    expect(pane).not.toHaveAttribute("hidden");
  });
  expect(location.pathname + location.search).toBe(path);
});

test("The right panel button follows the visible header and shares the shortcut's selection", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  await openChatWorkspace([release, incident], "/chats/" + release.id, true);
  const user = userEvent.setup();
  const name = "Toggle right panel";
  const show = await findFastControl("button", name);
  expect(show).toHaveAttribute("aria-pressed", "false");
  await user.hover(show);
  await expect(screen.findByRole("tooltip")).resolves.toHaveTextContent("⌘⇧B");
  await user.click(show);
  const guide = await screen.findByRole("complementary", {
    name: "Open in the right panel",
  });
  expect(guide).toHaveTextContent(
    "Hold ⌥ and click a chat in the sidebar to open it here.",
  );
  const hide = await findFastControl("button", name, guide);
  expect(hide).toHaveAttribute("aria-pressed", "true");
  expect(show).not.toBeInTheDocument();
  expect(hide).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+Shift+B Control+Shift+B",
  );
  await user.click(hide);
  expect(guide).not.toBeVisible();
  await expect(findFastControl("button", name)).resolves.toHaveAttribute(
    "aria-pressed",
    "false",
  );
  await user.keyboard("{Meta>}{Shift>}b{/Shift}{/Meta}");
  await waitFor(() => {
    expect(guide).toBeVisible();
  });
  fireEvent.click(await findFastControl("link", "Incident notes"), {
    altKey: true,
  });
  await waitFor(() => {
    expect(location.search).toBe(pinnedChatQuery);
  });
  expect(guide).not.toBeInTheDocument();
});

test("The pin shortcut keeps the panel across chats and shares its state with the button", async () => {
  await openChatWorkspace([release, incident], "/chats/" + release.id, true);
  const user = userEvent.setup();
  const shortcut = "{Control>}{Alt>}s{/Alt}{/Control}";
  click(await findFastControl("button", "Toggle right panel"));
  const pin = await findFastControl("button", pinLabel);
  expect(pin).toHaveAttribute("aria-keyshortcuts", "Meta+Alt+S Control+Alt+S");
  const editor = await findComposerEditor();
  editor.focus();
  await user.keyboard(
    "{Control>}{Alt>}{AltGraph>}s{/AltGraph}{/Alt}{/Control}",
  );
  expect(pin).toHaveAttribute("aria-pressed", "false");
  await user.hover(pin);
  await screen.findByRole("tooltip", { name: "Pin panel Ctrl+Alt+S" });
  await user.keyboard(shortcut);
  expect(pin).toHaveAttribute("aria-pressed", "true");
  await screen.findByRole("tooltip", { name: "Unpin panel Ctrl+Alt+S" });
  click(await findFastControl("link", "Incident notes"));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + incident.id);
  });
  const retained = await findFastControl("button", pinLabel);
  expect(retained).toHaveAttribute("aria-pressed", "true");
  await user.keyboard(shortcut);
  expect(retained).toHaveAttribute("aria-pressed", "false");
  click(await findFastControl("link", "Release plan"));
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/chats/" + release.id);
  });
});

test("Command-Option-S only pins an expanded panel and respects the shortcuts dialog", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  await openChatWorkspace([release], "/", true);
  const shortcut = { key: "ß", code: "KeyS", metaKey: true, altKey: true };
  expect(fireEvent.keyDown(document, shortcut)).toBeTruthy();
  click(await findFastControl("button", "Toggle right panel"));
  const pin = await findFastControl("button", pinLabel);
  fireEvent.keyDown(document, { ...shortcut, isComposing: true });
  expect(pin).toHaveAttribute("aria-pressed", "false");
  fireEvent.keyDown(document, shortcut);
  fireEvent.keyDown(document, { ...shortcut, repeat: true });
  expect(pin).toHaveAttribute("aria-pressed", "true");
  click(await findFastControl("button", "Toggle right panel"));
  expect(fireEvent.keyDown(document, shortcut)).toBeTruthy();
  click(await findFastControl("button", "Toggle right panel"));
  fireEvent.keyDown(document.body, { key: "?", code: "Slash", shiftKey: true });
  const help = await screen.findByRole("dialog", {
    name: "Keyboard Shortcuts",
  });
  expect(within(help).getByText("Pin / unpin panel")).toBeInTheDocument();
  expect(fireEvent.keyDown(help, shortcut)).toBeTruthy();
});

test("The home guide can be folded and restored while browsing devices in the sidebar", async () => {
  await openChatWorkspace([release], "/", true);
  const toggle = "Toggle right panel";
  click(await findFastControl("button", toggle));
  const guide = await screen.findByRole("heading", {
    name: "Open from the sidebar",
  });
  click(await findFastControl("button", "Device"));
  const search = await screen.findByPlaceholderText("Search devices");
  click(await findFastControl("button", toggle));
  await waitFor(() => {
    expect(guide).not.toBeVisible();
  });
  fireEvent.keyDown(document, panelKey());
  await waitFor(() => {
    expect(guide).toBeVisible();
  });
  expect(search).toBeInTheDocument();
  expect(location.pathname).toBe("/");
});

function mockReportPreview() {
  const report = artifactSummary(crypto.randomUUID(), "file", "report.pdf");
  context.mocks.api(artifactFavoritesContract.resolve, ({ respond }) => {
    return respond(200, { artifactId: report.id, favorited: false });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      fileArtifactDetail(report, {
        fileId: crypto.randomUUID(),
        filename: report.title,
        contentType: "application/pdf",
        url: "https://files.example.test/report.pdf",
      }),
    );
  });
  return report;
}

test("Turning off the panel beta keeps a bookmarked preview but removes the beta controls", async () => {
  const report = mockReportPreview();
  const path =
    "/?pnl_type=artifact&pnl_artifactId=" +
    report.id +
    "&pnl_artifactSource=panel";
  await openChatWorkspace([release], path);
  const preview = await screen.findByTestId("artifact-sidebar");
  expect(preview).toHaveTextContent(report.title);
  expect(
    queryFastControl("button", "Back to all artifacts", preview),
  ).toBeNull();
  expect(queryFastControl("button", "Toggle right panel")).toBeNull();
  await userEvent.setup().keyboard("{Control>}{Alt>}s{/Alt}{/Control}");
  expect(location.pathname + location.search).toBe(path);
  click(await findFastControl("button", "Close artifact", preview));
  await waitFor(() => {
    expect(location.search).toBe("");
  });
});

test("A Skills bookmark keeps the pinned guide and directory when starting a new chat", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    path: "/workflows?pnl_type=start&pnl_pinned=1",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  await screen.findByRole("heading", { name: "Skills" });
  const guide = await screen.findByRole("complementary", {
    name: "Open from the sidebar",
  });
  expect(guide).toBeInTheDocument();
  await startNewChat("/?sb_type=workflows&pnl_type=start&pnl_pinned=1");
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
  await expect(findFastControl("button", pinLabel)).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("Returning home restores the guide after reloading Channels with a retained panel", async () => {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage({
    context,
    path: "/works?pnl_type=start&pnl_pinned=1",
    featureSwitches: { [FeatureSwitchKey.WorkspaceMode]: true },
  });
  await screen.findByRole("heading", { name: "Other channels" });
  await startNewChat("/?pnl_type=start&pnl_pinned=1");
  await expect(
    screen.findByRole("complementary", { name: "Open from the sidebar" }),
  ).resolves.toBeInTheDocument();
});

test("A retained guide leaves the shortcut alone on Channels", async () => {
  await openChatWorkspace([release], "/", true);
  click(await findFastControl("button", "Toggle right panel"));
  await screen.findByRole("heading", { name: "Open from the sidebar" });
  click(await findFastControl("button", pinLabel));
  await openWorkspaceChannels("Chat list user");
  const user = userEvent.setup();
  await user.keyboard("{Control>}{Shift>}b{/Shift}{/Control}");
  expect(location.search).toBe("?pnl_type=start&pnl_pinned=1");
  await startNewChat("/?pnl_type=start&pnl_pinned=1");
  await screen.findByRole("heading", { name: "Open from the sidebar" });
});

test("A guide carried home from a chat opens artifacts from the sidebar without the previous thread filter", async () => {
  const report = mockReportPreview();
  serveArtifactDirectory(context, [report]);
  await openChatWorkspace([release], "/chats/" + release.id, true);
  fireEvent.keyDown(document, panelKey());
  const panel = screen.getByTestId("chat-thread-sidebar-pane");
  await findFastControl("button", "Cloud browser", panel);
  click(await findFastControl("button", pinLabel, panel));
  await startNewChat("/?pnl_type=start&pnl_pinned=1");
  await within(panel).findByRole("heading", { name: "Open from the sidebar" });
  expect(queryFastControl("button", "Cloud browser", panel)).toBeNull();
  click(await findFastControl("button", "Artifact"));
  click(await findFastControl("button", report.title));
  const preview = await screen.findByTestId("artifact-sidebar");
  expect(preview).toHaveTextContent(report.title);
  expect(new URLSearchParams(location.search).has("pnl_threadId")).toBeFalsy();
  window.history.back();
  await within(panel).findByRole("heading", { name: "Open from the sidebar" });
  await findFastControl("button", report.title);
});

test.each([
  ["/projects/" + projectId, false],
  ["/chats/" + incident.id, true],
] as const)(
  "The guide opens Git changes for the local project at %s",
  async (path, hasThread) => {
    mockLocalProject();
    await openChatWorkspace([release, { ...incident, projectId }], path, true);
    fireEvent.keyDown(document, panelKey());
    const panel = screen.getByTestId("chat-thread-sidebar-pane");
    const git = await findFastControl("button", "Git changes", panel);
    expect(queryFastControl("button", "Artifacts", panel) !== null).toBe(
      hasThread,
    );
    expect(queryFastControl("button", "Cloud browser", panel) !== null).toBe(
      hasThread,
    );
    click(git);
    await findFastControl("button", "Launch", panel);
    expect(location.pathname + location.search).toBe(
      `${path}?pnl_type=node&pnl_tool=project&pnl_connectionId=${connectionId}&pnl_projectId=${projectId}&pnl_pinned=1`,
    );
  },
);

test.each(["/", "/projects/" + projectId])(
  "Alt-click opens a side chat alongside the new chat composer on %s",
  async (path) => {
    mockLaunchProject();
    await openChatWorkspace([release, incident], path, true);
    const draft = await findComposerEditor();
    await fill(draft, "Keep this unsent draft");
    click(await findFastControl("button", "Toggle right panel"));
    const panel = screen.getByTestId("chat-thread-sidebar-pane");
    await within(panel).findByRole("heading", {
      name: "Open from the sidebar",
    });
    expect(queryFastControl("button", "Git changes", panel)).toBeNull();
    expect(queryFastControl("button", "Cloud browser", panel)).toBeNull();
    fireEvent.click(await findFastControl("link", "Incident notes"), {
      altKey: true,
    });
    await within(panel).findByText("Incident notes", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    expect(location.pathname + location.search).toBe(path + pinnedChatQuery);
    expect(draft).toBeInTheDocument();
    expect(draft).toHaveTextContent("Keep this unsent draft");
    const link = await findFastControl("link", "Incident notes");
    expect(link).toHaveAttribute("href", "/chats/" + incident.id);
    click(link);
    await waitFor(() => {
      expect(location.pathname + location.search).toBe("/chats/" + incident.id);
    });
  },
);

test.each(["/", "/projects/" + projectId])(
  "With the switch off the shortcut leaves the composer alone on %s",
  async (path) => {
    mockLaunchProject();
    await openChatWorkspace([release], path);
    expect(queryFastControl("button", "Toggle right panel")).toBeNull();
    fireEvent.keyDown(document, panelKey());
    expect(location.search).toBe("");
  },
);

test("A folded device list can be reopened from its own chat action", async () => {
  await openChatWorkspace([release], "/chats/" + release.id);
  const devices = await findFastControl("button", "Remote devices");
  const panel = screen.getByTestId("chat-thread-sidebar-pane");
  click(devices);
  await within(panel).findByRole("heading", { name: "Remote devices" });
  expect(devices).toHaveAttribute("aria-pressed", "true");
  fireEvent.keyDown(document, panelKey());
  await waitFor(() => {
    expect(devices).toHaveAttribute("aria-pressed", "false");
  });
  click(devices);
  await within(panel).findByRole("heading", { name: "Remote devices" });
  expect(devices).toHaveAttribute("aria-pressed", "true");
});

test("an inherited folded URL stays folded across chats until the same panel is explicitly opened", async () => {
  const next = chatListThread(34, "Planning");
  const query = pinnedChatQuery;
  const folded = query + "&pnl_collapsed=1";
  await openChatWorkspace(
    [release, incident, next],
    "/chats/" + release.id + folded,
    true,
  );
  const pane = await screen.findByTestId("chat-thread-sidebar-pane");
  const title = await within(pane).findByText("Incident notes", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(pane).toHaveAttribute("hidden");
  click(await findFastControl("link", "Planning"));
  await waitFor(() => {
    expect(location.pathname + location.search).toBe(
      "/chats/" + next.id + folded,
    );
  });
  expect(pane).toHaveAttribute("hidden");
  fireEvent.click(await findFastControl("link", "Incident notes"), {
    altKey: true,
  });
  await waitFor(() => {
    expect(title).toBeVisible();
  });
  expect(location.search).toBe(query);
});

test("The guide opens artifacts for the current chat after switching chats", async () => {
  mockLocalProject();

  await openChatWorkspace(
    [incident, { ...release, projectId }],
    "/chats/" + release.id,
    true,
  );
  fireEvent.keyDown(document, panelKey());
  const panel = screen.getByTestId("chat-thread-sidebar-pane");
  await within(panel).findByRole("heading", {
    name: "Open in the right panel",
  });
  expect(panel).toHaveTextContent(
    "Hold Alt and click a chat in the sidebar to open it here.",
  );
  await findFastControl("button", "Git changes", panel);
  click(await findFastControl("button", pinLabel, panel));
  click(await findFastControl("link", "Incident notes"));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + incident.id);
    expect(queryFastControl("button", "Git changes", panel)).toBeNull();
  });
  click(await findFastControl("button", "Artifacts", panel));
  await screen.findByTestId("thread-sidebar-artifacts");
  expect(location.search).toBe(
    `?pnl_type=artifacts&pnl_threadId=${incident.id}`,
  );
});

test("Without the toggle Ctrl+Shift+B opens artifacts and a side chat replaces the folded panel", async () => {
  await openChatWorkspace([release, incident], "/chats/" + release.id);
  fireEvent.keyDown(document, panelKey());
  const artifacts = await screen.findByTestId("thread-sidebar-artifacts");
  expect(location.search).toBe(
    `?pnl_type=artifacts&pnl_threadId=${release.id}`,
  );
  fireEvent.keyDown(document, panelKey());
  await waitFor(() => {
    expect(artifacts).not.toBeVisible();
  });
  fireEvent.click(await findFastControl("link", "Incident notes"), {
    altKey: true,
  });
  const title = await screen.findByText("Incident notes", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(title).toBeVisible();
  expect(location.search).toBe(`?pnl_type=chat&pnl_threadId=${incident.id}`);
  const side = title.closest("header")!;
  await findFastControl("button", "More actions", side);
  await findFastControl("button", "Close", side);
  expect(queryFastControl("button", "Toggle right panel")).toBeNull();
});

test.each([
  { result: "closes the side chat by default", workspaceMode: false },
  {
    result: "keeps the side chat when the beta is enabled",
    workspaceMode: true,
  },
])("switching the main chat $result", async ({ workspaceMode }) => {
  const next = chatListThread(34, "Planning");
  const query = pinnedChatQuery;
  await openChatWorkspace(
    [release, incident, next],
    "/chats/" + release.id + query,
    workspaceMode,
  );
  const title = { selector: '[data-testid="chat-thread-header-title"]' };
  await screen.findByText("Incident notes", title);
  const link = await findFastControl("link", "Planning");
  const target = "/chats/" + next.id + (workspaceMode ? query : "");
  expect(link).toHaveAttribute("href", target);
  click(link);
  await screen.findByText("Planning", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(location.pathname + location.search).toBe(target);
  expect(screen.queryAllByText("Incident notes", title)).toHaveLength(
    workspaceMode ? 1 : 0,
  );
});

test("opening an artifact replaces a pinned side chat and switching chats clears the preview", async () => {
  const report = mockReportPreview();
  serveArtifactDirectory(context, [report], release.id);
  await openChatWorkspace([release, incident], "/chats/" + release.id, true);
  fireEvent.click(await findFastControl("link", "Incident notes"), {
    altKey: true,
  });
  const pin = await findFastControl("button", pinLabel);
  expect(pin).toHaveAttribute("aria-pressed", "true");
  await openResourceArtifact(report.title);
  const preview = await screen.findByTestId("artifact-sidebar");
  await expect(
    findFastControl("button", pinLabel, preview),
  ).resolves.toHaveAttribute("aria-pressed", "false");
  click(await findFastControl("link", "Incident notes"));
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/chats/" + incident.id);
    expect(preview).not.toBeInTheDocument();
  });
  click(await findFastControl("link", "Release plan"));
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/chats/" + release.id);
  });
});

test("switching chats preserves the selected slide in a pinned presentation", async () => {
  const deck = attachment("release.html", "text/html");
  serveReference(context, deck);
  mockMessageArtifactDetails(context, () => {
    return [
      artifactFile(deck.filename, {
        id: deck.id,
        url: deck.path,
        contentType: deck.contentType,
        artifactKind: "presentation-html",
      }),
    ];
  });
  const query = new URLSearchParams({
    pnl_type: "attachment",
    pnl_threadId: release.id,
    pnl_attachmentId: deck.path.replace("/artifacts/", "ref:"),
  });
  await openChatWorkspace(
    [release, incident],
    `/chats/${release.id}?${query}`,
    true,
  );
  const presentation = await screen.findByTestId(
    "presentation-artifact-viewport",
  );
  const frame = await within(presentation).findByTestId<HTMLIFrameElement>(
    "artifact-sidebar-body-html",
  );
  expect(frame).toHaveAttribute("src", deck.url);
  // Remote iframe loading is disabled in page tests. Model the deck's own controls.
  frame.srcdoc = `<label><input type="radio" name="slide" checked>Slide 1</label>
    <label><input type="radio" name="slide">Slide 2</label>`;
  click(within(frame.contentDocument!.body).getByLabelText("Slide 2"));

  const panel = screen.getByTestId("chat-thread-sidebar-pane");
  const pin = await findFastControl("button", pinLabel, panel);
  expect(pin).toHaveAttribute("aria-pressed", "false");
  const entries = window.history.length;
  click(pin);
  expect(pin).toHaveAttribute("aria-pressed", "true");
  expect(window.history).toHaveLength(entries);
  click(await findFastControl("button", "Toggle right panel", panel));
  await waitFor(() => {
    expect(presentation).not.toBeVisible();
  });
  click(await findFastControl("button", "Toggle right panel"));
  await waitFor(() => {
    expect(frame).toBeVisible();
  });
  expect(
    within(frame.contentDocument!.body).getByLabelText("Slide 2"),
  ).toBeChecked();

  for (const title of ["Incident notes", "Release plan"]) {
    click(await findFastControl("link", title));
    await screen.findByText(title, {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    const preview = screen.getByTestId<HTMLIFrameElement>(
      "artifact-sidebar-body-html",
    );
    expect(preview).toHaveAttribute("src", deck.url);
    expect(
      within(preview.contentDocument!.body).getByLabelText("Slide 2"),
    ).toBeChecked();
  }
});

test("leaving chat and returning from Workflows clears the panel by default", async () => {
  const path = "/chats/" + release.id;
  await openChatWorkspace(
    [release, incident],
    path + "?pnl_type=chat&pnl_threadId=" + incident.id,
  );
  await screen.findByText("Incident notes", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await goToWorkflows();
  expect(location.search).toBe("");
  expect(railLink("Okou")).toHaveAttribute("href", path);
  click(railLink("Okou"));
  await screen.findByText("Release plan", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(location.pathname + location.search).toBe(path);
});

test.each([true, false])(
  "Returning from Channels remembers a side chat toggled in place from open=%s",
  async (open) => {
    const path = "/chats/" + release.id;
    const split = path + pinnedChatQuery;
    await openChatWorkspace([release, incident], open ? split : path, true);
    const primary = await screen.findByText("Release plan", {
      selector: '[data-testid="chat-thread-header-title"]',
    });
    fireEvent.click(await findFastControl("link", "Incident notes"), {
      altKey: true,
    });
    const expected = open ? path : split;
    await waitFor(() => {
      expect(location.pathname + location.search).toBe(expected);
    });
    expect(primary).toBeInTheDocument();
    await openWorkspaceChannels("Chat list user");
    click(await findFastControl("link", "Release plan"));
    await waitFor(() => {
      expect(location.pathname + location.search).toBe(expected);
    });
  },
);

test("Unpinning in Channels also clears the pin when returning to chat", async () => {
  const path = "/chats/" + release.id;
  await openChatWorkspace([release, incident], path + pinnedChatQuery, true);
  await openWorkspaceChannels("Chat list user");
  const pin = await findFastControl("button", pinLabel);
  expect(pin).toHaveAttribute("aria-pressed", "true");
  click(pin);
  click(await findFastControl("link", "Release plan"));
  await screen.findByText("Release plan", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  expect(location.pathname + location.search).toBe(path);
});

test("Workspace navigation keeps the pinned side chat on the last thread and at home", async () => {
  const expectedReturn = `/chats/${release.id}${pinnedChatQuery}`;
  const home = `/${pinnedChatQuery}`;
  await openChatWorkspace(
    [release, incident],
    `${expectedReturn}#event-00000000-0000-4000-8000-000000000001`,
    true,
  );

  await openWorkspaceChannels("Chat list user");
  click(await findFastControl("link", "Release plan"));
  await expect(
    screen.findByText("Release plan", {
      selector: '[data-testid="chat-thread-header-title"]',
    }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname + location.search + location.hash).toBe(
    expectedReturn,
  );
  await startNewChat(home);
  await openWorkspaceChannels("Chat list user");
  await startNewChat(home);
  await expect(
    screen.findByText("Incident notes", {
      selector: '[data-testid="chat-thread-header-title"]',
    }),
  ).resolves.toBeInTheDocument();
});

test("Cmd+Shift+O closes the side chat when going home by default", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  await openChatWorkspace(
    [release, incident],
    `/chats/${release.id}${sideChatQuery}`,
  );
  const title = { selector: '[data-testid="chat-thread-header-title"]' };
  await screen.findByText("Incident notes", title);
  fireEvent.keyDown(document, newChatKey());
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/");
    expect(screen.queryByText("Incident notes", title)).toBeNull();
  });
});

test("Cmd+Shift+O from Channels starts a new chat without losing the side chat or the list filter", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  const splitChat = `/chats/${release.id}${pinnedChatQuery}`;
  await openChatWorkspace([release, incident, archived], splitChat, true);
  click(await findFastControl("button", "Open chat list menu"));
  click(await menuChoice("All"));
  await waitFor(() => {
    expect(sidebarThreadTitles()).toContain("Archived context");
  });

  await openWorkspaceChannels("Chat list user");
  const shortcut = newChatKey();
  fireEvent.keyDown(document, { ...shortcut, repeat: true });
  expect(location.pathname).toBe("/works");
  fireEvent.keyDown(document, shortcut);
  await waitFor(() => {
    expect(location.pathname + location.search).toBe(`/${pinnedChatQuery}`);
    expect(sidebarThreadTitles()).toContain("Archived context");
    expect(
      screen.getByText("Incident notes", {
        selector: '[data-testid="chat-thread-header-title"]',
      }),
    ).toBeInTheDocument();
  });
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
});

test("Starting a new chat from Channels keeps the project queue pinned", async () => {
  const projectPath = `/projects/${projectId}`;
  const queue = "?pnl_type=queue&pnl_pinned=1";
  mockLaunchProject();
  await openChatWorkspace([release], projectPath + queue, true);
  await openWorkspaceChannels("Chat list user");
  await startNewChat("/" + queue);
  await expect(findFastControl("button", pinLabel)).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
});

test("Returning to a chat page from a non-chat tab preserves the chat list filter until clicking Okou inside chat", async () => {
  const threadPath = `/chats/${release.id}`;
  await openChatWorkspace([release, archived], threadPath);

  click(await findFastControl("button", "Open chat list menu"));
  click(await menuChoice("All"));
  await waitFor(() => {
    expect(sidebarThreadTitles()).toStrictEqual([
      "Release plan",
      "Archived context",
    ]);
  });
  await screen.findByText("All", { exact: true });

  await goToWorkflows();
  click(railLink("Okou"));

  await waitFor(() => {
    expect(window.location.pathname).toBe(threadPath);
  });
  await waitFor(() => {
    expect(sidebarThreadTitles()).toStrictEqual([
      "Release plan",
      "Archived context",
    ]);
  });
  expect(
    within(screen.getByTestId("chat-list-column")).getByText("All", {
      exact: true,
    }),
  ).toBeInTheDocument();

  click(railLink("Okou"));
  await waitFor(() => {
    expect(window.location.pathname).toBe("/");
  });
  await waitFor(() => {
    expect(sidebarThreadTitles()).toStrictEqual(["Release plan"]);
  });
  expect(
    within(screen.getByTestId("chat-list-column")).queryByText("All", {
      exact: true,
    }),
  ).toBeNull();
});

test("For You is active under the Okou rail and restored when returning from a non-chat tab", async () => {
  await openChatWorkspace([release], "/for-you");

  expect(railLink("Okou")).toHaveAttribute("aria-current", "page");
  expect(railLink("Okou")).toHaveAttribute("href", "/");

  await goToWorkflows();
  expect(railLink("Okou")).toHaveAttribute("href", "/for-you");

  click(railLink("Okou"));
  await waitFor(() => {
    expect(window.location.pathname).toBe("/for-you");
  });
  expect(railLink("Okou")).toHaveAttribute("aria-current", "page");

  click(railLink("Okou"));
  await waitFor(() => {
    expect(window.location.pathname).toBe("/");
  });
});
