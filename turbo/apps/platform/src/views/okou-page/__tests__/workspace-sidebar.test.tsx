import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { mockAccountDirectory } from "../../../mocks/handlers/connector-sync-fixtures.ts";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import { openDB } from "idb";
import { project } from "./project-editor-fixtures.ts";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import {
  mockConnectorDirectory,
  mockGatedConnectorSync,
} from "./connector-directory-fixture.ts";
import {
  permissionRow,
  policyButton,
} from "../../team-page/__tests__/permission-editor-test-helpers.ts";
import {
  salesWorkflow,
  serveWorkflows,
} from "../../workflows-page/__tests__/workflow-boundary.ts";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { browserAuthMethod } from "./chat-capability-connector-test-helpers.ts";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorPermissionsContract } from "@okouai/api-contracts/contracts/connector-permissions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import {
  computerUseHostsContract,
  computerUseHostSchema,
} from "@okouai/api-contracts/contracts/computer-use";
import {
  remoteDevicesContract,
  type RemoteDeviceWireItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import {
  act,
  cleanup,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { formatLocalDateTime } from "../../../i18n/format.ts";
import { mockNow, now } from "../../../lib/time.ts";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { permissionMetadataFixture } from "../../team-page/__tests__/team-page-test-helpers.ts";
import { memberPolicies } from "../../team-page/__tests__/member-policy-fixture.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import {
  artifact,
  acrossPages,
} from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import { fileArtifactDetail } from "./chat-navigation-artifact-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { fillComposer } from "./chat-test-helpers.ts";
import { workflowOptions } from "./workflow-composer-boundary.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import {
  createRemoteDeviceApprovalHelpers,
  deviceId as offlineDeviceId,
} from "./remote-device-approval-test-helpers.ts";
import { desktop, macComputer } from "./desktop-chat-test-helpers.ts";
import {
  chatListThread,
  chatListEvent,
  installChatListStream,
} from "./chat-list-test-helpers.ts";
import { mockSidebarThreadStory } from "./sidebar-test-helpers.tsx";
import sidebarStyles from "./project-row-fixture.css?inline";
import fullscreenStyles from "./terminal-stream-fixture.css?inline";
import {
  customConnector,
  customConnectorAccount,
  chooseConnectorAuthentication,
  mockSavedConnectorAccounts,
  mockOAuthCompletions,
  mockCustomConnectorStory,
  mockPublicConnectorStatus,
  publicStatusItem,
} from "./connector-page-test-helpers.ts";

const context = testContext();
const first = chatListThread(1, "Launch checklist");
const next = chatListThread(2, "Release notes");
const other = chatListThread(3, "Pending review");
const threadPath = "/chats/" + first.id;
const connectionId = "de000000-1111-4444-8000-000000000001";
const spareId = "de000000-1111-4444-8000-000000000004";
const deviceId = "de000000-1111-4444-8000-000000000002";
const shareId = "c0000000-0000-4000-a000-000000000001";
const share = artifact({
  id: "a0000000-0000-4000-a000-000000000004",
  kind: "shared-thread",
  title: "Review summary",
  sharedThreadId: shareId,
});
const documentId = "a0000000-0000-4000-a000-000000000003";

function workspacePage(
  path: string,
  enabled = true,
  extraDevices: RemoteDeviceWireItem[] = [],
) {
  context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  const threads = [first, next, other];
  const { pageOptions } = installContinuityWorkspace(context, {
    caseId: 921,
    threads,
  });
  mockSidebarThreadStory(context, threads);
  const git = publicStatusItem({
    connectorSlug: "github",
    label: "GitHub",
    description: "Code and pull requests",
  });
  const notion = publicStatusItem({
    connectorSlug: "notion",
    label: "Notion",
    authMethods: [browserAuthMethod()],
    singleAuthCodeAuthMethodId: "oauth",
    category: "productivity",
  });
  mockPublicConnectorStatus(context, [git, notion], {
    productivity: 1,
    "data-automation-infrastructure": 1,
  });
  const personal = [connectionId, deviceId].map((id, index) => {
    return connectorAccountFixture(
      { kind: "builtin", connectorSlug: git.slug },
      {
        id,
        isDefault: index === 0,
        externalUsername: index === 0 ? "alex-dev" : "alex-work",
      },
    );
  });
  mockAccountDirectory(context, () => {
    return personal;
  });
  context.mocks.api(connectedConnectorsContract.list, ({ respond }) => {
    return respond(200, {
      builtinConnectors: [
        {
          slug: git.slug,
          label: git.label,
          icon: git.icon,
          hasPermissions: false,
        },
      ],
      customConnectors: [],
    });
  });
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [
        {
          target: { kind: "builtin", connectorSlug: git.slug },
          label: git.label,
          icon: git.icon,
          hasPermissions: false,
          accounts: [connectionId, deviceId].map((id, index) => {
            return {
              connectionId: id,
              authMethod: "oauth",
              externalEmail: null,
              externalId: null,
              externalUsername: index === 0 ? "alex-dev" : "alex-work",
              displayName: null,
              enabled: true,
            };
          }),
        },
      ]);
    },
  );
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [customConnector()] });
  });
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          sharing: { scope: "private" },
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: deviceId,
              kind: "desktop",
              displayName: "Office",
              lastSeenAt: null,
            },
          ],
        },
        {
          id: spareId,
          displayName: "Spare Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
        ...extraDevices,
      ],
    };
  });
  serveWorkspaceArtifacts();
  return {
    context,
    ...pageOptions,
    path,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: enabled,
    },
  };
}

function serveWorkspaceArtifacts(preview?: Promise<void>) {
  const doc = artifact({
    id: documentId,
    title: "Release.txt",
    createdAt: "2026-01-02T00:00:00Z",
    updatedAt: "2026-01-02T00:00:00Z",
  });
  serveArtifactDirectory(context, [doc, share]);
  const url = "https://files.example.test/release.txt";
  context.mocks.api(
    artifactCatalogContract.get,
    async ({ respond, params }) => {
      if (params.artifactId === share.id) {
        return respond(200, {
          ...share,
          kind: "shared-thread",
          sharedThreadId: shareId,
          sharedThread: { id: shareId },
        });
      }
      if (preview) {
        await preview;
      }
      return respond(
        200,
        fileArtifactDetail(doc, {
          filename: "Release.txt",
          contentType: "text/plain",
          fileId: "a0000000-0000-4000-a000-000000000012",
          url,
        }),
      );
    },
  );
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Ship the build");
  });
}

async function openWorkspace(path: string, enabled = true) {
  await setupPage(workspacePage(path, enabled));
}

function button(name: string) {
  return findFastControl("button", name);
}
function query() {
  return new URLSearchParams(location.search);
}
function panel() {
  return screen.getByTestId("chat-thread-sidebar-pane");
}

test("The original rail and chat list stay in place when the sidebar beta is disabled", async () => {
  desktop();
  await openWorkspace(
    threadPath +
      "?sb_type=devices&pnl_type=sharedThread&pnl_artifactId=" +
      share.id,
    false,
  );
  await expect(
    screen.findByTestId("labeled-nav-rail"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByTestId("chat-list-column")).toBeInTheDocument();
  expect(screen.queryByPlaceholderText("Search devices")).toBeNull();
  expect(queryFastControl("button", "More creation options")).toBeNull();
  await expect(button("Create Project")).resolves.toBeInTheDocument();
  expect(within(panel()).queryByText("Review summary")).toBeNull();
  const editor = await findComposerEditor();
  expect(fireEvent.keyDown(editor, { key: "3", ctrlKey: true })).toBeTruthy();
  expect(
    fireEvent.keyDown(editor, { key: "}", shiftKey: true, ctrlKey: true }),
  ).toBeTruthy();
  expect(fireEvent.keyDown(editor, { key: "k", ctrlKey: true })).toBeTruthy();
  fireEvent.keyDown(editor, { key: "F", ctrlKey: true, shiftKey: true });
  await expect(
    screen.findByRole("dialog", { name: "Search workspace..." }),
  ).resolves.toBeInTheDocument();
});

test("New chat keeps the open panel and the current sidebar in the link and on click", async () => {
  const query = "?sb_type=chats&pnl_type=node&pnl_deviceId=" + spareId;
  await openWorkspace(threadPath + query + "&view=all#notes");
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  const link = await findFastControl("link", /^New chat/);
  expect(link).toHaveAttribute("href", "/" + query);
  click(link);
  await waitFor(() => {
    expect(location.pathname + location.search + location.hash).toBe(
      "/" + query,
    );
  });
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
  expect(
    within(panel()).getByRole("heading", { name: "Spare Mac" }),
  ).toBeInTheDocument();
});

test("Sending the first message keeps the open panel beside the new chat", async () => {
  const query = "?sb_type=chats&pnl_type=node&pnl_deviceId=" + spareId;
  await openWorkspace("/" + query);
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  await fillComposer(await findComposerEditor(), "Plan the launch");
  click(await findFastControl("button", "Send"));
  await waitFor(() => {
    expect(location.pathname).toMatch(/^\/chats\/.+/);
  });
  expect(location.search).toBe(query);
  await screen.findByText("Plan the launch");
  expect(
    within(panel()).getByRole("heading", { name: "Spare Mac" }),
  ).toBeInTheDocument();
});

test.each(["web", "Mac"])(
  "The %s sidebar toggle keeps keyboard focus through collapse and reopen",
  async (platform) => {
    if (platform === "Mac") {
      desktop();
    }
    await openWorkspace(threadPath);
    const user = userEvent.setup();
    const toggle = await button("Hide sidebar");
    toggle.focus();
    await user.keyboard("{Enter}");
    await expect(button("Show sidebar")).resolves.toHaveFocus();
    await user.keyboard("{Enter}");
    await expect(button("Hide sidebar")).resolves.toHaveFocus();
    await expect(button("Search chats")).resolves.toBeInTheDocument();
  },
);

test("The Mac creation menu shows both native shortcuts and opens the project editor", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  desktop();
  await openWorkspace(threadPath);
  const sidebar = await screen.findByTestId("chat-list-column");
  expect(within(sidebar).queryByText("New chat")).toBeNull();
  expect(queryFastControl("button", "Create Project", sidebar)).toBeNull();
  click(await button("More creation options"));
  const menu = await screen.findByRole("menu");
  await expect(
    findFastControl("menuitem", /^New chat/, menu),
  ).resolves.toHaveTextContent("⌘N");
  const project = await findFastControl("menuitem", /^New project/, menu);
  expect(project).toHaveTextContent("⌘⇧N");
  click(project);
  await expect(
    screen.findByRole("dialog", { name: "Create Project" }),
  ).resolves.toBeInTheDocument();
});

test("The new chat button and creation menu follow remapped and cleared Mac shortcuts", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  desktop();
  const page = workspacePage(threadPath);
  context.mocks.data.userPreferences({
    locale: "en-US",
    timezone: "UTC",
    shortcuts: { mac: { newChat: "mod+j", newProject: null } },
  });
  await setupPage({
    ...page,
    featureSwitches: {
      ...page.featureSwitches,
      [FeatureSwitchKey.CustomShortcuts]: true,
    },
  });
  const link = await findFastControl("link", "New chat");
  await waitFor(() => {
    expect(link).toHaveAttribute("aria-keyshortcuts", "Meta+J Control+J");
  });
  click(await button("More creation options"));
  const menu = await screen.findByRole("menu");
  await expect(
    findFastControl("menuitem", /^New chat/, menu),
  ).resolves.toHaveTextContent("⌘J");
  await expect(
    findFastControl("menuitem", "New project", menu),
  ).resolves.not.toHaveAttribute("aria-keyshortcuts");
});

test("New chat from the browser menu preserves directory search and only advertises available shortcuts", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  const search = "?sb_type=devices&sb_search=Spare";
  await openWorkspace(threadPath + search);
  click(await button("More creation options"));
  const menu = await screen.findByRole("menu");
  const chat = await findFastControl("menuitem", /^New chat/, menu);
  expect(chat).toHaveTextContent("⌘⇧O");
  await expect(
    findFastControl("menuitem", "New project", menu),
  ).resolves.not.toHaveAttribute("aria-keyshortcuts");
  click(chat);
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/" + search);
  });
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
});

test("A collapsed sidebar still offers device setup without leaving the conversation", async () => {
  await openWorkspace(threadPath);
  click(await button("Hide sidebar"));
  await button("Show sidebar");
  click(await button("More creation options"));
  click(await findFastControl("menuitem", "New device"));
  await expect(
    screen.findByRole("dialog", { name: "Connect device" }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(threadPath);
});

test("New connector opens the catalog without using a device search as a connector name", async () => {
  const search = "?sb_type=devices&sb_search=Spare";
  await openWorkspace(threadPath + search);
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("More creation options"));
  click(await findFastControl("menuitem", "New connector"));
  const picker = await screen.findByRole("dialog", { name: "Add connector" });
  expect(within(picker).getByRole("searchbox")).toHaveValue("");
  await expect(
    findFastControl("button", "New custom connector", picker),
  ).resolves.toBeEnabled();
  expect(location.pathname + location.search).toBe(threadPath + search);
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

test("Command-Shift-O from Skills starts a fresh chat with the current directory and panel", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  await openWorkspace("/?sb_type=workflows");
  click(await findFastControl("link", "Open Sales Research"));
  await within(panel()).findByRole("heading", { name: "Sales Research" });
  expect(location.pathname).toBe("/");
  expect(query().get("pnl_workflowId")).toBe(workflow.id);
  click(await button("Device"));
  await fill(await screen.findByPlaceholderText("Search devices"), "Spare");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  const directoryAndPanel = location.search;
  fireEvent.keyDown(document, {
    key: "O",
    code: "KeyO",
    metaKey: true,
    shiftKey: true,
  });
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/" + directoryAndPanel);
  });
  await expect(findComposerEditor()).resolves.toBeInTheDocument();
  expect(screen.getByPlaceholderText("Search devices")).toHaveValue("Spare");
  expect(
    within(panel()).getByRole("heading", { name: "Spare Mac" }),
  ).toBeInTheDocument();
});

test("Opening a skill and selecting a file preserves the conversation and sidebar search", async () => {
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  const search = "?sb_type=workflows&sb_search=sales";
  await openWorkspace(threadPath + search);
  await fill(await findComposerEditor(), "Prepare the brief");
  click(await findFastControl("link", "Open Sales Research"));
  await within(panel()).findByRole("heading", { name: "Sales Research" });
  expect(location.pathname).toBe(threadPath);
  click(await findFastControl("tab", "Instructions", panel()));
  const user = userEvent.setup({ delay: null });
  await user.click(await within(panel()).findByLabelText("Workflow files"));
  await user.click(await screen.findByText("notes.md"));
  await within(panel()).findByText("Keep notes");
  expect(location.pathname).toBe(threadPath);
  expect(query().get("pnl_file")).toBe("notes.md");
  expect(query().get("sb_search")).toBe("sales");
  window.history.back();
  await waitFor(() => {
    expect(location.pathname + location.search).toBe(threadPath + search);
  });
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Prepare the brief",
  );
});

test("A missing skill can be collapsed without losing the conversation", async () => {
  serveWorkflows(context, () => {
    return [];
  });
  await openWorkspace(
    threadPath + "?pnl_type=skill&pnl_workflowId=" + crypto.randomUUID(),
  );
  await within(panel()).findByText("Workflow not found.");
  await fill(await findComposerEditor(), "Continue the conversation");
  click(await button("Toggle right panel"));
  expect(query().get("pnl_collapsed")).toBe("1");
  expect(location.pathname).toBe(threadPath);
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Continue the conversation",
  );
});

test("A skill tab restores its own section after inspecting a different skill", async () => {
  const sales = salesWorkflow(context);
  const notes = salesWorkflow(context, {
    id: crypto.randomUUID(),
    name: "project-notes",
    displayName: "Project notes",
  });
  serveWorkflows(context, () => {
    return [sales, notes];
  });
  await openWorkspace(threadPath + "?sb_type=workflows");
  click(await findFastControl("link", "Open Sales Research"));
  click(await findFastControl("tab", "Settings", panel()));
  await within(panel()).findByLabelText("Name");
  click(await findFastControl("link", "Open Project notes"));
  await within(panel()).findByRole("heading", { name: "Project notes" });
  click(await findFastControl("tab", "Sales Research", panel()));
  await expect(within(panel()).findByLabelText("Name")).resolves.toHaveValue(
    "Sales Research",
  );
  expect(location.pathname).toBe(threadPath);
});

test("A saved skill file opens in the panel and can switch sections in place", async () => {
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  await openWorkspace("/skills/" + workflow.id + "/instructions?file=notes.md");
  await within(panel()).findByText("Keep notes");
  expect(location.pathname).toBe("/");
  click(await findFastControl("tab", "Settings", panel()));
  await within(panel()).findByLabelText("Name");
  expect(query().get("pnl_tab")).toBe("info");
  expect(location.pathname).toBe("/");
});

test("The sidebar owns the directories while the guide follows the current chat", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  await openWorkspace("/");
  click(await button("Toggle right panel"));
  const guide = await screen.findByRole("complementary", {
    name: "Open from the sidebar",
  });
  expect(guide).toHaveTextContent(
    "Click a device or artifact to view it here.",
  );
  expect(guide).toHaveTextContent("For chats, hold ⌥ while you click.");
  expect(queryFastControl("button", "All artifacts", guide)).toBeNull();
  expect(queryFastControl("button", "Remote devices", guide)).toBeNull();
  await button("Device");
  await button("Artifact");

  click(await findFastControl("link", "Launch checklist"));
  await findFastControl("button", "Cloud browser", panel());
  expect(panel()).not.toHaveTextContent("Open from the sidebar");
  expect(queryFastControl("button", "Remote devices")).toBeNull();
  click(await findFastControl("button", "Artifacts", panel()));
  await screen.findByTestId("thread-sidebar-artifacts");
  expect(query().get("pnl_threadId")).toBe(first.id);
});

test("Connector search stays usable while the directory loads and filters the arriving rows", async () => {
  const page = workspacePage(threadPath);
  const pending = context.mocks.deferred<void>();
  context.mocks.api(customConnectorsContract.list, async ({ respond }) => {
    await pending.promise;
    return respond(200, { connectors: [customConnector()] });
  });
  await setupPage(page);
  click(await button("Connector"));
  const loading = await screen.findByRole("status", {
    name: "Loading connectors…",
  });
  await fill(screen.getByPlaceholderText("Search connectors"), "acme");
  pending.resolve();
  await expect(button("Acme Search")).resolves.toBeEnabled();
  expect(loading).not.toBeInTheDocument();
  expect(queryFastControl("button", "GitHub")).toBeNull();
});

test("Switching directories preserves the draft editor, project actions and side chat without new history entries", async () => {
  await openWorkspace(
    threadPath + "?pnl_type=chat&pnl_threadId=" + other.id + "#review",
  );
  expect(screen.queryByTestId("labeled-nav-rail")).toBeNull();
  await fill(await findComposerEditor(), "Review the release draft");
  await within(panel()).findByText("Pending review", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await expect(button("Open chat list menu")).resolves.toBeInTheDocument();
  await expect(button("More creation options")).resolves.toBeInTheDocument();
  click(await button("Connector"));
  const search = await screen.findByPlaceholderText("Search connectors");
  await fill(search, "git");
  expect(query().get("sb_search")).toBe("git");
  await button("GitHub");
  click(await button("Device"));
  await button("Build Mac");
  expect(query().get("sb_type")).toBe("devices");
  expect(query().get("pnl_threadId")).toBe(other.id);
  expect(location.hash).toBe("#review");
  expect(location.pathname).toBe(threadPath);
  expect(
    within(panel()).getByText("Pending review", {
      selector: '[data-testid="chat-thread-header-title"]',
    }),
  ).toBeInTheDocument();
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
  click(await button("Connector"));
  await expect(
    screen.findByPlaceholderText("Search connectors"),
  ).resolves.toHaveValue("");
  expect(query().has("sb_search")).toBeFalsy();
  click(await button("Okou"));
  expect(query().has("sb_type")).toBeFalsy();
  await expect(button("Open chat list menu")).resolves.toBeInTheDocument();
});

test("Command K opens workspace search from a draft and leaves Command Shift F to the browser", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  await openWorkspace(threadPath);
  const editor = await findComposerEditor();
  editor.focus();
  expect(
    fireEvent.keyDown(editor, { key: "F", metaKey: true, shiftKey: true }),
  ).toBeTruthy();
  fireEvent.keyDown(editor, { key: "k", metaKey: true });
  const dialog = await screen.findByRole("dialog", {
    name: "Search workspace...",
  });
  await waitFor(() => {
    expect(within(dialog).getByRole("combobox")).toHaveFocus();
  });
});

test("The sidebar and keyboard help advertise the same workspace search shortcut", async () => {
  await openWorkspace(threadPath);
  const search = await button("Search chats");
  expect(search).toHaveTextContent(/Ctrl\s*k/i);
  expect(search).toHaveAttribute("aria-keyshortcuts", "Meta+K Control+K");
  fireEvent.keyDown(document.body, { key: "?", shiftKey: true });
  const help = await screen.findByRole("dialog", {
    name: "Keyboard Shortcuts",
  });
  expect(
    within(help).getByText("Search workspace").parentElement,
  ).toHaveTextContent(/Ctrl\s*k/i);
  expect(
    within(help).getByText("Select next sidebar item"),
  ).toBeInTheDocument();
  expect(
    within(help).getByText("Select previous sidebar item"),
  ).toBeInTheDocument();
  expect(
    fireEvent.keyDown(help, { key: "ArrowUp", ctrlKey: true, shiftKey: true }),
  ).toBeTruthy();
  expect(location.pathname).toBe(threadPath);
  expect(within(help).queryByText("Next thread")).toBeNull();
});

test.each([
  ["Macintosh; Intel Mac OS X", "Meta", "⌘2"],
  ["Windows NT 10.0; Win64; x64", "Control", "Ctrl+2"],
  ["X11; Linux x86_64", "Control", "Ctrl+2"],
])(
  "Electron switches sidebar sections by position on %s",
  async (os, modifier, hint) => {
    context.mocks.browser.userAgent(`Mozilla/5.0 (${os}) Electron/45.0`);
    desktop();
    await openWorkspace(threadPath);
    const user = userEvent.setup({ delay: null });
    const device = await button("Device");
    expect(device).toHaveAttribute("aria-keyshortcuts", `${modifier}+2 Alt+2`);
    await user.hover(device);
    await screen.findByRole("tooltip", { name: "Device " + hint });
    const editor = await findComposerEditor();
    await fill(editor, "Unsent draft");
    await user.click(editor);
    await user.keyboard(`{${modifier}>}2{/${modifier}}`);
    await button("Build Mac");
    await user.click(screen.getByPlaceholderText("Search devices"));
    await user.keyboard(`{${modifier}>}3{/${modifier}}`);
    await button("GitHub");
    await user.keyboard(`{${modifier}>}4{/${modifier}}`);
    await button("Release.txt");
    await user.keyboard(`{${modifier}>}1{/${modifier}}`);
    await button("Search chats");
    expect(location.pathname).toBe(threadPath);
    await expect(findComposerEditor()).resolves.toHaveTextContent(
      "Unsent draft",
    );
  },
);

test("The standalone PWA keeps Ctrl+2 for the second chat", async () => {
  const page = workspacePage(threadPath);
  context.mocks.browser.matchMedia((query) => {
    return (
      query.includes("min-width") || query === "(display-mode: standalone)"
    );
  });
  await setupPage(page);
  await findFastControl("link", "Release notes");
  fireEvent.keyDown(document, { key: "2", ctrlKey: true });
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + next.id);
  });
  await button("Search chats");
});

test("Section shortcuts and arrow keys retain keyboard navigation", async () => {
  await openWorkspace(threadPath);
  const sheet = document.createElement("style");
  sheet.textContent = sidebarStyles;
  document.head.append(sheet);
  context.signal.addEventListener(
    "abort",
    () => {
      sheet.remove();
    },
    { once: true },
  );
  const chats = await button("Okou");
  expect(within(chats).getByText("Okou")).toBeVisible();
  chats.focus();
  expect(fireEvent.keyDown(chats, { key: "2", ctrlKey: true })).toBeTruthy();
  fireEvent.keyDown(chats, { key: "ArrowRight", altKey: true });
  expect(chats).toHaveAttribute("aria-pressed", "true");
  fireEvent.keyDown(chats, { key: "ArrowRight" });
  const devices = await button("Device");
  expect(devices).toHaveFocus();
  fireEvent.keyDown(devices, { key: "End" });
  const artifact = await button("Artifact");
  expect(artifact).toHaveFocus();
  fireEvent.keyDown(artifact, { key: "ArrowRight" });
  expect(chats).toHaveFocus();
  fireEvent.keyDown(chats, { key: "ArrowRight" });
  expect(devices).toHaveFocus();
  expect(within(devices).getByText("Device")).toBeVisible();
  expect(within(chats).getByText("Okou")).not.toBeVisible();
  await button("Build Mac");
  fireEvent.keyDown(devices, { key: "ArrowRight" });
  await expect(button("Connector")).resolves.toHaveFocus();
  await button("GitHub");
  fireEvent.keyDown(document, { key: "™", code: "Digit2", altKey: true });
  await expect(button("Build Mac")).resolves.toBeInTheDocument();
  fireEvent.keyDown(document, { key: "k", ctrlKey: true });
  const agentSearch = screen.getByPlaceholderText("Search sessions");
  await waitFor(() => {
    expect(agentSearch).toHaveFocus();
  });
  fireEvent.keyDown(document, { key: "k", ctrlKey: true });
  const search = screen.getByPlaceholderText("Search devices");
  await waitFor(() => {
    expect(search).toHaveFocus();
  });
});

const previousRow = "{Control>}{Shift>}{ArrowUp}{/Shift}{/Control}";
const nextRow = "{Control>}{Shift>}{ArrowDown}{/Shift}{/Control}";

test("Command Shift arrows select filtered devices immediately without taking search focus", async () => {
  context.mocks.browser.userAgent(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X) Electron/45.0",
  );
  desktop();
  await setupPage(
    workspacePage(threadPath + "?sb_type=devices", true, [
      pairedDevice("Build server", crypto.randomUUID()),
    ]),
  );
  const user = userEvent.setup({ delay: null });
  const search = await screen.findByPlaceholderText("Search devices");
  await user.type(search, "Mac");
  await button("Build Mac");
  await button("Spare Mac");
  await user.keyboard("{ArrowDown}");
  expect(query().has("pnl_type")).toBeFalsy();
  await user.keyboard("{Meta>}{Shift>}{ArrowDown}{/Shift}{/Meta}");
  await waitFor(() => {
    expect(query().get("pnl_deviceId")).toBe(deviceId);
  });
  expect(search).toHaveFocus();
  await user.keyboard("{Meta>}{Shift>}{ArrowDown}{/Shift}{/Meta}");
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  expect(query().get("pnl_deviceId")).toBe(spareId);
  expect(search).toHaveFocus();
  await user.keyboard("{Meta>}{Shift>}{ArrowDown}{/Shift}{/Meta}");
  expect(query().get("pnl_deviceId")).toBe(spareId);
  expect(query().get("sb_search")).toBe("Mac");
  expect(location.pathname).toBe(threadPath);
});

test("Switching from devices to artifacts redirects the shortcut and preserves the chat draft", async () => {
  await openWorkspace(
    threadPath + "?sb_type=devices&pnl_type=node&pnl_deviceId=" + spareId,
  );
  const user = userEvent.setup({ delay: null });
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  const editor = await findComposerEditor();
  await fill(editor, "Keep this draft");
  editor.focus();
  await user.keyboard(previousRow);
  await waitFor(() => {
    expect(query().get("pnl_deviceId")).toBe(deviceId);
  });
  expect(editor).toHaveFocus();
  click(await button("Artifact"));
  await button("Release.txt");
  editor.focus();
  await user.keyboard(nextRow);
  await within(panel()).findByText("Ship the build");
  expect(query().get("pnl_artifactId")).toBe(documentId);
  await user.keyboard(nextRow);
  await within(panel()).findByRole("heading", { name: "Review summary" });
  expect(query().get("pnl_artifactId")).toBe(share.id);
  await user.keyboard(previousRow);
  await within(panel()).findByText("Ship the build");
  expect(location.pathname).toBe(threadPath);
  expect(editor).toHaveTextContent("Keep this draft");
});

test("Reopening a device by keyboard and a file by click reuses their tabs across directories", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await findFastControl("tab", "Spare Mac", panel());

  click(await button("Device"));
  const search = await screen.findByPlaceholderText("Search devices");
  await button("Spare Mac");
  search.focus();
  await userEvent.keyboard(previousRow);
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  await waitFor(() => {
    expect(queryFastControl("tab", "Spare Mac", panel())).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(search).toHaveFocus();

  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await waitFor(() => {
    expect(queryFastControl("tab", "Release.txt", panel())).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  const rail = await within(panel()).findByRole("tablist", {
    name: "Panel tabs",
  });
  expect(queryAllByRoleFast("tab", rail)).toHaveLength(2);
});

test("Connector leaves both shortcuts to the focused control and omits them from help", async () => {
  await openWorkspace(threadPath + "?sb_type=connectors");
  const search = await screen.findByPlaceholderText("Search connectors");
  await fill(search, "git");
  await button("GitHub");
  search.focus();
  const before = location.href;
  for (const key of ["ArrowUp", "ArrowDown"]) {
    expect(
      fireEvent.keyDown(search, { key, ctrlKey: true, shiftKey: true }),
    ).toBeTruthy();
    expect(search).toHaveFocus();
  }
  expect(location.href).toBe(before);
  fireEvent.keyDown(document.body, { key: "?", shiftKey: true });
  const help = await screen.findByRole("dialog", {
    name: "Keyboard Shortcuts",
  });
  expect(within(help).queryByText("Select next sidebar item")).toBeNull();
  expect(within(help).queryByText("Next thread")).toBeNull();
});

test("A device shortcut reveals a collapsed sidebar and also works in its temporary drawer", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  await button("Spare Mac");
  click(await button("Hide sidebar"));
  await button("Show sidebar");
  const editor = await findComposerEditor();
  editor.focus();
  await userEvent.keyboard(previousRow);
  await screen.findByRole("heading", { name: "Spare Mac" });
  expect(query().get("pnl_deviceId")).toBe(spareId);
  click(await button("Show sidebar"));
  const drawer = await screen.findByRole("dialog", { name: "Sidebar" });
  const search = within(drawer).getByPlaceholderText("Search devices");
  search.focus();
  await userEvent.keyboard(previousRow);
  await waitFor(() => {
    expect(query().get("pnl_deviceId")).toBe(deviceId);
  });
  expect(query().has("sb_open")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
});

test("An empty device search leaves the conversation and search text alone", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  const search = await screen.findByPlaceholderText("Search devices");
  await fill(search, "missing");
  search.focus();
  await userEvent.keyboard(nextRow);
  expect(search).toHaveFocus();
  expect(search).toHaveValue("missing");
  expect(query().has("pnl_type")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
});

test("The end of the chat list leaves the draft and its focus alone", async () => {
  await openWorkspace(threadPath);
  const editor = await findComposerEditor();
  await fill(editor, "Keep this draft");
  editor.focus();
  await findFastControl("link", "Launch checklist");
  await userEvent.keyboard(nextRow);
  expect(editor).toHaveFocus();
  expect(editor).toHaveTextContent("Keep this draft");
  expect(location.pathname).toBe(threadPath);
});

test("Workspace chat arrows select For you first and stop there on the way back", async () => {
  await openWorkspace("/");
  const user = userEvent.setup({ delay: null });
  await findFastControl("link", "For you");
  await findFastControl("link", "Pending review");
  (await findComposerEditor()).focus();
  await user.keyboard(nextRow);
  await waitFor(() => {
    expect(location.pathname).toBe("/for-you");
  });
  await user.keyboard(nextRow);
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + other.id);
  });
  await user.keyboard(previousRow);
  await waitFor(() => {
    expect(location.pathname).toBe("/for-you");
  });
  await user.keyboard(previousRow);
  expect(location.pathname).toBe("/for-you");
});

test("Clearing a directory search returns focus and only a confirmed Enter opens a result", async () => {
  await openWorkspace(threadPath + "?sb_type=connectors");
  const search = await screen.findByPlaceholderText("Search connectors");
  await fill(search, "git");
  const clear = await button("Clear search");
  clear.focus();
  click(clear);
  expect(search).toHaveFocus();
  expect(search).toHaveValue("");
  await fill(search, "git");
  await button("GitHub");
  fireEvent.keyDown(search, { key: "Enter", isComposing: true });
  fireEvent.keyDown(search, { key: "Enter", keyCode: 229 });
  expect(screen.queryByRole("dialog")).toBeNull();
  fireEvent.keyDown(search, { key: "Enter" });
  await expect(
    screen.findByRole("dialog", { name: "Manage GitHub accounts" }),
  ).resolves.toBeInTheDocument();
});

test("Account management keeps the open file and the unsent draft in place", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("Release.txt"));
  const preview = await within(panel()).findByText("Ship the build");
  click(await button("Show sidebar"));
  const drawer = await screen.findByRole("dialog", { name: "Sidebar" });
  click(await findFastControl("button", "Connector", drawer));
  click(await findFastControl("button", "GitHub", drawer));
  const manager = await screen.findByRole("dialog", {
    name: "Manage GitHub accounts",
  });
  expect(query().get("pnl_artifactId")).toBe(documentId);
  expect(query().has("sb_open")).toBeFalsy();
  fireEvent.keyDown(manager, { key: "Escape" });
  await waitFor(() => {
    expect(manager).not.toBeInTheDocument();
  });
  expect(preview).toBeVisible();
  expect(location.pathname).toBe(threadPath);
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

test("A device panel survives sidebar changes, then yields to a file without navigating", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Enter fullscreen"));
  expect(query().get("pnl_fullscreen")).toBe("1");
  click(await button("Exit fullscreen"));
  expect(query().has("pnl_fullscreen")).toBeFalsy();
  expect(query().get("pnl_deviceId")).toBe(spareId);
  click(await button("Toggle right panel"));
  expect(query().get("pnl_collapsed")).toBe("1");
  click(await button("Artifact"));
  click(await button("Toggle right panel"));
  await waitFor(() => {
    expect(
      within(panel()).getByRole("heading", { name: "Spare Mac" }),
    ).toBeVisible();
  });
  click(await button("Release.txt"));
  await expect(
    within(panel()).findByText("Ship the build"),
  ).resolves.toBeInTheDocument();
  expect(query().get("pnl_artifactId")).toBe(documentId);
  expect(query().get("sb_type")).toBe("artifacts");
  expect(query().has("pnl_deviceId")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
  window.history.back();
  await waitFor(() => {
    return expect(query().get("pnl_deviceId")).toBe(spareId);
  });
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

async function openDeviceUpdates() {
  const page = workspacePage(threadPath + "?sb_type=devices");
  const devices = [
    "Build Mac",
    "Linux",
    "Spare",
    "Offline",
    "Manual",
    "Current",
    "Shared",
  ].map((displayName, index) => {
    const id = crypto.randomUUID();
    return {
      id,
      displayName,
      accessAllowed: false,
      accessExpiresAt: null,
      sharedWithMe: displayName === "Shared",
      software: {
        product:
          displayName === "Linux" ? ("node" as const) : ("desktop" as const),
        version: displayName === "Current" ? "1.10.0" : "1.9." + index,
        supportsRemoteUpdate: displayName !== "Manual",
      },
      connections: [
        { id, displayName, kind: "desktop" as const, lastSeenAt: null },
      ],
    };
  });
  mockDeviceDirectory(context, () => {
    return { devices };
  });
  context.mocks.api(remoteDevicesContract.releases, ({ respond }) => {
    return respond(200, { desktop: "1.10.0", node: "1.11.0" });
  });
  const offline = new Set(["Offline"]);
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    const host = devices.find(({ id }) => {
      return id === params.hostId;
    });
    const lastSeenAt = "2026-12-14T12:00:00Z";
    return respond(
      200,
      computerUseHostSchema.parse({
        id: params.hostId,
        displayName: host?.displayName,
        status: host && offline.has(host.displayName) ? "offline" : "online",
        lastSeenAt,
        createdAt: lastSeenAt,
        appVersion: host?.software.version,
        osVersion: "macOS 15",
        supportedCapabilities: [],
        permissions: { accessibility: true, screenRecording: true },
      }),
    );
  });
  const requests: unknown[] = [];
  context.mocks.api(remoteDevicesContract.updateMany, ({ body, respond }) => {
    requests.push(body);
    return respond(200, {
      sent: body.devices.flatMap(({ deviceId }) => {
        return deviceId === devices[2]?.id ? [] : [deviceId];
      }),
    });
  });
  await setupPage(page);
  click(await button("5 updates"));
  const dialog = within(
    await screen.findByRole("dialog", { name: "Update devices" }),
  );
  return {
    dialog,
    devices,
    requests,
    disconnect(name: string) {
      offline.add(name);
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
    reconnect(name: string) {
      offline.delete(name);
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
  };
}

test("device updates send only the selected versions in a single request", async () => {
  const user = userEvent.setup({ delay: null });
  const { dialog, devices, requests } = await openDeviceUpdates();
  const confirm = await button("Update now");
  expect(confirm).toBeDisabled();
  expect(dialog.queryByText("Shared")).toBeNull();
  expect(dialog.queryByText("Current")).toBeNull();
  expect(dialog.getByText("v1.9.1 → v1.11.0")).toBeInTheDocument();
  for (const name of ["Offline", "Manual"]) {
    expect(dialog.getByRole("checkbox", { name })).toHaveAttribute(
      "aria-disabled",
      "true",
    );
  }
  await user.click(dialog.getByRole("checkbox", { name: "Select all" }));
  expect(dialog.getByRole("checkbox", { name: "Spare" })).toBeChecked();
  await user.click(dialog.getByRole("checkbox", { name: "Spare" }));
  expect(dialog.getByRole("checkbox", { name: "Linux" })).toBeChecked();
  expect(confirm).toBeEnabled();
  await user.click(confirm);
  await screen.findByText("Update command sent to 2 devices");
  expect(requests).toStrictEqual([
    {
      devices: [
        { deviceId: devices[0]?.id, currentVersion: "1.9.0" },
        { deviceId: devices[1]?.id, currentVersion: "1.9.1" },
      ],
    },
  ]);
  expect(screen.queryByRole("dialog", { name: "Update devices" })).toBeNull();
});

test("device updates clear canceled choices and identify unconfirmed devices", async () => {
  const user = userEvent.setup({ delay: null });
  const { dialog, devices, requests } = await openDeviceUpdates();
  await user.click(dialog.getByRole("checkbox", { name: "Linux" }));
  expect(dialog.getByRole("checkbox", { name: "Linux" })).toBeChecked();
  await user.click(await button("Cancel"));
  await user.click(await button("5 updates"));
  const reopened = within(
    await screen.findByRole("dialog", { name: "Update devices" }),
  );
  expect(reopened.getByRole("checkbox", { name: "Linux" })).not.toBeChecked();
  await user.click(reopened.getByRole("checkbox", { name: "Build Mac" }));
  await user.click(reopened.getByRole("checkbox", { name: "Spare" }));
  await user.click(await button("Update now"));
  await screen.findByText("Update command sent to 1 device");
  await screen.findByText(/Couldn’t confirm delivery to Spare/);
  expect(requests).toStrictEqual([
    {
      devices: [
        { deviceId: devices[0]?.id, currentVersion: "1.9.0" },
        { deviceId: devices[2]?.id, currentVersion: "1.9.2" },
      ],
    },
  ]);
});

test("editing the batch while a device is offline keeps it out when it reconnects", async () => {
  const user = userEvent.setup({ delay: null });
  const { dialog, devices, disconnect, reconnect, requests } =
    await openDeviceUpdates();
  const linux = () => {
    return dialog.getByRole("checkbox", { name: "Linux" });
  };
  await user.click(linux());
  expect(linux()).toBeChecked();
  disconnect("Linux");
  await waitFor(() => {
    expect(linux()).toHaveAttribute("aria-disabled", "true");
  });
  await user.click(dialog.getByRole("checkbox", { name: "Build Mac" }));
  reconnect("Linux");
  await waitFor(() => {
    expect(linux()).not.toHaveAttribute("aria-disabled", "true");
  });
  expect(linux()).not.toBeChecked();
  await user.click(await button("Update now"));
  await screen.findByText("Update command sent to 1 device");
  expect(requests).toStrictEqual([
    { devices: [{ deviceId: devices[0]?.id, currentVersion: "1.9.0" }] },
  ]);
});

test("device updates keep the dialog open across presence changes and skip disconnected devices", async () => {
  const user = userEvent.setup({ delay: null });
  const { dialog, disconnect, devices, requests } = await openDeviceUpdates();
  await user.click(dialog.getByRole("checkbox", { name: "Linux" }));
  await user.click(dialog.getByRole("checkbox", { name: "Spare" }));
  disconnect("Linux");
  await waitFor(() => {
    expect(dialog.getByRole("checkbox", { name: "Linux" })).toHaveAttribute(
      "aria-disabled",
      "true",
    );
  });
  expect(dialog.getByRole("checkbox", { name: "Linux" })).not.toBeChecked();
  expect(dialog.getByRole("checkbox", { name: "Spare" })).toBeChecked();
  await user.click(await button("Update now"));
  await screen.findByText(/Couldn’t confirm delivery to Spare/);
  expect(screen.queryByText(/Update command sent/)).toBeNull();
  expect(requests).toStrictEqual([
    { devices: [{ deviceId: devices[2]?.id, currentVersion: "1.9.2" }] },
  ]);
});

test("Devices open the paired dashboard by device ID and leave an unpaired device read-only", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("Spare Mac"));
  await expect(
    within(panel()).findByRole("heading", { name: "Spare Mac" }),
  ).resolves.toBeInTheDocument();
  expect(query().get("pnl_type")).toBe("node");
  click(await button("Build Mac"));
  expect(query().get("pnl_deviceId")).toBe(deviceId);
  expect(query().get("pnl_type")).toBe("node");
  click(await button("Spare Mac"));
  expect(query().get("pnl_type")).toBe("node");
  expect(location.pathname).toBe(threadPath);
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

function pairedDevice(
  displayName: string,
  id: string,
  kind: "desktop" | "standalone" = "desktop",
): RemoteDeviceWireItem {
  return {
    id,
    displayName,
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [{ id, kind, displayName, lastSeenAt: null }],
  };
}

test("The device sidebar shows an unlock indicator only for active control and reveals its expiry on hover", async () => {
  const expiresAt = new Date(now() + 3_600_000).toISOString();
  const page = workspacePage(threadPath + "?sb_type=devices", true, [
    {
      ...pairedDevice("Studio", crypto.randomUUID()),
      services: [
        { service: "exec", action: "allow", expiresAt: null },
        { service: "fs", action: "allow", expiresAt },
        { service: "forward", action: "ask", expiresAt: null },
      ],
    },
    {
      ...pairedDevice("Lab", crypto.randomUUID()),
      accessAllowed: true,
    },
    {
      ...pairedDevice("Expired", crypto.randomUUID()),
      accessAllowed: true,
      accessExpiresAt: new Date(now() - 3_600_000).toISOString(),
    },
    {
      ...pairedDevice("Office", crypto.randomUUID()),
      services: [{ service: "exec", action: "ask", expiresAt: null }],
    },
    {
      ...pairedDevice("Partial", crypto.randomUUID()),
      services: [
        { service: "exec", action: "allow", expiresAt },
        { service: "fs", action: "deny", expiresAt: null },
      ],
    },
  ]);
  await setupPage(page);
  const marker = { name: "Agent permissions" };
  for (const name of ["Build Mac", "Expired", "Office", "Partial"]) {
    const device = await button(name);
    expect(within(device).queryByRole("img", marker)).toBeNull();
    expect(device).not.toHaveTextContent("Ask every time");
  }
  const user = userEvent.setup();
  const temporary = within(await button("Studio")).getByRole("img", marker);
  await user.hover(temporary);
  await screen.findByRole("tooltip", {
    name: "until " + formatLocalDateTime(expiresAt),
  });
  await user.unhover(temporary);
  await user.hover(within(await button("Lab")).getByRole("img", marker));
  await screen.findByRole("tooltip", { name: "Always allowed" });
});

test("Reopening a device after a file restores its project in the same tab", async () => {
  context.mocks.api(projectsContract.snapshot, ({ respond }) => {
    return respond(200, {
      projects: [{ ...project("Docs"), deviceId, path: "/tmp/docs" }],
      latestEventId: null,
      latestSeqId: 0,
    });
  });
  await openWorkspace(threadPath + "?sb_type=devices");
  click(await button("Build Mac"));
  click(await button("Dashboard"));
  click(await findFastControl("menuitem", "Projects"));
  expect(query().get("pnl_tool")).toBe("project");
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await findFastControl("tab", "Build Mac", panel());
  click(await button("Device"));
  click(await button("Build Mac"));
  await findFastControl("button", "Projects", panel());
  expect(query().get("pnl_deviceId")).toBe(deviceId);
  expect(query().get("pnl_tool")).toBe("project");
  const rail = await within(panel()).findByRole("tablist", {
    name: "Panel tabs",
  });
  expect(queryAllByRoleFast("tab", rail)).toHaveLength(2);
});

test("New chat dismisses the temporary sidebar and keeps its directory and panel", async () => {
  const query = "?sb_type=devices&pnl_type=node&pnl_deviceId=" + spareId;
  await openWorkspace(threadPath + query);
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Show sidebar"));
  const drawer = await screen.findByRole("dialog", { name: "Sidebar" });
  const link = await findFastControl("link", "New chat", drawer);
  expect(link).toHaveAttribute("href", "/" + query);
  click(link);
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/" + query);
    expect(drawer).not.toBeInTheDocument();
  });
});

test("The sidebar can be reopened without the rail, including over a split chat and panel", async () => {
  await openWorkspace(threadPath);
  click(await button("Hide sidebar"));
  click(await button("Show sidebar"));
  fireEvent.keyDown(document, { key: "2", code: "Digit2", altKey: true });
  click(await button("Spare Mac"));
  click(await button("Show sidebar"));
  const drawer = await screen.findByRole("dialog", { name: "Sidebar" });
  expect(query().get("sb_open")).toBe("1");
  click(await findFastControl("button", "Artifact", drawer));
  expect(query().get("sb_open")).toBe("1");
  click(await findFastControl("button", "Release.txt", drawer));
  expect(query().has("sb_open")).toBeFalsy();
  await expect(
    within(panel()).findByText("Ship the build"),
  ).resolves.toBeInTheDocument();
  click(await button("Toggle right panel"));
  await expect(button("Release.txt")).resolves.toBeInTheDocument();
});

test("A directory link restores the search and filter independently of the fullscreen panel", async () => {
  await openWorkspace(
    threadPath +
      "?sb_type=devices&sb_search=Spare&sb_filter=offline&pnl_type=node&pnl_deviceId=" +
      spareId +
      "&pnl_fullscreen=1",
  );
  click(await button("Exit fullscreen"));
  expect(query().has("pnl_fullscreen")).toBeFalsy();
  const search = await screen.findByPlaceholderText("Search devices");
  expect(search).toHaveValue("Spare");
  await expect(button("Spare Mac")).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Build Mac")).toBeNull();
  click(await button("Offline"));
  expect(query().has("sb_filter")).toBeFalsy();
  await fill(search, "Build");
  expect(query().get("sb_search")).toBe("Build");
  await expect(button("Build Mac")).resolves.toBeInTheDocument();
  expect(query().get("pnl_deviceId")).toBe(spareId);
});

test("An artifact renamed while Devices is selected is fresh when returning to Artifacts", async () => {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  let title = "Release.txt";
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(
      200,
      artifactSnapshot([artifact({ id: documentId, title })]),
    );
  });
  await setupPage(page);
  await button("Release.txt");
  click(await button("Device"));
  await button("Build Mac");
  title = "Renamed.txt";
  context.mocks.ably.trigger("artifact:changed", { artifactId: documentId });
  click(await button("Artifact"));
  await expect(button("Renamed.txt")).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Release.txt")).toBeNull();
});

test("Settings shows Skills and Channels in place without leaving the chat", async () => {
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  await openWorkspace(threadPath + "?sb_type=devices&settings=preference");
  const dialog = await screen.findByRole("dialog", { name: "Settings" });

  click(await findFastControl("button", "Skills", dialog));
  await within(dialog).findByRole("heading", { name: "Skills" });
  await findFastControl("link", "Open Sales Research", dialog);
  await fill(within(dialog).getByRole("searchbox"), "Nothing like this");
  await within(dialog).findByText("No matching workflows");
  expect(location.pathname).toBe(threadPath);
  expect(Object.fromEntries(query())).toStrictEqual({
    sb_type: "devices",
    settings: "skills",
  });

  click(await findFastControl("button", "Channels", dialog));
  await within(dialog).findByRole("heading", { name: "Channels" });
  await expect(within(dialog).findByText("Slack")).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(threadPath);
  expect(Object.fromEntries(query())).toStrictEqual({
    sb_type: "devices",
    settings: "channels",
  });

  click(await findFastControl("button", "Close", dialog));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(location.pathname + location.search).toBe(
    threadPath + "?sb_type=devices",
  );
  expect(screen.getByPlaceholderText("Search devices")).toHaveValue("");
});

test("Closing the skill import returns to the Skills list in Settings", async () => {
  serveWorkflows(context, () => {
    return [];
  });
  await openWorkspace(threadPath + "?settings=skills");
  const settings = await screen.findByRole("dialog", { name: "Settings" });
  click((await screen.findAllByText("Import skills"))[0]!);
  const importing = await screen.findByRole("dialog", {
    name: "Import your skills",
  });
  expect(queryFastControl("link", "View workflows", importing)).toBeNull();
  click(within(importing).getAllByText("Close")[0]!);
  await waitFor(() => {
    return expect(importing).not.toBeInTheDocument();
  });
  expect(settings).toBeInTheDocument();
  expect(query().get("settings")).toBe("skills");
});

test("Back restores each sidebar choice with its panel, without restarting the chat", async () => {
  await openWorkspace(threadPath + "?sb_type=unknown");
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  click(await button("Device"));
  await fill(await screen.findByPlaceholderText("Search devices"), "Spare");
  click(await button("Spare Mac"));
  await within(panel()).findByText("Spare Mac");
  click(await button("Artifact"));
  window.history.back();
  await within(panel()).findByText("Ship the build");
  await expect(
    screen.findByPlaceholderText("Search devices"),
  ).resolves.toHaveValue("Spare");
  await expect(button("Device")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
  window.history.forward();
  await within(panel()).findByText("Spare Mac");
  expect(query().has("sb_search")).toBeFalsy();
  await expect(button("Artifact")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

test("An explicit shared chat opens a summary before leaving the workspace", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Review summary"));
  const link = await findFastControl("link", "Open in a new tab", panel());
  expect(link).toHaveAttribute("target", "_blank");
  expect(link).toHaveAttribute("href", "/share/threads/" + shareId);
  expect(query().get("pnl_type")).toBe("sharedThread");
  expect(location.pathname).toBe(threadPath);
});

test("A device stays open when switching chats in either direction", async () => {
  await openWorkspace(
    threadPath + "?sb_type=devices&pnl_type=node&pnl_deviceId=" + spareId,
  );
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Okou"));
  click(await findFastControl("link", "Release notes"));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + next.id);
  });
  await expect(
    within(panel()).findByRole("heading", { name: "Spare Mac" }),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("link", "Launch checklist"));
  await waitFor(() => {
    expect(location.pathname).toBe(threadPath);
  });
  expect(query().get("pnl_deviceId")).toBe(spareId);
  expect(
    within(panel()).getByRole("heading", { name: "Spare Mac" }),
  ).toBeVisible();
});

test("Creating a custom connector refreshes the sidebar and keeps the current draft", async () => {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  mockCustomConnectorStory(context);
  await setupPage(page);
  await fill(await findComposerEditor(), "Review the release draft");
  await fill(
    await screen.findByPlaceholderText("Search connectors"),
    "Product",
  );
  click(await button("Search all connectors"));
  const picker = await screen.findByRole("dialog", { name: "Add connector" });
  expect(within(picker).getByRole("searchbox")).toHaveValue("Product");
  click(await findFastControl("button", "New custom connector", picker));
  const form = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  expect(within(form).getByPlaceholderText("Acme API")).toHaveValue("Product");
  await fill(within(form).getByPlaceholderText("Acme API"), "Product catalog");
  await fill(
    within(form).getByPlaceholderText("https://api.acme.com/v1/"),
    "https://products.example.test/",
  );
  await chooseConnectorAuthentication(form, "No authentication");
  click(await findFastControl("button", "Create", form));
  await expect(button("Product catalog")).resolves.toBeEnabled();
  expect(query().has("pnl_type")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
  expect(query().has("scope")).toBeFalsy();
  expect(query().get("sb_type")).toBe("connectors");
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

test("A custom service opens its connection form and the owner can review deletion from the row", async () => {
  await openWorkspace(threadPath + "?sb_type=connectors");
  click(await button("Acme Search"));
  const form = await screen.findByRole("dialog", {
    name: "Connect Acme Search",
  });
  fireEvent.keyDown(form, { key: "Escape" });
  await waitFor(() => {
    expect(form).not.toBeInTheDocument();
  });
  click(await button("More options for Acme Search"));
  click(await findFastControl("menuitem", "Delete"));
  await expect(
    screen.findByRole("dialog", { name: "Delete Acme Search?" }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(threadPath);
  expect(query().has("pnl_type")).toBeFalsy();
});

test("A saved custom connector opens its accounts and keeps sharing and deletion owner-only", async () => {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  const connector = customConnector({
    access: { owner: false, mode: "editor" },
  });
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [connector] });
  });
  const account = customConnectorAccount(connector.id, {
    displayName: "Search workspace",
  });
  mockSavedConnectorAccounts(context, () => {
    return [account];
  });
  await setupPage(page);
  click(await button("More options for Acme Search"));
  const menu = await screen.findByRole("menu");
  await expect(
    findFastControl("menuitem", "Edit", menu),
  ).resolves.toBeEnabled();
  expect(queryFastControl("menuitem", "Share", menu)).toBeNull();
  expect(queryFastControl("menuitem", "Delete", menu)).toBeNull();
  fireEvent.keyDown(menu, { key: "Escape" });
  await waitFor(() => {
    expect(menu).not.toBeInTheDocument();
  });
  click(await button("Acme Search"));
  const manager = await screen.findByRole("dialog", {
    name: "Manage Acme Search accounts",
  });
  await expect(
    within(manager).findByText("Search workspace"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(threadPath);
});

function syncedDirectory(slug: string, beforeSync?: () => void) {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  const userId = page.auth.user.id;
  const orgId = page.auth.organization?.activeOrg?.id;
  if (!orgId) {
    throw new Error("Expected a workspace");
  }
  beforeSync?.();
  const server = mockConnectorDirectory(context, { userId, orgId }, slug);
  return {
    server,
    storageKey: JSON.stringify([userId, orgId]),
    options: page,
  };
}

test.each(["directory", "gated sync", "overview without managed markers"])(
  "Connected counts ordinary custom cards and excludes managed connections with %s",
  async (mode) => {
    const local = mode !== "gated sync";
    const { options } = syncedDirectory("github");
    if (!local) {
      mockGatedConnectorSync(context);
    }
    const visible = customConnector();
    const saved = [
      { ...visible, integrationManaged: false },
      {
        id: "f7000000-0000-4000-a000-000000000a40",
        slug: "_managed-workspace",
        displayName: "Managed workspace",
        integrationManaged: true,
      },
    ];
    context.mocks.api(connectedConnectorsContract.list, ({ respond }) => {
      return respond(200, {
        builtinConnectors: [],
        customConnectors: saved.map(
          ({ id, slug, displayName, integrationManaged }) => {
            return {
              id,
              slug,
              displayName,
              integrationManaged,
              permissionBundleRef: null,
            };
          },
        ),
      });
    });
    context.mocks.api(
      chatConnectorAccessContract.memberOverview,
      ({ query, respond }) => {
        return respond(
          200,
          saved.map(({ id, displayName, integrationManaged }) => {
            return {
              target: { kind: "custom" as const, customConnectorId: id },
              label: displayName,
              ...(mode === "overview without managed markers" ||
              query.directorySlugs === undefined
                ? {}
                : { integrationManaged }),
              icon: null,
              hasPermissions: false,
              accounts: [],
            };
          }),
        );
      },
    );
    await setupPage({
      ...options,
      path: "/connectors?scope=connected",
      featureSwitches: {
        ...options.featureSwitches,
        [FeatureSwitchKey.WorkspaceMode]: false,
      },
    });
    await screen.findByText(visible.displayName);
    expect(screen.getByTestId("connectors-scope-connected")).toHaveTextContent(
      local ? /^Connected\s*2$/u : /^Connected\s*1$/u,
    );
  },
);

test("A local account manager checks setup by ID and keeps live credentials out of the cached directory", async () => {
  const { options, storageKey, server } = syncedDirectory("github");
  const setupIds = new Set<string>();
  context.mocks.api(
    connectorAccountsContract.inspect,
    ({ query, body, respond }) => {
      return respond(200, {
        results: body.selections.map((item) => {
          if (query.includeSetup === "true") {
            setupIds.add(item.connectionId);
          }
          return {
            ...item,
            kind: "available" as const,
            authMethod: "oauth",
            displayName: "Remote label",
            externalEmail: null,
            externalUsername: null,
            externalId: null,
            missingRequiredFields: [],
            configuredFieldKeys: [],
            connectionStatus: "connected" as const,
            reconnectReason: null,
            setup: {
              scopeMismatch: false,
              tokenExpiresAt: "2030-01-01T00:00:00Z",
              oauthScopes: ["live-only-scope"],
            },
          };
        }),
      });
    },
  );
  await setupPage(options);
  await screen.findByText("Personal identity");
  click(await button("GitHub"));
  const manager = await screen.findByRole("dialog", {
    name: "Manage GitHub accounts",
  });
  await within(manager).findByText("Work identity");
  expect(within(manager).getByText("Personal identity")).toBeInTheDocument();
  expect(setupIds).toStrictEqual(new Set(server.accountIds));
  expect(server.cursors).toStrictEqual([[undefined, undefined]]);
  const storage = await openDB("okou-member-connectors");
  const snapshot = JSON.stringify(await storage.get("members", storageKey));
  storage.close();
  expect(snapshot).toContain("Work identity");
  expect(snapshot).not.toMatch(/live-only-scope|tokenExpiresAt|Remote label/u);
});

function blockDirectoryStorage(
  operation: "open" | "readonly" | "readwrite",
  database = "okou-member-connectors",
) {
  const interrupted = context.mocks.deferred<void>();
  let blocked = true;
  function interrupt() {
    if (!interrupted.settled()) {
      interrupted.resolve();
    }
  }
  if (operation === "open") {
    const open = indexedDB.open.bind(indexedDB);
    vi.spyOn(indexedDB, "open").mockImplementation((name, version) => {
      if (blocked && name === database) {
        interrupt();
        throw new DOMException("Storage unavailable", "InvalidStateError");
      }
      return open(name, version);
    });
  } else {
    const transaction = IDBDatabase.prototype.transaction;
    vi.spyOn(IDBDatabase.prototype, "transaction").mockImplementation(function (
      this: IDBDatabase,
      ...args
    ) {
      const tx = transaction.apply(this, args);
      if (this.name === database && tx.mode === operation && blocked) {
        queueMicrotask(() => {
          tx.abort();
          interrupt();
        });
      }
      return tx;
    });
  }
  return async () => {
    await interrupted.promise;
    blocked = false;
  };
}

test.each(["open", "readonly"] as const)(
  "Reconnecting restores saved accounts after an interrupted IndexedDB %s",
  async (operation) => {
    const { options, server } = syncedDirectory("github");
    const firstTab = createTestRuntime(context, {
      preserveStorageOnDispose: true,
    });
    await setupPage({ ...options, context: firstTab });
    await screen.findByText("Personal identity");
    firstTab.dispose();
    cleanup();

    const reconnect = context.mocks.deferred<void>();
    server.wait = reconnect.promise;
    server.removed = true;
    const restoreStorage = blockDirectoryStorage(operation);
    await setupPage(options);
    await restoreStorage();
    window.dispatchEvent(new Event("online"));
    await screen.findByText("Personal identity");
    await expect(button("GitHub")).resolves.toHaveTextContent("+1");
    reconnect.resolve();
    await screen.findByText("Work identity");
    expect(screen.queryByText("Personal identity")).not.toBeInTheDocument();
    expect(server.cursors).toStrictEqual([
      [undefined, undefined],
      [2, 1],
    ]);
  },
);

test("An interrupted account and permission commit leaves both cursors available for reconnect", async () => {
  const { options, server } = syncedDirectory("github");
  await setupPage(options);
  await screen.findByText("Personal identity");
  const restoreStorage = blockDirectoryStorage("readwrite");
  server.removed = true;
  server.revoked = true;
  window.dispatchEvent(new Event("online"));
  await restoreStorage();
  expect(screen.getByText("Personal identity")).toBeInTheDocument();
  window.dispatchEvent(new Event("online"));
  await screen.findByText("Work identity");
  expect(server.cursors).toStrictEqual([
    [undefined, undefined],
    [2, 1],
    [2, 1],
  ]);
});

test("A reloaded sidebar restores both accounts before reconnecting and applies a deletion after storage eviction", async () => {
  const { server, options, storageKey } = syncedDirectory("github");
  const firstTab = createTestRuntime(context, {
    preserveStorageOnDispose: true,
  });
  await setupPage({ ...options, context: firstTab });
  await screen.findByText("Personal identity");
  await expect(button("GitHub")).resolves.toHaveTextContent("+1");
  firstTab.dispose();
  cleanup();

  const reconnect = context.mocks.deferred<void>();
  server.wait = reconnect.promise;
  await setupPage(options);
  await screen.findByText("Personal identity");
  await expect(button("GitHub")).resolves.toHaveTextContent("+1");
  // Another tab retires its persistent copy while this tab is still signed in.
  const storage = await openDB("okou-member-connectors");
  await storage.delete("members", storageKey);
  storage.close();
  server.removed = true;
  reconnect.resolve();
  await expect(screen.findByText("Work identity")).resolves.toBeInTheDocument();
  expect(screen.queryByText("Personal identity")).not.toBeInTheDocument();
  await expect(button("GitHub")).resolves.not.toHaveTextContent("+1");
  expect(server.cursors).toStrictEqual([
    [undefined, undefined],
    [2, 1],
  ]);
});

test("A permission draft survives an account change and a revoked saved rule returns to its default", async () => {
  const { server, options } = syncedDirectory("gmail", () => {
    memberPolicies(
      context,
      permissionMetadataFixture("gmail", "Gmail", ["read", "write"]),
      [],
    );
  });
  let grantReads = 0;
  context.mocks.api(connectorPermissionsContract.get, ({ query, respond }) => {
    grantReads += 1;
    return respond(200, { target: query, grants: [] });
  });
  await setupPage(options);
  await screen.findByText("Personal identity");
  click(await button("More options for Gmail"));
  click(await findFastControl("menuitem", "Permissions"));
  const dialog = await screen.findByRole("dialog", {
    name: "Gmail permissions",
  });
  await within(dialog).findByRole("group", { name: "read" });
  const allow = (name: string) => {
    return policyButton(permissionRow(dialog, name), "Allow");
  };
  expect(allow("read")).toHaveAttribute("aria-pressed", "true");
  click(allow("write"));
  expect(allow("write")).toHaveAttribute("aria-pressed", "true");
  // A member-wide permissions notice can accompany unrelated account edits.
  server.renamed = true;
  context.mocks.ably.trigger("connectorPermissionUpdated");
  await screen.findByText("Renamed identity");
  expect(allow("write")).toHaveAttribute("aria-pressed", "true");
  server.revoked = true;
  window.dispatchEvent(new Event("online"));
  await waitFor(() => {
    expect(policyButton(permissionRow(dialog, "read"), "Deny")).toHaveAttribute(
      "aria-pressed",
      "true",
    );
  });
  expect(grantReads).toBe(0);
});

test("a member permission notice refreshes the open drawer after a sync 404", async () => {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  const { saved } = memberPolicies(
    context,
    permissionMetadataFixture("gmail", "Gmail", ["read"]),
    [{ permission: "read", action: "allow", expiresAt: null }],
  );
  mockGatedConnectorSync(context);
  await setupPage(page);
  click(await button("More options for Gmail"));
  click(await findFastControl("menuitem", "Permissions"));
  const dialog = await screen.findByRole("dialog", {
    name: "Gmail permissions",
  });
  await within(dialog).findByRole("group", { name: "read" });
  expect(policyButton(permissionRow(dialog, "read"), "Allow")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  saved.delete("read");
  context.mocks.ably.trigger("connectorPermissionUpdated");
  await waitFor(() => {
    expect(policyButton(permissionRow(dialog, "read"), "Deny")).toHaveAttribute(
      "aria-pressed",
      "true",
    );
  });
});

test("Permissions open from a row and leave the device and sidebar search intact", async () => {
  const page = workspacePage(
    threadPath +
      "?sb_type=connectors&sb_search=gm&pnl_type=node&pnl_deviceId=" +
      spareId,
  );
  memberPolicies(
    context,
    permissionMetadataFixture("gmail", "Gmail", ["create_filter"]),
    [],
  );
  await setupPage(page);
  const device = await within(panel()).findByRole("heading", {
    name: "Spare Mac",
  });
  click(await button("More options for Gmail"));
  click(await findFastControl("menuitem", "Permissions"));
  const dialog = await screen.findByRole("dialog", {
    name: "Gmail permissions",
  });
  await within(dialog).findByRole("textbox", { name: "Find permissions" });
  expect(query().get("pnl_deviceId")).toBe(spareId);
  click(await findFastControl("button", "Cancel", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  expect(device).toBeVisible();
  expect(query().get("sb_search")).toBe("gm");
  expect(location.pathname).toBe(threadPath);
});

test("A service needing attention starts authorization for its expired default account", async () => {
  const page = workspacePage(
    threadPath + "?sb_type=connectors&sb_filter=attention",
  );
  const saved = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "notion" },
    {
      authMethod: "oauth",
      isDefault: true,
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    },
  );
  mockSavedConnectorAccounts(context, () => {
    return [saved];
  });
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  context.mocks.browser.open(popup);
  const destination = "https://notion.example.test/reconnect";
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, params, respond }) => {
      expect(params.connectorSlug).toBe("notion");
      expect(body.account).toStrictEqual({
        intent: "reconnect",
        connectionId: saved.id,
      });
      return respond(200, {
        authorizationUrl: destination,
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await setupPage(page);
  const row = await button("Notion");
  expect(row).toHaveTextContent("Reconnect");
  click(row);
  await waitFor(() => {
    expect(popup.location.href).toBe(destination);
  });
  popup.close();
  expect(location.pathname).toBe(threadPath);
  expect(query().has("pnl_type")).toBeFalsy();
});

test("The connector picker searches beyond saved accounts and offers account management for existing services", async () => {
  await openWorkspace(threadPath + "?sb_type=connectors");
  const git = await button("GitHub");
  await expect(within(git).findByText("alex-dev")).resolves.toBeInTheDocument();
  expect(within(git).getByText("+1")).toBeInTheDocument();
  click(await button("Add connector"));
  const picker = await screen.findByRole("dialog", { name: "Add connector" });
  await fill(within(picker).getByRole("searchbox"), "notion");
  await expect(
    findFastControl("button", "Connect Notion", picker),
  ).resolves.toBeEnabled();
  await fill(within(picker).getByRole("searchbox"), "git");
  click(await findFastControl("button", "Manage GitHub accounts", picker));
  await expect(
    screen.findByRole("dialog", { name: "Manage GitHub accounts" }),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(threadPath);
  expect(query().has("pnl_type")).toBeFalsy();
});

test("The header creation menu opens the connector picker with the filtered directory search", async () => {
  await openWorkspace(
    threadPath + "?sb_type=connectors&sb_search=git&sb_filter=connected",
  );
  click(await button("More creation options"));
  click(await findFastControl("menuitem", "New connector"));
  const picker = await screen.findByRole("dialog", { name: "Add connector" });
  expect(within(picker).getByRole("searchbox")).toHaveValue("git");
  expect(screen.queryByRole("menu")).toBeNull();
  expect(query().get("sb_type")).toBe("connectors");
  expect(query().get("sb_filter")).toBe("connected");
});

test("The device toolbar opens the installer without replacing the active chat", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  click(await button("Connect device"));
  const dialog = await screen.findByRole("dialog", { name: "Connect device" });
  await expect(
    findFastControl("link", "Download for macOS", dialog),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(threadPath);
});

test("The current Mac and an offline Mac without sharing support show an owner-only scope", async () => {
  const localId = crypto.randomUUID();
  macComputer({ deviceId: localId, status: "online" });
  const page = workspacePage(threadPath + "?sb_type=devices", true, [
    pairedDevice("Local Mac", localId),
    pairedDevice("Office Mac", offlineDeviceId),
  ]);
  const disconnect =
    createRemoteDeviceApprovalHelpers(context).mockResourceHost();
  disconnect();
  await setupPage(page);
  const office = await button("Office Mac");
  await waitFor(() => {
    expect(office).toHaveAccessibleDescription("Offline");
  });
  for (const name of ["Local Mac", "Office Mac"]) {
    await expect(
      button("More options for " + name),
    ).resolves.toHaveAccessibleDescription("Sharing scope · Only me");
  }
  click(await button("More options for Local Mac"));
  const menu = await screen.findByRole("menu");
  expect(queryFastControl("menuitem", /Share device/, menu)).toHaveAttribute(
    "aria-disabled",
    "true",
  );
});

test("An offline node's menu opens sharing without switching devices", async () => {
  const user = userEvent.setup();
  const page = workspacePage(threadPath + "?sb_type=devices", true, [
    {
      ...pairedDevice("Build node", offlineDeviceId, "standalone"),
      sharing: { scope: "organization" },
    },
  ]);
  const disconnect =
    createRemoteDeviceApprovalHelpers(context).mockResourceHost();
  disconnect();
  await setupPage(page);
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  const node = await button("Build node");
  await waitFor(() => {
    expect(node).toHaveAccessibleDescription("Offline");
  });
  const trigger = await button("More options for Build node");
  expect(trigger).toHaveAccessibleDescription(
    "Sharing scope · Entire organization",
  );
  await user.click(trigger);
  const menu = await screen.findByRole("menu");
  expect(
    queryFastControl("menuitem", /Share device/, menu),
  ).toHaveAccessibleName("Share device Entire organization");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
  await user.keyboard("{Enter}");
  click(await findFastControl("menuitem", /Share device/));
  await screen.findByRole("dialog", { name: "Share device · Build node" });
  await user.keyboard("{Escape}");
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  expect(query().get("pnl_deviceId")).toBe(spareId);
});

test("The same device can be renamed from its sidebar menu while its details are open", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(
    await findFastControl(
      "button",
      "More options for Spare Mac",
      screen.getByRole("complementary"),
    ),
  );
  click(await findFastControl("menuitem", "Rename"));
  await expect(
    screen.findByRole("dialog", { name: "Rename device" }),
  ).resolves.toBeInTheDocument();
  expect(query().get("pnl_type")).toBe("node");
});

async function openArtifactsForDeletion() {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  const doc = artifact({ id: documentId, title: "Release.txt" });
  let deleted = false;
  context.mocks.api(artifactSyncContract.read, ({ query, respond }) => {
    const reset = query.since === undefined;
    const items = deleted ? [share] : [doc, share];
    return respond(200, {
      ...artifactSnapshot(reset ? items : []),
      reset,
      throughSeq: deleted ? 3 : 2,
      deletes: deleted && Number(query.since) === 2 ? [doc.id] : [],
    });
  });
  context.mocks.api(artifactCatalogContract.delete, ({ respond, params }) => {
    deleted = params.artifactId === doc.id;
    return respond(200, { deleted: true });
  });
  await setupPage(page);
}

async function deleteReleaseFromSidebar() {
  const row = (await button("Release.txt")).parentElement;
  if (!row) {
    throw new Error("Missing file row");
  }
  click(await findFastControl("button", "More artifact actions", row));
  click(await findFastControl("menuitem", "Delete"));
  const dialog = await screen.findByRole("dialog", {
    name: "Delete Release.txt?",
  });
  click(await findFastControl("button", "Delete", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(queryFastControl("button", "Release.txt")).toBeNull();
    expect(queryFastControl("button", "Review summary")).toBeInTheDocument();
  });
  expect(location.pathname).toBe(threadPath);
}

test("An image from the sidebar stays in the right panel while its details load", async () => {
  context.mocks.data.userPreferences({ imagePreviewMode: "dialog" });
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  const image = artifact({ id: documentId, title: "Trail.png" });
  const reading = context.mocks.deferred<void>();
  serveArtifactDirectory(context, [image]);
  context.mocks.api(artifactCatalogContract.get, async ({ respond }) => {
    await reading.promise;
    return respond(
      200,
      fileArtifactDetail(image, {
        filename: image.title,
        contentType: "image/png",
        fileId: "a0000000-0000-4000-a000-000000000012",
        url: "https://files.example.test/trail.png",
      }),
    );
  });
  await setupPage(page);
  click(await button("Trail.png"));

  const pending = await within(panel()).findByRole("complementary", {
    name: "Artifact",
  });
  expect(pending).toHaveAttribute("aria-busy", "true");
  reading.resolve();
  await expect(
    within(panel()).findByRole("group", { name: "Trail.png preview" }),
  ).resolves.toBeInTheDocument();
});

test("Deleting a file in the sidebar leaves a different preview open", async () => {
  await openArtifactsForDeletion();
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  await deleteReleaseFromSidebar();
  expect(query().get("pnl_artifactId")).toBe(share.id);
  expect(
    within(panel()).getByRole("heading", { name: "Review summary" }),
  ).toBeInTheDocument();
});

test("Deleting the previewed file in the sidebar closes its preview", async () => {
  await openArtifactsForDeletion();
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await deleteReleaseFromSidebar();
  expect(query().get("pnl_artifactId")).toBeNull();
  expect(screen.queryByText("Ship the build")).not.toBeInTheDocument();
});

test("Connecting a new service from the picker opens provider authorization beside the draft", async () => {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  const popup = context.mocks.browser.authWindow();
  Object.defineProperty(popup, "location", { value: { href: "about:blank" } });
  context.mocks.browser.open(popup);
  const destination = "https://notion.example.test/authorize";
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ params, respond }) => {
      return respond(200, {
        authorizationUrl:
          params.connectorSlug === "notion" ? destination : "about:blank",
        oauthAttemptId: crypto.randomUUID(),
      });
    },
  );
  await setupPage(page);
  await fill(await findComposerEditor(), "Keep my draft");
  click(await button("Add connector"));
  const dialog = await screen.findByRole("dialog", { name: "Add connector" });
  click(await findFastControl("button", "Connect Notion", dialog));
  await waitFor(() => {
    expect(popup.location.href).toBe(destination);
  });
  popup.close();
  expect(query().has("pnl_type")).toBeFalsy();
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Keep my draft",
  );
});

test("Workspace favorites preview a saved file and keep the chat in place", async () => {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  const saved = artifact({ id: documentId, title: "Saved review.txt" });
  serveArtifactDirectory(context, [saved, share], null, [saved.id]);
  const url = "https://files.example.test/saved.txt";
  context.mocks.api(artifactFavoritesContract.get, ({ respond }) => {
    return respond(200, {
      ...fileArtifactDetail(saved, {
        filename: saved.title,
        contentType: "text/plain",
        fileId: "a0000000-0000-4000-a000-000000000029",
        url,
      }),
      isOwner: true,
    });
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Saved review content");
  });
  await setupPage(page);
  await button(saved.title);
  click(await button("Filter"));
  click(await findFastControl("menuitem", "Favorites"));
  click(await button("Saved review.txt"));
  await expect(
    within(panel()).findByText("Saved review content"),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(threadPath);
  expect(query().get("sb_filter")).toBe("favorites");
});

test("A favorited shared conversation opens its saved link without leaving chat", async () => {
  const page = workspacePage(
    threadPath + "?sb_type=artifacts&sb_filter=favorites",
  );
  const saved = { ...share, title: "Team handoff" };
  serveArtifactDirectory(context, [saved], null, [saved.id]);
  context.mocks.api(artifactFavoritesContract.get, ({ respond }) => {
    return respond(200, {
      ...saved,
      kind: "shared-thread",
      sharedThreadId: shareId,
      sharedThread: { id: shareId },
      isOwner: true,
    });
  });
  await setupPage(page);
  click(await button("Team handoff"));
  await within(panel()).findByRole("heading", { name: "Team handoff" });
  const link = await findFastControl("link", "Open in a new tab", panel());
  expect(link).toHaveAttribute("target", "_blank");
  expect(link).toHaveAttribute("href", "/share/threads/" + shareId);
  expect(location.pathname).toBe(threadPath);
});

function mobilePage(path: string) {
  const page = workspacePage(path);
  context.mocks.browser.matchMedia(() => {
    return false;
  });
  return page;
}

function tab(name: string) {
  return findFastControl(
    "link",
    name,
    screen.getByRole("navigation", { name: "Main navigation" }),
  );
}

test("The mobile connector directory on Home does not route shortcuts to chats", async () => {
  await setupPage(mobilePage("/?sb_type=connectors"));
  const search = await screen.findByPlaceholderText("Search connectors");
  search.focus();
  expect(
    fireEvent.keyDown(search, {
      key: "ArrowDown",
      ctrlKey: true,
      shiftKey: true,
    }),
  ).toBeTruthy();
  expect(search).toHaveFocus();
  expect(location.pathname).toBe("/");
});

test("Mobile Add connector opens the shared picker with the directory search and returns to that list", async () => {
  await setupPage(mobilePage("/connectors/?keywords=git"));
  const search = await screen.findByPlaceholderText("Search connectors");
  expect(search).toHaveValue("git");
  click(await button("Add connector"));
  const picker = await screen.findByRole("dialog", { name: "Add connector" });
  expect(within(picker).getByRole("searchbox")).toHaveValue("git");
  click(await findFastControl("button", "Close", picker));
  await waitFor(() => {
    expect(picker).not.toBeInTheDocument();
  });
  expect(search).toHaveValue("git");
  expect(location.search).toBe("?sb_type=connectors&sb_search=git");
});

test("Mobile directory tabs replace the current panel and Back restores the filtered list", async () => {
  await setupPage(mobilePage("/connectors/?keywords=git"));
  const search = await screen.findByPlaceholderText("Search connectors");
  expect(search).toHaveValue("git");
  expect(location.pathname).toBe("/");
  await expect(tab("Connectors")).resolves.toHaveAttribute(
    "aria-current",
    "page",
  );
  click(await button("GitHub"));
  const manager = await screen.findByRole("dialog", {
    name: "Manage GitHub accounts",
  });
  fireEvent.keyDown(manager, { key: "Escape" });
  await waitFor(() => {
    expect(manager).not.toBeInTheDocument();
  });
  expect(location.search).toBe("?sb_type=connectors&sb_search=git");
  expect(search).toHaveValue("git");
  click(await tab("Devices"));
  await button("Spare Mac");
  expect(location.search).toBe("?sb_type=devices");
  await expect(tab("Devices")).resolves.toHaveAttribute("aria-current", "page");
  await fill(await screen.findByPlaceholderText("Search devices"), "Spare");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  history.back();
  await waitFor(() => {
    expect(location.search).toBe("?sb_type=devices&sb_search=Spare");
  });
  await expect(
    screen.findByPlaceholderText("Search devices"),
  ).resolves.toHaveValue("Spare");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await tab("Artifacts"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await expect(tab("Chats")).resolves.toHaveAttribute("href", "/");
  click(await tab("Chats"));
  await screen.findByText("Launch checklist");
  expect(location.search).toBe("");
  click(await button("New chat"));
  await findComposerEditor();
  expect(location.search).toBe("?compose=1");
});

test("A connector permissions bookmark returns to the mobile directory with its search", async () => {
  const page = mobilePage("/connectors?keywords=gm&connectorPermissions=gmail");
  memberPolicies(
    context,
    permissionMetadataFixture("gmail", "Gmail", ["create_filter"]),
    [],
  );
  await setupPage(page);
  const dialog = await screen.findByRole("dialog", {
    name: "Gmail permissions",
  });
  click(await findFastControl("button", "Cancel", dialog));
  await waitFor(() => {
    expect(location.pathname + location.search).toBe(
      "/?sb_type=connectors&sb_search=gm",
    );
  });
  await expect(
    screen.findByPlaceholderText("Search connectors"),
  ).resolves.toHaveValue("gm");
});

test("a saved directory bookmark keeps its filter and links in Skills mode", async () => {
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  const page = mobilePage("/workflows?q=sales&filter=private");
  await setupPage({
    ...page,
    featureSwitches: {
      ...page.featureSwitches,
      [FeatureSwitchKey.WorkflowAsSkills]: true,
    },
  });
  const link = await findFastControl("link", "Open Sales Research");
  expect(query().get("sb_type")).toBe("skills");
  expect(query().get("sb_search")).toBe("sales");
  expect(query().get("sb_filter")).toBe("private");
  expect(link).toHaveAttribute(
    "href",
    expect.stringContaining("pnl_workflowId=" + workflow.id),
  );
});

test("The Workflows bookmark opens the directory under Me and keeps the query across detail navigation", async () => {
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  await setupPage(mobilePage("/workflows?q=sales&filter=private"));
  const link = await findFastControl("link", "Open Sales Research");
  await expect(tab("Me")).resolves.toHaveAttribute("aria-current", "page");
  expect(query().get("sb_type")).toBe("workflows");
  expect(query().get("sb_filter")).toBe("private");
  click(link);
  await within(panel()).findByRole("heading", { name: "Sales Research" });
  expect(location.pathname).toBe("/");
  expect(query().get("pnl_workflowId")).toBe(workflow.id);
  click(await findFastControl("button", "Close", panel()));
  await waitFor(() => {
    expect(location.pathname + location.search).toBe(
      "/?sb_type=workflows&sb_search=sales&sb_filter=private",
    );
  });
  expect(query().get("sb_search")).toBe("sales");
  click(await findFastControl("link", "Back"));
  await waitFor(() => {
    expect(location.pathname).toBe("/me");
  });
  click(await findFastControl("link", "Workflows"));
  await findFastControl("link", "Open Sales Research");
  expect(location.search).toBe("?sb_type=workflows");
});

test("A collapsed desktop sidebar becomes the mobile device list without changing the desktop preference", async () => {
  const page = workspacePage("/devices");
  const viewport = context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage(page);
  expect(location.pathname).toBe("/");
  await fill(await screen.findByPlaceholderText("Search devices"), "Spare");
  click(await button("Hide sidebar"));
  await button("Show sidebar");
  act(() => {
    viewport.setMatches(false);
  });
  await expect(tab("Devices")).resolves.toHaveAttribute("aria-current", "page");
  expect((await button("Spare Mac")).closest("[inert]")).toBeNull();
  expect(queryFastControl("button", "Build Mac")).toBeNull();
  act(() => {
    viewport.setMatches((query) => {
      return query.includes("min-width");
    });
  });
  click(await button("Show sidebar"));
  await expect(
    screen.findByPlaceholderText("Search devices"),
  ).resolves.toHaveValue("Spare");
  click(await button("More options for Spare Mac"));
  click(await findFastControl("menuitem", "Rename"));
  await expect(
    screen.findByRole("textbox", { name: "Device name" }),
  ).resolves.toHaveValue("Spare Mac");
});

test("Manage workflows from Home reveals a collapsed sidebar without losing the draft", async () => {
  const page = workspacePage("/");
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  workflowOptions(context, [
    "sales-research",
    "leads",
    "costs",
    "notes",
    "review",
  ]);
  await setupPage({
    ...page,
    featureSwitches: {
      ...page.featureSwitches,
      [FeatureSwitchKey.SlashActions]: false,
    },
  });
  click(await button("Hide sidebar"));
  await button("Show sidebar");
  const editor = await findComposerEditor();
  await fill(editor, "Draft /");
  click(await button("Show 1 more"));
  click(await findFastControl("link", "Manage workflows"));
  await waitFor(() => {
    expect(location.search).toBe("?sb_type=workflows");
  });
  await findFastControl("link", "Open Sales Research");
  expect(editor).toHaveTextContent("Draft");
});

test("A prepared composer can switch to a directory and return to the chat list", async () => {
  await setupPage(mobilePage("/?prompt=Draft+a+launch+plan"));
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Draft a launch plan",
  );
  click(await tab("Devices"));
  await button("Build Mac");
  expect(location.search).toBe("?sb_type=devices");
  click(await tab("Chats"));
  await screen.findByText("Launch checklist");
  expect(location.search).toBe("");
});

test("Switching an artifact bookmark to shared chats replaces the file category and keeps the ordering", async () => {
  const page = mobilePage("/artifacts?category=document&direction=asc");
  const file = artifact({ id: documentId, title: "Release.txt" });
  serveArtifactDirectory(context, [{ ...file, category: "document" }, share]);
  await setupPage(page);
  await button("Release.txt");
  click(await button("Filter"));
  click(await findFastControl("menuitem", "Shared chat"));
  await button("Review summary");
  expect(query().has("sb_category")).toBeFalsy();
  expect(query().get("sb_direction")).toBe("asc");
});

test("An Artifacts bookmark previews a shared favorite through the favorites API", async () => {
  const favorite = artifact({ id: documentId, title: "Shared plan.txt" });
  const url = "https://files.example.test/shared-plan.txt";
  serveArtifactDirectory(context, [], null, [documentId]);
  context.mocks.api(artifactFavoritesContract.get, ({ respond }) => {
    return respond(200, {
      ...fileArtifactDetail(favorite, {
        filename: favorite.title,
        contentType: "text/plain",
        fileId: "a0000000-0000-4000-a000-000000000014",
        url,
      }),
      isOwner: false,
    });
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Our shared plan");
  });
  await setupPage(
    mobilePage(
      "/artifacts?collection=favorites&pnl_type=artifact&pnl_artifactSource=favorite&pnl_artifactId=" +
        documentId,
    ),
  );
  await within(panel()).findByText("Our shared plan");
  expect(query().get("pnl_artifactSource")).toBe("favorite");
});

test("A Computers deep link closes back to the filtered device directory", async () => {
  await setupPage(
    mobilePage("/computers?keywords=Build&remoteDevice=" + deviceId),
  );
  const dialog = await screen.findByRole("dialog", { name: "Build Mac" });
  click(await findFastControl("button", "Close", dialog));
  await waitFor(() => {
    expect(location.search).toBe("?sb_type=devices&sb_search=Build");
  });
  await expect(tab("Devices")).resolves.toHaveAttribute("aria-current", "page");
  await button("Build Mac");
  expect(queryFastControl("button", "Spare Mac")).toBeNull();
});

test("Closing a device outside the filtered directory returns focus to search", async () => {
  const user = userEvent.setup();
  await setupPage(
    mobilePage("/computers?keywords=Spare&remoteDevice=" + deviceId),
  );
  const dialog = await screen.findByRole("dialog", { name: "Build Mac" });
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(screen.getByPlaceholderText("Search devices")).toHaveFocus();
  });
  await button("Spare Mac");
});

test("The next panel visit recovers an interrupted save and restores both tabs on reload", async () => {
  const page = workspacePage(threadPath + "?sb_type=devices");
  const firstTab = createTestRuntime(context, {
    preserveStorageOnDispose: true,
  });
  const resume = blockDirectoryStorage("readwrite", "okou-panel-tabs");
  await setupPage({ ...page, context: firstTab });
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  await resume();
  click(await button("Artifact"));
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  // Closing a third tab confirms the earlier visits have committed before reload.
  click(await button("Close Review summary"));
  await waitFor(() => {
    expect(queryFastControl("tab", "Review summary", panel())).toBeNull();
  });
  const path = location.pathname + location.search;
  firstTab.dispose();
  cleanup();

  await setupPage({ ...page, path });
  await expect(
    findFastControl("tab", "Release.txt", panel()),
  ).resolves.toHaveAttribute("aria-selected", "true");
  click(await findFastControl("tab", "Spare Mac", panel()));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
});

test("A slow preview leaves its tab usable and does not delay the next panel", async () => {
  const page = workspacePage(threadPath + "?sb_type=devices");
  const preview = context.mocks.deferred<void>();
  serveWorkspaceArtifacts(preview.promise);
  await setupPage(page);
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByRole("complementary", {
    name: "Artifact",
    busy: true,
  });
  const tab = await findFastControl("tab", "Release.txt", panel());
  expect(tab).toHaveAttribute("aria-selected", "true");
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  const active = await findFastControl("tab", "Review summary", panel());
  expect(active).toHaveAttribute("aria-selected", "true");
  expect(tab).toHaveAttribute("aria-selected", "false");
  preview.resolve();
  click(tab);
  await within(panel()).findByText("Ship the build");
  expect(tab).toHaveAttribute("aria-selected", "true");
  expect(active).toHaveAttribute("aria-selected", "false");
});

test("Opening two artifacts keeps their own URLs, order and close actions", async () => {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  const plans = artifact({
    id: "a0000000-0000-4000-a000-000000000005",
    title: "Plans.txt",
  });
  const release = artifact({ id: documentId, title: "Release.txt" });
  serveArtifactDirectory(context, [release, plans]);
  context.mocks.api(artifactCatalogContract.get, ({ respond, params }) => {
    const second = params.artifactId === plans.id;
    const item = second ? plans : release;
    return respond(
      200,
      fileArtifactDetail(item, {
        filename: item.title,
        contentType: "text/plain",
        fileId: second
          ? "a0000000-0000-4000-a000-000000000013"
          : "a0000000-0000-4000-a000-000000000012",
        url: second
          ? "https://files.example.test/plans.txt"
          : "https://files.example.test/release.txt",
      }),
    );
  });
  context.mocks.http.get("https://files.example.test/plans.txt", () => {
    return HttpResponse.text("Review the plan");
  });
  await setupPage(page);
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  click(await button("Plans.txt"));
  await within(panel()).findByText("Review the plan");
  expect(query().get("pnl_artifactId")).toBe(plans.id);
  const user = userEvent.setup();
  const releaseTab = await findFastControl("tab", "Release.txt", panel());
  (await findFastControl("tab", "Plans.txt", panel())).focus();
  await user.keyboard("{ArrowLeft}{Enter}");
  await within(panel()).findByText("Ship the build");
  expect(releaseTab).toHaveFocus();
  expect(query().getAll("pnl_artifactId")).toStrictEqual([documentId]);
  expect(within(panel()).queryByText("Review the plan")).toBeNull();
  await findFastControl("tab", "Plans.txt", panel());
  window.history.back();
  await within(panel()).findByText("Review the plan");
  expect(
    queryAllByRoleFast("tab", panel()).map((tab) => {
      return tab.getAttribute("aria-label");
    }),
  ).toStrictEqual(["Release.txt", "Plans.txt"]);
  click(await button("Close Release.txt"));
  await waitFor(() => {
    expect(within(panel()).queryByRole("tablist")).toBeNull();
  });
  expect(query().get("pnl_artifactId")).toBe(plans.id);
  expect(query().get("sb_type")).toBe("artifacts");
});

test("Command-Shift brackets switch the main tab while two panels stay open", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  desktop();
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await findFastControl("tab", "Review summary", panel());
  click(await button("New tab"));
  await findFastControl("tab", "Home");

  fireEvent.keyDown(await findFastControl("tab", "Release.txt", panel()), {
    key: "{",
    metaKey: true,
    shiftKey: true,
  });
  await waitFor(() => {
    expect(location.pathname).toBe(threadPath);
  });
  expect(query().get("pnl_artifactId")).toBe(documentId);
  expect(query().get("sb_type")).toBe("artifacts");
  expect(queryFastControl("tab", "Release.txt", panel())).toHaveAttribute(
    "aria-selected",
    "true",
  );
});

test("Command-Option brackets switch panels and Command-Shift-W closes only the active panel in Desktop", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  desktop();
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  const editor = await findComposerEditor();
  await fill(editor, "Keep this draft");
  editor.focus();
  fireEvent.keyDown(editor, {
    key: "“",
    code: "BracketLeft",
    metaKey: true,
    altKey: true,
  });
  await within(panel()).findByRole("heading", { name: "Review summary" });
  fireEvent.keyDown(editor, {
    key: "‘",
    code: "BracketRight",
    metaKey: true,
    altKey: true,
  });
  await within(panel()).findByText("Ship the build");
  fireEvent.keyDown(editor, { key: "W", metaKey: true, shiftKey: true });
  await within(panel()).findByRole("heading", { name: "Review summary" });
  expect(editor).toHaveFocus();
  expect(editor).toHaveTextContent("Keep this draft");
  expect(location.pathname).toBe(threadPath);
  click(await button("Undo"));
  await within(panel()).findByText("Ship the build");
});

test("The panel close shortcut names the open skill and Undo restores it", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  desktop();
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  await openWorkspace(threadPath + "?sb_type=workflows");
  click(await findFastControl("link", "Open Sales Research"));
  await within(panel()).findByRole("heading", { name: "Sales Research" });
  fireEvent.keyDown(document, { key: "W", metaKey: true, shiftKey: true });
  await expect(
    screen.findByText("Closed Sales Research"),
  ).resolves.toBeInTheDocument();
  click(await button("Undo"));
  await within(panel()).findByRole("heading", { name: "Sales Research" });
  expect(query().get("pnl_workflowId")).toBe(workflow.id);
});

test("Only the standalone app takes the close shortcut for a visible panel", async () => {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  const media = context.mocks.browser.matchMedia((query) => {
    return query.includes("min-width");
  });
  await setupPage(page);
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  const close = { key: "W", ctrlKey: true, shiftKey: true };
  expect(fireEvent.keyDown(document, close)).toBeTruthy();
  act(() => {
    media.setMatches((query) => {
      return (
        query.includes("min-width") || query === "(display-mode: standalone)"
      );
    });
  });
  click(await button("Toggle right panel"));
  await button("Panel tabs");
  expect(fireEvent.keyDown(document, close)).toBeTruthy();
  click(await button("Toggle right panel"));
  await within(panel()).findByText("Ship the build");
  expect(fireEvent.keyDown(document, close)).toBeFalsy();
  await screen.findByText("Closed Release.txt");
  expect(query().has("pnl_type")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
});

test("Saved panel shortcuts still cycle panels and open the ends of the folded list", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  desktop();
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  context.mocks.data.userPreferences({
    locale: "en-US",
    timezone: "UTC",
    shortcuts: {
      mac: { switchToPreviousPanel: "mod+shift+]", switchToNextPanel: "mod+j" },
    },
  });
  await setupPage(page);
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  click(await button("Device"));
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Build Mac"));
  await findFastControl("button", "Dashboard", panel());
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await findFastControl("tab", "Build Mac", panel());
  expect(queryFastControl("tab", "Spare Mac", panel())).toBeNull();
  await expect(
    findFastControl("tab", "Release.txt", panel()),
  ).resolves.toHaveAttribute("aria-selected", "true");

  const previous = { key: "}", metaKey: true, shiftKey: true };
  const next = { key: "j", metaKey: true };
  const editor = await findComposerEditor();
  await fill(editor, "Keep this draft");
  editor.focus();
  fireEvent.keyDown(editor, previous);
  await waitFor(() => {
    expect(queryFastControl("tab", "Build Mac", panel())).toHaveAttribute(
      "aria-selected",
      "true",
    );
  });
  expect(editor).toHaveFocus();
  fireEvent.keyDown(editor, next);
  await within(panel()).findByText("Ship the build");

  click(await button("Toggle right panel"));
  await expect(button("Panel tabs")).resolves.toHaveTextContent("3");
  fireEvent.keyDown(document, previous);
  await within(panel()).findByRole("heading", { name: "Review summary" });
  expect(query().has("pnl_collapsed")).toBeFalsy();
  click(await button("Toggle right panel"));
  await expect(button("Panel tabs")).resolves.toHaveTextContent("3");
  fireEvent.keyDown(document, next);
  await within(panel()).findByText("Ship the build");
  expect(query().has("pnl_collapsed")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
  expect(query().get("sb_type")).toBe("artifacts");
  expect(editor).toHaveTextContent("Keep this draft");

  fireEvent.keyDown(document, next);
  await within(panel()).findByRole("heading", { name: "Review summary" });
  fireEvent.keyDown(document, previous);
  await within(panel()).findByText("Ship the build");
});

test("Keyboard edits can move a tab shortcut to panels and update help immediately", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  desktop();
  await openWorkspace(threadPath + "?sb_type=devices&settings=shortcuts");
  const settings = await screen.findByRole("dialog");
  const view = within(settings);
  const previous = await view.findByText("Previous tab");
  expect(view.getByText("Previous panel").closest("button")).toHaveTextContent(
    "⌘⌥[",
  );
  expect(previous.closest("button")).toHaveTextContent("⌘⇧[");
  expect(view.getByText("Next tab").closest("button")).toHaveTextContent("⌘⇧]");

  click(previous);
  const recorder = await screen.findByRole("textbox", {
    name: "Press a new shortcut",
  });
  fireEvent.keyDown(recorder, {
    key: "‘",
    code: "BracketRight",
    metaKey: true,
    altKey: true,
  });
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Next panel",
  );
  const left = { key: "{", metaKey: true, shiftKey: true };
  const right = { key: "}", metaKey: true, shiftKey: true };
  fireEvent.keyDown(recorder, right);
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Next tab",
  );
  await expect(button("Save")).resolves.toBeDisabled();
  const user = userEvent.setup({ delay: null });
  await user.keyboard("{Meta>}j{/Meta}");
  click(await button("Save"));
  await view.findByLabelText(/Reset Previous tab/);
  click(view.getByText("Next panel"));
  fireEvent.keyDown(
    await screen.findByRole("textbox", { name: "Press a new shortcut" }),
    left,
  );
  click(await button("Save"));
  click(await view.findByLabelText(/Reset Next panel to ⌘⌥\]/));
  await waitFor(() => {
    expect(view.getByText("Next panel").closest("button")).toHaveTextContent(
      "⌘⌥]",
    );
  });
  click(view.getByText("Next tab"));
  click(await button("Remove shortcut"));
  await view.findByLabelText(/Reset Next tab/);
  click(await findFastControl("button", "Close", settings));
  await waitFor(() => {
    expect(settings).not.toBeVisible();
  });

  click(await button("New tab"));
  await findFastControl("tab", "Home");
  expect(fireEvent.keyDown(document, left)).toBeTruthy();
  expect(fireEvent.keyDown(document, right)).toBeTruthy();
  await user.keyboard("{Meta>}j{/Meta}");
  await waitFor(() => {
    expect(location.pathname).toBe(threadPath);
  });
  fireEvent.keyDown(document.body, { key: "?", shiftKey: true });
  const help = within(
    await screen.findByRole("dialog", { name: "Keyboard Shortcuts" }),
  );
  expect(help.getByText("Previous tab").parentElement).toHaveTextContent("⌘j");
  expect(help.queryByText("Next tab")).toBeNull();
  expect(help.getByText("Next panel").parentElement).toHaveTextContent("⌘⌥]");
  expect(
    help.getByText("Close current panel tab").parentElement,
  ).toHaveTextContent("⌘⇧w");
});

test("Ctrl-Shift-] leaves the folded panel alone and switches tabs after help closes", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  click(await button("Spare Mac"));
  const heading = await within(panel()).findByRole("heading", {
    name: "Spare Mac",
  });
  click(await button("Toggle right panel"));
  await button("Panel tabs");
  expect(heading).not.toBeVisible();
  click(await button("New tab"));
  await findFastControl("tab", "Home");
  fireEvent.keyDown(document.body, { key: "?", shiftKey: true });
  const help = await screen.findByRole("dialog", {
    name: "Keyboard Shortcuts",
  });
  expect(
    within(help).getByText("Previous tab").parentElement,
  ).toHaveTextContent("CtrlShift[");
  expect(within(help).getByText("Next tab").parentElement).toHaveTextContent(
    "CtrlShift]",
  );
  const next = { key: "]", ctrlKey: true, shiftKey: true };
  expect(fireEvent.keyDown(help, next)).toBeTruthy();
  const user = userEvent.setup();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(help).not.toBeInTheDocument();
  });
  fireEvent.keyDown(document.body, next);
  await waitFor(() => {
    expect(location.pathname).toBe(threadPath);
  });
  expect(query().get("pnl_collapsed")).toBe("1");
  expect(heading).not.toBeVisible();
  fireEvent.keyDown(document.body, next);
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
});

test("The folded picker lists recent resources first and returns focus on Escape", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  click(await button("Device"));
  click(await button("Build Mac"));
  await findFastControl("button", "Dashboard", panel());
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Toggle right panel"));
  await button("Panel tabs");
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  click(await findFastControl("tab", "Spare Mac", panel()));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  expect(query().has("pnl_collapsed")).toBeFalsy();
  expect(query().get("sb_type")).toBe("artifacts");
  await findFastControl("tab", "Release.txt", panel());
  click(await button("Toggle right panel"));
  const trigger = await button("Panel tabs");
  const user = userEvent.setup();
  trigger.focus();
  await user.keyboard("{Enter}");
  const picker = await screen.findByRole("dialog", { name: "Panel tabs" });
  expect(
    queryAllByRoleFast("button", picker)
      .filter((item) => {
        return item.hasAttribute("aria-current");
      })
      .map((item) => {
        return item.textContent;
      }),
  ).toStrictEqual(["Spare Mac", "Release.txt", "Review summary"]);
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
  click(trigger);
  const menu = await screen.findByRole("dialog", { name: "Panel tabs" });
  await expect(
    findFastControl("button", "Spare Mac", menu),
  ).resolves.toHaveAttribute("aria-current", "true");
  click(await findFastControl("button", "Release.txt", menu));
  expect(query().get("pnl_artifactId")).toBe(documentId);
  expect(query().has("pnl_collapsed")).toBeFalsy();
});

test("Undo restores the closed tab in its original position", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  click(await button("Close Spare Mac"));
  await waitFor(() => {
    expect(within(panel()).queryByRole("tablist")).toBeNull();
  });
  const undo = await button("Undo");
  click(undo);
  const rail = await within(panel()).findByRole("tablist", {
    name: "Panel tabs",
  });
  expect(
    queryAllByRoleFast("tab", rail).map((tab) => {
      return tab.getAttribute("aria-label");
    }),
  ).toStrictEqual(["Spare Mac", "Release.txt"]);
  expect(query().get("pnl_artifactId")).toBe(documentId);
  click(await button("Close Release.txt"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  // The second action must still be available after the first one leaves.
  await waitFor(() => {
    expect(undo).not.toBeInTheDocument();
  });
  await expect(
    screen.findByText("Closed Release.txt"),
  ).resolves.toBeInTheDocument();
  click(await button("Undo"));
  await within(panel()).findByText("Ship the build");
  expect(query().get("pnl_artifactId")).toBe(documentId);
});

test("Closing the current tab reveals its neighbor without bringing the closed file back", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  click(await button("Close Release.txt"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  expect(query().get("sb_type")).toBe("artifacts");
  const firstNotice = await screen.findByText("Closed Release.txt");
  click(await button("Toggle right panel"));
  click(await button("Panel tabs"));
  const menu = await screen.findByRole("dialog", { name: "Panel tabs" });
  await findFastControl("button", "Spare Mac", menu);
  expect(queryFastControl("button", "Release.txt", menu)).toBeNull();
  click(await findFastControl("button", "Close Spare Mac", menu));
  await waitFor(() => {
    expect(query().has("pnl_type")).toBeFalsy();
  });
  expect(query().get("sb_type")).toBe("artifacts");
  await waitFor(() => {
    expect(firstNotice).not.toBeInTheDocument();
  });
  await expect(
    screen.findByText("Closed Spare Mac"),
  ).resolves.toBeInTheDocument();
  await expect(button("Undo")).resolves.toBeInTheDocument();
});

test("One open item leaves the panel without a tab row, and full screen returns to it", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  expect(within(panel()).queryByRole("tablist")).toBeNull();
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  await within(panel()).findByRole("tablist", { name: "Panel tabs" });

  const enter = await findFastControl("button", "Enter fullscreen", panel());
  enter.focus();
  click(enter);
  const exit = await findFastControl("button", "Exit fullscreen", panel());
  expect(exit).toHaveFocus();
  expect(within(panel()).queryByRole("tablist")).toBeNull();
  // The other items stay reachable while one fills the window.
  click(await findFastControl("button", "Panel tabs", panel()));
  const menu = await screen.findByRole("dialog", { name: "Panel tabs" });
  await findFastControl("button", "Review summary", menu);
  await userEvent.keyboard("{Escape}");
  click(await findFastControl("button", "Exit fullscreen", panel()));
  const row = await within(panel()).findByRole("tablist", {
    name: "Panel tabs",
  });
  expect(queryAllByRoleFast("tab", row)).toHaveLength(2);
});

test("The panel opens a computer from its own menu beside the current file", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  click(await findFastControl("button", "Open in the right panel", panel()));
  await findFastControl("menuitem", "Cloud browser");
  await findFastControl("menuitem", "Artifacts");
  await waitFor(() => {
    click(
      queryAllByRoleFast("menuitem").find((item) => {
        return item.textContent?.includes("Build Mac");
      })!,
    );
  });
  await findFastControl("button", "Dashboard", panel());
  const row = await within(panel()).findByRole("tablist", {
    name: "Panel tabs",
  });
  expect(
    queryAllByRoleFast("tab", row).map((tab) => {
      return tab.getAttribute("aria-label");
    }),
  ).toStrictEqual(["Release.txt", "Build Mac"]);
  expect(query().get("sb_type")).toBe("artifacts");
});

test("A tab's menu closes every other tab and shows the one it belongs to", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  click(await button("Device"));
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  fireEvent.contextMenu(await findFastControl("tab", "Spare Mac", panel()));
  click(await findFastControl("menuitem", "Close other tabs"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  await waitFor(() => {
    expect(within(panel()).queryByRole("tablist")).toBeNull();
  });
  click(await button("Toggle right panel"));
  await expect(button("Panel tabs")).resolves.toHaveTextContent("1");
});

test("a saved side chat is available only while another conversation is primary", async () => {
  await openWorkspace(threadPath + "?pnl_type=chat&pnl_threadId=" + other.id);
  await within(panel()).findByText("Pending review", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  click(await findFastControl("link", "Pending review"));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + other.id);
  });
  click(await button("Device"));
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Toggle right panel"));
  click(await button("Panel tabs"));
  const menu = await screen.findByRole("dialog", { name: "Panel tabs" });
  await findFastControl("button", "Spare Mac", menu);
  expect(queryFastControl("button", "Pending review", menu)).toBeNull();
  await userEvent.keyboard("{Escape}");
  click(await button("Okou"));
  click(await findFastControl("link", "Launch checklist"));
  await waitFor(() => {
    expect(location.pathname).toBe(threadPath);
  });
  click(await button("Panel tabs"));
  click(
    await findFastControl(
      "button",
      "Pending review",
      await screen.findByRole("dialog", { name: "Panel tabs" }),
    ),
  );
  await within(panel()).findByText("Pending review", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
});

test("closing two panel tabs in succession skips the just-removed neighbor", async () => {
  // Simultaneous timestamps must preserve opening order, including after a close.
  mockNow(now(), context.signal);
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Review summary"));
  await within(panel()).findByRole("heading", { name: "Review summary" });
  click(await button("Device"));
  click(await button("Spare Mac"));
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(await button("Artifact"));
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");
  click(await findFastControl("tab", "Spare Mac", panel()));
  const closeFile = await button("Close Release.txt");
  const closeDevice = await button("Close Spare Mac");
  const strip = within(panel()).getByRole("tablist", { name: "Panel tabs" });
  expect(
    queryAllByRoleFast("tab", strip).map((item) => {
      return item.getAttribute("aria-label");
    }),
  ).toStrictEqual(["Review summary", "Spare Mac", "Release.txt"]);
  click(closeFile);
  click(closeDevice);
  await within(panel()).findByRole("heading", { name: "Review summary" });
  expect(query().get("pnl_type")).toBe("sharedThread");
});

test("an unrelated device update preserves a pending rename while details are open", async () => {
  const backup = {
    id: crypto.randomUUID(),
    displayName: "Backup Mac",
    accessAllowed: false,
    accessExpiresAt: null,
    connections: [],
  };
  await setupPage(
    workspacePage(
      threadPath + "?sb_type=devices&pnl_type=node&pnl_deviceId=" + spareId,
      true,
      [backup],
    ),
  );
  await within(panel()).findByRole("heading", { name: "Spare Mac" });
  click(
    await findFastControl(
      "button",
      "More options for Spare Mac",
      screen.getByRole("complementary"),
    ),
  );
  click(await findFastControl("menuitem", "Rename"));
  const dialog = await screen.findByRole("dialog", { name: "Rename device" });
  await fill(within(dialog).getByRole("textbox"), "Working name");
  await waitFor(() => {
    return expect(
      context.mocks.ably.hasSubscription("remoteDevicesChanged"),
    ).toBeTruthy();
  });
  backup.displayName = "New build machine";
  context.mocks.ably.trigger("remoteDevicesChanged");
  await screen.findByText("New build machine");
  expect(
    within(screen.getByRole("dialog", { name: "Rename device" })).getByRole(
      "textbox",
    ),
  ).toHaveValue("Working name");
});

test("the updates filter reports unavailable releases instead of an empty directory", async () => {
  const page = workspacePage(threadPath + "?sb_type=devices&sb_filter=updates");
  const release = context.mocks.deferred<void>();
  context.mocks.api(remoteDevicesContract.releases, async ({ respond }) => {
    await release.promise;
    return respond(500, {
      error: { code: "INTERNAL_SERVER_ERROR", message: "Unavailable" },
    });
  });
  await setupPage(page);
  const sidebar = within(screen.getByRole("complementary"));
  await sidebar.findByPlaceholderText("Search devices");
  expect(sidebar.queryByText("No results")).toBeNull();
  release.resolve();
  await sidebar.findByText("Unavailable");
});

test("renaming the first GitHub account refreshes the directory label without local sync", async () => {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  const account = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "github" },
    { id: connectionId, displayName: "Work", isDefault: true },
  );
  mockSavedConnectorAccounts(context, () => {
    return [account];
  });
  context.mocks.api(
    chatConnectorAccessContract.memberOverview,
    ({ respond }) => {
      return respond(200, [
        {
          target: account.target,
          label: "GitHub",
          icon: {
            url: "https://example.com/icon.svg",
            invertInDarkMode: false,
          },
          hasPermissions: false,
          accounts: [
            {
              connectionId,
              displayName: account.displayName,
              authMethod: "oauth",
              externalEmail: null,
              externalId: null,
              externalUsername: "alex-dev",
              enabled: true,
            },
          ],
        },
      ]);
    },
  );
  context.mocks.api(connectorAccountsContract.rename, ({ body, respond }) => {
    account.displayName = body.displayName;
    return respond(200, account);
  });
  mockGatedConnectorSync(context);
  await setupPage(page);
  const row = await button("GitHub");
  await within(row).findByText("Work");
  click(row);
  const group = await screen.findByRole("group", { name: "Work" });
  click(await findFastControl("button", "Account actions", group));
  click(await findFastControl("menuitem", "Rename"));
  const field = await screen.findByRole("textbox", { name: "Account name" });
  await fill(field, "Research");
  await userEvent.keyboard("{Enter}");
  await screen.findByRole("group", { name: "Research" });
  const manager = screen.getByRole("dialog", {
    name: "Manage GitHub accounts",
  });
  fireEvent.keyDown(manager, { key: "Escape" });
  await waitFor(() => {
    expect(manager).not.toBeInTheDocument();
  });
  await waitFor(() => {
    expect(queryFastControl("button", "GitHub")).toHaveTextContent("Research");
  });
});

test("adding a connector account from the sidebar finishes after opening a new chat", async () => {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  const old = connectorAccountFixture(
    { kind: "builtin", connectorSlug: "notion" },
    { isDefault: true },
  );
  const added = connectorAccountFixture(old.target, { isDefault: false });
  const attempt = crypto.randomUUID();
  const completed = mockOAuthCompletions(context);
  mockSavedConnectorAccounts(context, () => {
    return completed.has(attempt) ? [old, added] : [old];
  });
  context.mocks.api(connectorAccountsContract.connection, ({ respond }) => {
    return respond(200, added);
  });
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  context.mocks.browser.open(popup);
  const authorizationUrl = "https://notion.example.test/authorize";
  context.mocks.api(builtinConnectorOauthStartContract.start, ({ respond }) => {
    return respond(200, { authorizationUrl, oauthAttemptId: attempt });
  });
  await setupPage(page);
  click(await button("More options for Notion"));
  click(await findFastControl("menuitem", "Add account"));
  await waitFor(() => {
    return expect(popup.location.href).toBe(authorizationUrl);
  });
  click(await findFastControl("link", /^New chat/));
  await waitFor(() => {
    return expect(location.pathname).toBe("/");
  });
  completed.set(attempt, added.id);
  context.mocks.ably.trigger("connector:changed", { connectorSlug: "notion" });
  await expect(
    screen.findByRole("dialog", { name: "Name your Notion account" }),
  ).resolves.toBeInTheDocument();
});

test("chat metadata refresh keeps the second page of artifacts available", async () => {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  const stream = installChatListStream(context, {
    caseId: 921,
    snapshot: [first, next, other],
  });
  serveArtifactDirectory(
    context,
    acrossPages(
      artifact({ title: "Newest.txt" }),
      artifact({ id: share.id, title: "Earlier.txt" }),
    ),
  );
  await setupPage(page);
  click(await button("Load more"));
  await button("Earlier.txt");
  stream.setEvents([
    chatListEvent(921, 2, "renamed", first.id, {
      title: "Revised launch checklist",
    }),
  ]);
  context.mocks.ably.trigger("threadListChanged");
  await screen.findByText("Revised launch checklist", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await expect(button("Earlier.txt")).resolves.toBeInTheDocument();
});

test("Fullscreen artifact panel aligns with the Mac titlebar and clears traffic lights horizontally", async () => {
  desktop();
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");

  const sheet = document.createElement("style");
  sheet.textContent =
    ":root { --sat: 46px; }\n" +
    fullscreenStyles
      .replaceAll(/max\(1rem,\s*env\(titlebar-area-x,[^)]+\)\)/gu, "86px")
      .replaceAll(/env\(titlebar-area-height,[^)]+\)/gu, "46px")
      .replaceAll(/env\(safe-area-inset-\w+,[^)]+\)/gu, "0px");
  document.head.append(sheet);
  context.signal.addEventListener(
    "abort",
    () => {
      sheet.remove();
    },
    { once: true },
  );
  document.documentElement.dataset.macTitlebar = "";
  try {
    const enter = await findFastControl("button", "Enter fullscreen", panel());
    click(enter);
    await findFastControl("button", "Exit fullscreen", panel());
    const surface = panel().querySelector<HTMLElement>(
      "[data-panel-fullscreen]",
    );
    const header = surface?.querySelector<HTMLElement>(
      '[data-slot="panel-header"]',
    );
    const controls = panel().querySelector<HTMLElement>(
      "[data-panel-controls]",
    );
    expect(surface).not.toBeNull();
    expect(header).not.toBeNull();
    expect(controls).not.toBeNull();
    expect(getComputedStyle(surface!).paddingTop || "0px").toBe("0px");
    expect(getComputedStyle(header!).paddingLeft || "0px").toBe("86px");
    expect(getComputedStyle(controls!).top || "0px").toBe("0px");
  } finally {
    delete document.documentElement.dataset.macTitlebar;
  }
});

test("Fullscreen artifact panel preserves top safe-area inset outside the Mac titlebar", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");

  const sheet = document.createElement("style");
  sheet.textContent =
    ":root { --sat: 46px; }\n" +
    fullscreenStyles
      .replaceAll(/max\(1rem,\s*env\(titlebar-area-x,[^)]+\)\)/gu, "86px")
      .replaceAll(/env\(titlebar-area-height,[^)]+\)/gu, "46px")
      .replaceAll(/env\(safe-area-inset-\w+,[^)]+\)/gu, "0px");
  document.head.append(sheet);
  context.signal.addEventListener(
    "abort",
    () => {
      sheet.remove();
    },
    { once: true },
  );
  click(await findFastControl("button", "Enter fullscreen", panel()));
  await findFastControl("button", "Exit fullscreen", panel());
  const surface = panel().querySelector<HTMLElement>("[data-panel-fullscreen]");
  const controls = panel().querySelector<HTMLElement>("[data-panel-controls]");
  expect(surface).not.toBeNull();
  expect(controls).not.toBeNull();
  expect(getComputedStyle(surface!).paddingTop).toBe("46px");
  expect(getComputedStyle(controls!).top).toBe("46px");
});

test("Mod+Alt+E toggles panel fullscreen from the composer, respects ownership, and updates from Settings", async () => {
  context.mocks.browser.userAgent(
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)",
  );
  desktop();
  await openWorkspace(threadPath + "?sb_type=artifacts");
  click(await button("Release.txt"));
  await within(panel()).findByText("Ship the build");

  const enter = await findFastControl("button", "Enter fullscreen", panel());
  expect(enter).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+Alt+E Control+Alt+E",
  );

  // macOS Option+E can emit a dead-key / accent character while keeping Code KeyE.
  const composer = await findComposerEditor();
  composer.focus();
  fireEvent.keyDown(composer, {
    key: "´",
    code: "KeyE",
    metaKey: true,
    altKey: true,
  });
  await findFastControl("button", "Exit fullscreen", panel());
  expect(panel().querySelector("[data-panel-fullscreen]")).not.toBeNull();

  // Pressing again restores the split panel.
  fireEvent.keyDown(document.body, {
    key: "´",
    code: "KeyE",
    metaKey: true,
    altKey: true,
  });
  await findFastControl("button", "Enter fullscreen", panel());
  expect(panel().querySelector("[data-panel-fullscreen]")).toBeNull();

  // Keyboard help lists the active panel fullscreen binding.
  fireEvent.keyDown(document.body, { key: "?", shiftKey: true });
  const help = within(
    await screen.findByRole("dialog", { name: "Keyboard Shortcuts" }),
  );
  expect(
    help.getByText("Toggle panel fullscreen").parentElement,
  ).toHaveTextContent("⌘⌥e");
  // An open dialog prevents the shortcut from toggling the panel behind it.
  fireEvent.keyDown(document.body, {
    key: "e",
    code: "KeyE",
    metaKey: true,
    altKey: true,
  });
  expect(panel().querySelector("[data-panel-fullscreen]")).toBeNull();
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(
      screen.queryByRole("dialog", { name: "Keyboard Shortcuts" }),
    ).toBeNull();
  });

  // A collapsed panel or non-fullscreen panel ignores the shortcut.
  click(await button("Toggle right panel"));
  fireEvent.keyDown(document.body, {
    key: "e",
    code: "KeyE",
    metaKey: true,
    altKey: true,
  });
  expect(panel().querySelector("[data-panel-fullscreen]")).toBeNull();
});

test("Agents and Devices share the Device tab with independent searches", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  const agentsSearch = await screen.findByPlaceholderText("Search sessions");
  const devicesSearch = await screen.findByPlaceholderText("Search devices");
  await button("Build Mac");
  await button("Spare Mac");

  await fill(agentsSearch, "alpha");
  expect(query().has("sb_search")).toBeFalsy();
  expect(devicesSearch).toHaveValue("");
  await expect(button("Build Mac")).resolves.toBeInTheDocument();
  await expect(button("Spare Mac")).resolves.toBeInTheDocument();

  await fill(devicesSearch, "Spare");
  expect(query().get("sb_search")).toBe("Spare");
  expect(agentsSearch).toHaveValue("alpha");
  await waitFor(() => {
    expect(queryFastControl("button", "Build Mac")).toBeNull();
  });
  await expect(button("Spare Mac")).resolves.toBeInTheDocument();
});

test("Sidebar search shortcut cycles between session search and device search", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  const agentsSearch = await screen.findByPlaceholderText("Search sessions");
  const devicesSearch = await screen.findByPlaceholderText("Search devices");
  const agentsSection = agentsSearch.closest("[data-sidebar-agents]")!;
  const devicesSection = devicesSearch.closest("[data-sidebar-devices]")!;
  const shortcutBadge = (container: Element) => {
    return container.querySelector("[data-sidebar-search-shortcut]");
  };

  // Default: shortcut hint targets Search sessions first.
  expect(agentsSearch).toHaveAttribute("aria-keyshortcuts", "Meta+K Control+K");
  expect(shortcutBadge(agentsSection)).toBeInTheDocument();
  expect(devicesSearch).not.toHaveAttribute("aria-keyshortcuts");
  expect(shortcutBadge(devicesSection)).toBeNull();

  // First Ctrl+K focuses Search sessions and moves the hint to Search devices.
  fireEvent.keyDown(document, { key: "k", ctrlKey: true });
  await waitFor(() => {
    expect(agentsSearch).toHaveFocus();
  });
  expect(agentsSearch).not.toHaveAttribute("aria-keyshortcuts");
  expect(shortcutBadge(agentsSection)).toBeNull();
  expect(devicesSearch).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+K Control+K",
  );
  expect(shortcutBadge(devicesSection)).toBeInTheDocument();

  // Second Ctrl+K focuses Search devices and returns the hint to Search sessions.
  fireEvent.keyDown(document, { key: "k", ctrlKey: true });
  await waitFor(() => {
    expect(devicesSearch).toHaveFocus();
  });
  expect(agentsSearch).toHaveAttribute("aria-keyshortcuts", "Meta+K Control+K");
  expect(shortcutBadge(agentsSection)).toBeInTheDocument();
  expect(devicesSearch).not.toHaveAttribute("aria-keyshortcuts");
  expect(shortcutBadge(devicesSection)).toBeNull();

  // Third Ctrl+K cycles back to Search sessions.
  fireEvent.keyDown(document, { key: "k", ctrlKey: true });
  await waitFor(() => {
    expect(agentsSearch).toHaveFocus();
  });
  expect(shortcutBadge(devicesSection)).toBeInTheDocument();

  // Blurring Search sessions returns the hint to Search sessions, and non-empty text hides the badge.
  agentsSearch.blur();
  await waitFor(() => {
    expect(shortcutBadge(agentsSection)).toBeInTheDocument();
  });
  expect(shortcutBadge(devicesSection)).toBeNull();
  await fill(agentsSearch, "alpha");
  agentsSearch.blur();
  await waitFor(() => {
    expect(shortcutBadge(devicesSection)).toBeNull();
  });
  expect(shortcutBadge(agentsSection)).toBeNull();
  await fill(agentsSearch, "");
  agentsSearch.blur();
  await waitFor(() => {
    expect(shortcutBadge(agentsSection)).toBeInTheDocument();
  });

  // Focusing again and switching away resets the hint on return.
  fireEvent.keyDown(document, { key: "k", ctrlKey: true });
  await waitFor(() => {
    expect(agentsSearch).toHaveFocus();
  });
  click(await button("Connector"));
  await screen.findByPlaceholderText("Search connectors");
  click(await button("Device"));
  const returnedAgents = await screen.findByPlaceholderText("Search sessions");
  const returnedDevices = await screen.findByPlaceholderText("Search devices");
  expect(returnedAgents).toHaveAttribute(
    "aria-keyshortcuts",
    "Meta+K Control+K",
  );
  expect(
    shortcutBadge(returnedAgents.closest("[data-sidebar-agents]")!),
  ).toBeInTheDocument();
  expect(returnedDevices).not.toHaveAttribute("aria-keyshortcuts");
  expect(
    shortcutBadge(returnedDevices.closest("[data-sidebar-devices]")!),
  ).toBeNull();
});

test("Agents pane height snaps in discrete rows via drag, keyboard, and double-click reset", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  await button("Build Mac");
  const divider = await screen.findByRole("separator", {
    name: "Resize agents",
  });
  expect(divider).toHaveAttribute("aria-valuenow", "3");
  expect(
    document.querySelector<HTMLElement>("[data-sidebar-agents-list]")?.style
      .height,
  ).toBe("120px");

  // Dragging down by one 36px row step increases height from 3 to 4 rows.
  vi.spyOn(divider, "setPointerCapture").mockImplementation(() => {});
  vi.spyOn(divider, "releasePointerCapture").mockImplementation(() => {});
  vi.spyOn(divider, "hasPointerCapture").mockImplementation(() => {
    return true;
  });
  fireEvent.pointerDown(divider, { button: 0, pointerId: 1, clientY: 200 });
  fireEvent.pointerMove(divider, {
    buttons: 1,
    pointerId: 1,
    clientY: 236,
  });
  fireEvent.pointerUp(divider, { pointerId: 1, clientY: 236 });
  expect(divider).toHaveAttribute("aria-valuenow", "4");
  expect(
    document.querySelector<HTMLElement>("[data-sidebar-agents-list]")?.style
      .height,
  ).toBe("156px");

  // Keyboard Home collapses to 0 rows, ArrowDown steps to 1 row, double-click resets to 3.
  fireEvent.keyDown(divider, { key: "Home" });
  expect(divider).toHaveAttribute("aria-valuenow", "0");
  expect(document.querySelector("[data-sidebar-agents-list]")).toBeNull();

  fireEvent.keyDown(divider, { key: "ArrowDown" });
  expect(divider).toHaveAttribute("aria-valuenow", "1");
  expect(
    document.querySelector<HTMLElement>("[data-sidebar-agents-list]")?.style
      .height,
  ).toBe("48px");

  // Switching away and back restores the persisted discrete row count.
  click(await button("Okou"));
  await button("Search chats");
  click(await button("Device"));
  const reloadedDivider = await screen.findByRole("separator", {
    name: "Resize agents",
  });
  expect(reloadedDivider).toHaveAttribute("aria-valuenow", "1");
  expect(
    document.querySelector<HTMLElement>("[data-sidebar-agents-list]")?.style
      .height,
  ).toBe("48px");

  fireEvent.doubleClick(reloadedDivider);
  expect(reloadedDivider).toHaveAttribute("aria-valuenow", "3");
  expect(
    document.querySelector<HTMLElement>("[data-sidebar-agents-list]")?.style
      .height,
  ).toBe("120px");
});
