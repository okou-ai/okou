import {
  salesWorkflow,
  serveWorkflows,
} from "../../workflows-page/__tests__/workflow-boundary.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import {
  catalogConnectorFixture,
  permissionMetadataFixture,
} from "../../team-page/__tests__/team-page-test-helpers.ts";
import { memberPolicies } from "../../team-page/__tests__/member-policy-fixture.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { artifact } from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import { fileArtifactDetail } from "./chat-navigation-artifact-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { workflowOptions } from "./workflow-composer-boundary.ts";
import { installContinuityWorkspace } from "./chat-continuity-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { mockSidebarThreadStory } from "./sidebar-test-helpers.tsx";
import {
  customConnector,
  chooseConnectorAuthentication,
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
const deviceId = "de000000-1111-4444-8000-000000000002";
const shareId = "c0000000-0000-4000-a000-000000000001";
const share = artifact({
  id: "a0000000-0000-4000-a000-000000000004",
  kind: "shared-thread",
  title: "Review summary",
  sharedThreadId: shareId,
});
const documentId = "a0000000-0000-4000-a000-000000000003";

function workspacePage(path: string, enabled = true) {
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
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: git });
  });
  mockPublicConnectorStatus(context, [git]);
  context.mocks.api(customConnectorsContract.list, ({ respond }) => {
    return respond(200, { connectors: [customConnector()] });
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [
            {
              id: connectionId,
              kind: "desktop",
              displayName: "Office",
              lastSeenAt: null,
            },
          ],
        },
        {
          id: "de000000-1111-4444-8000-000000000004",
          displayName: "Spare Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
      ],
    });
  });
  const doc = artifact({ id: documentId, title: "Release.txt" });
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [doc, share], nextCursor: null });
  });
  const url = "https://files.example.test/release.txt";
  context.mocks.api(artifactCatalogContract.get, ({ respond, params }) => {
    if (params.artifactId === share.id) {
      return respond(200, {
        ...share,
        kind: "shared-thread",
        sharedThreadId: shareId,
        sharedThread: { id: shareId },
      });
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
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Ship the build");
  });
  return {
    context,
    ...pageOptions,
    path,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceSidebar]: enabled,
      [FeatureSwitchKey.KeepPanelOnNavigation]: true,
      [FeatureSwitchKey.WorkspacePanelToggle]: true,
    },
  };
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
  await openWorkspace(
    threadPath + "?sb_type=devices&pnl_type=connector&pnl_connectorSlug=github",
    false,
  );
  await expect(
    screen.findByTestId("labeled-nav-rail"),
  ).resolves.toBeInTheDocument();
  expect(screen.getByTestId("chat-list-column")).toBeInTheDocument();
  expect(screen.queryByPlaceholderText("Search devices")).toBeNull();
  expect(within(panel()).queryByText("GitHub")).toBeNull();
  const editor = await findComposerEditor();
  expect(fireEvent.keyDown(editor, { key: "k", ctrlKey: true })).toBeTruthy();
  fireEvent.keyDown(editor, { key: "F", ctrlKey: true, shiftKey: true });
  await expect(
    screen.findByRole("dialog", { name: "Search workspace..." }),
  ).resolves.toBeInTheDocument();
});

test("New chat keeps the unpinned panel and the current sidebar in the link and on click", async () => {
  const query = "?sb_type=chats&pnl_type=connector&pnl_connectorSlug=github";
  await openWorkspace(threadPath + query + "&view=all#notes");
  await within(panel()).findByRole("heading", { name: "GitHub" });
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
    within(panel()).getByRole("heading", { name: "GitHub" }),
  ).toBeInTheDocument();
});

test("Command-Shift-O from Skills starts a fresh chat with the current directory and panel", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  await openWorkspace(threadPath + "?settings=preference");
  const settings = await screen.findByRole("dialog");
  click(await findFastControl("link", "Skills", settings));
  await waitFor(() => {
    expect(location.pathname + location.search).toBe("/?sb_type=workflows");
    expect(screen.queryByRole("dialog")).toBeNull();
  });
  click(await findFastControl("link", "Open Sales Research"));
  await waitFor(() => {
    expect(location.pathname).toBe(
      "/workflows/" + workflow.id + "/automations",
    );
  });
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

test("The sidebar owns the directories while the pinned guide follows the current chat", async () => {
  context.mocks.browser.userAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X)");
  await openWorkspace("/");
  click(await button("Toggle right panel"));
  const guide = await screen.findByRole("complementary", {
    name: "Open from the sidebar",
  });
  expect(guide).toHaveTextContent(
    "Click a connector, device, or artifact to view it here.",
  );
  expect(guide).toHaveTextContent("For chats, hold ⌥ while you click.");
  expect(queryFastControl("button", "All artifacts", guide)).toBeNull();
  expect(queryFastControl("button", "Remote devices", guide)).toBeNull();
  await button("Device");
  await button("Artifact");

  click(await button("Keep panel open when switching chats or pages"));
  click(await findFastControl("link", "Launch checklist"));
  await findFastControl("button", "Cloud browser", panel());
  expect(panel()).not.toHaveTextContent("Open from the sidebar");
  expect(queryFastControl("button", "Remote devices")).toBeNull();
  click(await findFastControl("button", "Artifacts", panel()));
  await screen.findByTestId("thread-sidebar-artifacts");
  expect(query().get("pnl_threadId")).toBe(first.id);
});

test("Switching directories preserves the draft editor, project actions and pinned side chat without new history entries", async () => {
  await openWorkspace(
    threadPath +
      "?pnl_type=chat&pnl_threadId=" +
      other.id +
      "&pnl_pinned=1#review",
  );
  expect(screen.queryByTestId("labeled-nav-rail")).toBeNull();
  await expect(button("Switch workspace")).resolves.toBeInTheDocument();
  await fill(await findComposerEditor(), "Review the release draft");
  await within(panel()).findByText("Pending review", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await expect(button("Open chat list menu")).resolves.toBeInTheDocument();
  await expect(button("Create Project")).resolves.toBeInTheDocument();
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
});

test("Section shortcuts and arrow keys retain keyboard navigation", async () => {
  await openWorkspace(threadPath);
  const chats = await button("Okou");
  chats.focus();
  fireEvent.keyDown(chats, { key: "ArrowRight", altKey: true });
  expect(chats).toHaveAttribute("aria-pressed", "true");
  fireEvent.keyDown(chats, { key: "ArrowRight" });
  const devices = await button("Device");
  expect(devices).toHaveFocus();
  await button("Build Mac");
  fireEvent.keyDown(devices, { key: "ArrowRight" });
  await expect(button("Connector")).resolves.toHaveFocus();
  await button("GitHub");
  fireEvent.keyDown(document, { key: "™", code: "Digit2", altKey: true });
  await expect(button("Build Mac")).resolves.toBeInTheDocument();
  fireEvent.keyDown(document, { key: "k", ctrlKey: true });
  const search = screen.getByPlaceholderText("Search devices");
  await waitFor(() => {
    expect(search).toHaveFocus();
  });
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
  expect(query().has("pnl_type")).toBeFalsy();
  fireEvent.keyDown(search, { key: "Enter" });
  await expect(
    findFastControl("button", "Connect GitHub", panel()),
  ).resolves.toBeEnabled();
});

test("A connector opens in the panel, survives sidebar changes, then yields to an artifact without navigating", async () => {
  await openWorkspace(threadPath + "?sb_type=connectors");
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("GitHub"));
  await findFastControl("button", "Connect GitHub", panel());
  click(await button("Enter fullscreen"));
  expect(query().get("pnl_fullscreen")).toBe("1");
  click(await button("Exit fullscreen"));
  expect(query().has("pnl_fullscreen")).toBeFalsy();
  expect(query().get("pnl_connectorSlug")).toBe("github");
  click(await button("Toggle right panel"));
  expect(query().get("pnl_collapsed")).toBe("1");
  click(await button("Artifact"));
  click(await button("Toggle right panel"));
  await waitFor(() => {
    expect(
      within(panel()).getByRole("heading", { name: "GitHub" }),
    ).toBeVisible();
  });
  click(await button("Release.txt"));
  await expect(
    within(panel()).findByText("Ship the build"),
  ).resolves.toBeInTheDocument();
  expect(query().get("pnl_artifactId")).toBe(documentId);
  expect(query().get("sb_type")).toBe("artifacts");
  expect(query().has("pnl_connectorSlug")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
  window.history.back();
  await waitFor(() => {
    return expect(query().get("pnl_connectorSlug")).toBe("github");
  });
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

test("Devices open the paired dashboard by connection ID and leave an unpaired device read-only", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("Spare Mac"));
  await expect(
    within(panel()).findByRole("heading", { name: "Spare Mac" }),
  ).resolves.toBeInTheDocument();
  expect(query().get("pnl_type")).toBe("device");
  click(await button("Build Mac"));
  expect(query().get("pnl_connectionId")).toBe(connectionId);
  expect(query().get("pnl_type")).toBe("dashboard");
  expect(location.pathname).toBe(threadPath);
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

test("The sidebar can be reopened without the rail, including over a split chat and panel", async () => {
  await openWorkspace(threadPath);
  click(await button("Hide sidebar"));
  click(await button("Show sidebar"));
  fireEvent.keyDown(document, { key: "3", code: "Digit3", altKey: true });
  click(await button("GitHub"));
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
      "?sb_type=devices&sb_search=Spare&sb_filter=offline&pnl_type=connector&pnl_connectorSlug=github&pnl_fullscreen=1&pnl_pinned=1",
  );
  click(await button("Exit fullscreen"));
  expect(query().has("pnl_fullscreen")).toBeFalsy();
  expect(query().get("pnl_pinned")).toBe("1");
  const search = await screen.findByPlaceholderText("Search devices");
  expect(search).toHaveValue("Spare");
  await expect(button("Spare Mac")).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Build Mac")).toBeNull();
  click(await button("Offline"));
  expect(query().has("sb_filter")).toBeFalsy();
  await fill(search, "Build");
  expect(query().get("sb_search")).toBe("Build");
  await expect(button("Build Mac")).resolves.toBeInTheDocument();
  expect(query().get("pnl_connectorSlug")).toBe("github");
});

test("Artifact search uses the URL keyword on every cursor page and clears old results", async () => {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    if (query.keyword === "launch") {
      return query.cursor === "second"
        ? respond(200, {
            artifacts: [artifact({ id: share.id, title: "Launch plan.txt" })],
            nextCursor: null,
          })
        : respond(200, {
            artifacts: [
              artifact({ id: documentId, title: "Launch notes.txt" }),
            ],
            nextCursor: "second",
          });
    }
    return respond(200, {
      artifacts: [artifact({ id: documentId, title: "Release.txt" })],
      nextCursor: null,
    });
  });
  await setupPage(page);
  await button("Release.txt");
  const search = await screen.findByPlaceholderText("Search artifacts");
  for (const value of ["la", "lau", "launch"]) {
    fireEvent.change(search, { target: { value } });
  }
  expect(query().get("sb_search")).toBe("launch");
  await button("Launch notes.txt");
  click(await button("Load more"));
  await expect(button("Launch plan.txt")).resolves.toBeInTheDocument();
  await expect(button("Launch notes.txt")).resolves.toBeInTheDocument();
  await fill(search, "");
  expect(query().has("sb_search")).toBeFalsy();
  await expect(button("Release.txt")).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Launch plan.txt")).toBeNull();
});

test("An artifact renamed while Devices is selected is fresh when returning to Artifacts", async () => {
  const page = workspacePage(threadPath + "?sb_type=artifacts");
  let title = "Release.txt";
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ id: documentId, title })],
      nextCursor: null,
    });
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

test("Settings retains the links to the Skills and Channels directories", async () => {
  await openWorkspace("/?settings=preference&sb_type=devices");
  const dialog = await screen.findByRole("dialog");
  await expect(
    findFastControl("link", "Skills", dialog),
  ).resolves.toHaveAttribute("href", "/?sb_type=workflows");
  const channels = await findFastControl("link", "Channels", dialog);
  click(channels);
  await waitFor(() => {
    return expect(location.pathname).toBe("/works");
  });
  await expect(
    screen.findByPlaceholderText("Search devices"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
});

test("Back restores each sidebar choice with its panel, without restarting the chat", async () => {
  await openWorkspace(threadPath + "?sb_type=unknown");
  await fill(await findComposerEditor(), "Review the release draft");
  click(await button("Connector"));
  click(await button("Acme Search"));
  await within(panel()).findByText("Acme Search", { selector: "h2" });
  expect(query().get("pnl_customConnectorId")).toBe(customConnector().id);
  click(await button("Device"));
  await fill(await screen.findByPlaceholderText("Search devices"), "Spare");
  click(await button("Spare Mac"));
  await within(panel()).findByText("Spare Mac");
  click(await button("Artifact"));
  window.history.back();
  await within(panel()).findByText("Acme Search", { selector: "h2" });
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

test("Only pinning lets a connector follow a different chat", async () => {
  await openWorkspace(
    threadPath + "?sb_type=devices&pnl_type=connector&pnl_connectorSlug=github",
  );
  const pin = "Keep panel open when switching chats or pages";
  await within(panel()).findByRole("heading", { name: "GitHub" });
  click(await button(pin));
  click(await button("Okou"));
  click(await findFastControl("link", "Release notes"));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + next.id);
  });
  await expect(
    within(panel()).findByRole("heading", { name: "GitHub" }),
  ).resolves.toBeInTheDocument();
  click(await button(pin));
  click(await findFastControl("link", "Launch checklist"));
  await waitFor(() => {
    expect(location.pathname).toBe(threadPath);
  });
  expect(query().has("pnl_type")).toBeFalsy();
  expect(queryFastControl("button", "Connect GitHub")).toBeNull();
});

test("Creating a custom connector opens it beside the current editor without changing the main page filters", async () => {
  const page = workspacePage(threadPath + "?sb_type=connectors");
  mockCustomConnectorStory(context);
  await setupPage(page);
  await fill(await findComposerEditor(), "Review the release draft");
  await button("GitHub");
  click(await button("New custom connector"));
  const form = await screen.findByRole("dialog", {
    name: "New custom connector",
  });
  await fill(within(form).getByPlaceholderText("Acme API"), "Product catalog");
  await fill(
    within(form).getByPlaceholderText("https://api.acme.com/v1/"),
    "https://products.example.test/",
  );
  await chooseConnectorAuthentication(form, "No authentication");
  click(await findFastControl("button", "Create", form));
  await within(panel()).findByRole("heading", { name: "Product catalog" });
  expect(location.pathname).toBe(threadPath);
  expect(query().has("scope")).toBeFalsy();
  expect(query().get("sb_type")).toBe("connectors");
  await expect(findComposerEditor()).resolves.toHaveTextContent(
    "Review the release draft",
  );
});

test("A connected service manages permissions in the panel and cancelling returns to its details", async () => {
  const gmail = catalogConnectorFixture("gmail", "Gmail", {
    permissionCount: 1,
  });
  context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
    return respond(200, { connector: gmail });
  });
  memberPolicies(
    context,
    permissionMetadataFixture("gmail", "Gmail", ["create_filter"]),
    [],
  );
  await setupPage({
    context,
    path: "/?sb_type=connectors",
    featureSwitches: { [FeatureSwitchKey.WorkspaceSidebar]: true },
  });
  click(await button("Gmail"));
  click(await findFastControl("button", "Permissions", panel()));
  const dialog = await screen.findByRole("dialog", {
    name: "Gmail permissions",
  });
  await within(dialog).findByRole("textbox", { name: "Find permissions" });
  expect(query().get("pnl_connectorPermissions")).toBe("1");
  expect(location.pathname).toBe("/");
  click(await findFastControl("button", "Cancel", dialog));
  await waitFor(() => {
    expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(query().get("pnl_connectorSlug")).toBe("gmail");
  await expect(
    findFastControl("button", "Manage Gmail accounts", panel()),
  ).resolves.toBeEnabled();
});

async function mobileWorkspace(path: string) {
  const page = workspacePage(path);
  context.mocks.browser.matchMedia(() => {
    return false;
  });
  await setupPage(page);
}

function tab(name: string) {
  return findFastControl(
    "link",
    name,
    screen.getByRole("navigation", { name: "Main navigation" }),
  );
}

test("Mobile directory tabs replace the current panel and Back restores the filtered list", async () => {
  await mobileWorkspace("/connectors/?keywords=git");
  const search = await screen.findByPlaceholderText("Search connectors");
  expect(search).toHaveValue("git");
  expect(location.pathname).toBe("/");
  await expect(tab("Connectors")).resolves.toHaveAttribute(
    "aria-current",
    "page",
  );
  click(await button("GitHub"));
  await findFastControl("button", "Connect GitHub", panel());
  history.back();
  await waitFor(() => {
    expect(location.search).toBe("?sb_type=connectors&sb_search=git");
  });
  await expect(
    screen.findByPlaceholderText("Search connectors"),
  ).resolves.toHaveValue("git");
  click(await button("GitHub"));
  await findFastControl("button", "Connect GitHub", panel());
  click(await tab("Devices"));
  await button("Spare Mac");
  expect(location.search).toBe("?sb_type=devices");
  await expect(tab("Devices")).resolves.toHaveAttribute("aria-current", "page");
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

test("The Workflows bookmark opens the directory under Me and keeps the query across detail navigation", async () => {
  const workflow = salesWorkflow(context);
  serveWorkflows(context, () => {
    return [workflow];
  });
  await mobileWorkspace("/workflows?q=sales&filter=private");
  const link = await findFastControl("link", "Open Sales Research");
  await expect(tab("Me")).resolves.toHaveAttribute("aria-current", "page");
  expect(query().get("sb_type")).toBe("workflows");
  expect(query().get("sb_filter")).toBe("private");
  click(link);
  await waitFor(() => {
    expect(location.pathname).toBe(
      "/workflows/" + workflow.id + "/automations",
    );
  });
  click(await findFastControl("link", "Back"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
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
  await mobileWorkspace("/?prompt=Draft+a+launch+plan");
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

test("An Artifacts bookmark previews a shared favorite through the favorites API", async () => {
  const favorite = artifact({ id: documentId, title: "Shared plan.txt" });
  const url = "https://files.example.test/shared-plan.txt";
  context.mocks.api(artifactFavoritesContract.list, ({ respond }) => {
    return respond(200, {
      favorites: [
        {
          artifactId: documentId,
          createdAt: favorite.createdAt,
          artifact: favorite,
        },
      ],
      nextCursor: null,
    });
  });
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
  await mobileWorkspace("/artifacts?collection=favorites");
  click(await button("Shared plan.txt"));
  await within(panel()).findByText("Our shared plan");
  expect(query().get("pnl_artifactSource")).toBe("favorite");
});

test("A Computers deep link closes back to the filtered device directory", async () => {
  await mobileWorkspace("/computers?keywords=Build&remoteDevice=" + deviceId);
  const dialog = await screen.findByRole("dialog", { name: "Build Mac" });
  click(await findFastControl("button", "Close", dialog));
  await waitFor(() => {
    expect(location.search).toBe("?sb_type=devices&sb_search=Build");
  });
  await expect(tab("Devices")).resolves.toHaveAttribute("aria-current", "page");
  await button("Build Mac");
  expect(queryFastControl("button", "Spare Mac")).toBeNull();
});
