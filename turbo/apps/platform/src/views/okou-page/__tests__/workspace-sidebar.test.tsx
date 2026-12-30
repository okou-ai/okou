import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { customConnectorsContract } from "@okouai/api-contracts/contracts/custom-connectors";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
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

async function openWorkspace(path: string, enabled = true) {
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
  await setupPage({
    context,
    ...pageOptions,
    path,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceSidebar]: enabled,
      [FeatureSwitchKey.KeepPanelOnNavigation]: true,
      [FeatureSwitchKey.WorkspacePanelToggle]: true,
    },
  });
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
  await expect(screen.findByTestId("labeled-nav-rail")).resolves.toBeVisible();
  expect(screen.getByTestId("chat-list-column")).toBeVisible();
  expect(screen.queryByPlaceholderText("Search devices")).toBeNull();
  expect(within(panel()).queryByText("GitHub")).toBeNull();
  await expect(findComposerEditor()).resolves.toBeVisible();
});

test("Switching directories preserves the draft editor, project actions and pinned side chat without new history entries", async () => {
  await openWorkspace(
    threadPath +
      "?pnl_type=chat&pnl_threadId=" +
      other.id +
      "&pnl_pinned=1#review",
  );
  expect(screen.queryByTestId("labeled-nav-rail")).toBeNull();
  const editor = await findComposerEditor();
  const title = await within(panel()).findByText("Pending review", {
    selector: '[data-testid="chat-thread-header-title"]',
  });
  await expect(button("Open chat list menu")).resolves.toBeVisible();
  await expect(button("Create Project")).resolves.toBeVisible();
  click(await button("Connectors"));
  const search = await screen.findByPlaceholderText("Search connectors");
  await fill(search, "git");
  expect(query().get("sb_search")).toBe("git");
  await button("GitHub");
  click(await button("Devices"));
  await button("Build Mac");
  expect(query().get("sb_type")).toBe("devices");
  expect(query().get("pnl_threadId")).toBe(other.id);
  expect(location.hash).toBe("#review");
  expect(location.pathname).toBe(threadPath);
  expect(title).toBeVisible();
  expect(editor).toBe(await findComposerEditor());
  click(await button("Connectors"));
  await expect(
    screen.findByPlaceholderText("Search connectors"),
  ).resolves.toHaveValue("");
  expect(query().has("sb_search")).toBeFalsy();
  click(await button("Chats"));
  expect(query().has("sb_type")).toBeFalsy();
  await expect(button("Open chat list menu")).resolves.toBeVisible();
});

test("A connector opens in the panel, survives sidebar changes, then yields to an artifact without navigating", async () => {
  await openWorkspace(threadPath + "?sb_type=connectors");
  const editor = await findComposerEditor();
  click(await button("GitHub"));
  await findFastControl("button", "Connect GitHub", panel());
  click(await button("Enter fullscreen"));
  expect(query().get("pnl_fullscreen")).toBe("1");
  click(await button("Exit fullscreen"));
  expect(query().has("pnl_fullscreen")).toBeFalsy();
  expect(query().get("pnl_connectorSlug")).toBe("github");
  click(await button("Toggle right panel"));
  expect(query().get("pnl_collapsed")).toBe("1");
  click(await button("Artifacts"));
  click(await button("Toggle right panel"));
  await expect(
    within(panel()).findByRole("heading", { name: "GitHub" }),
  ).resolves.toBeVisible();
  click(await button("Release.txt"));
  await expect(
    within(panel()).findByText("Ship the build"),
  ).resolves.toBeVisible();
  expect(query().get("pnl_artifactId")).toBe(documentId);
  expect(query().get("sb_type")).toBe("artifacts");
  expect(query().has("pnl_connectorSlug")).toBeFalsy();
  expect(location.pathname).toBe(threadPath);
  window.history.back();
  await waitFor(() => {
    return expect(query().get("pnl_connectorSlug")).toBe("github");
  });
  expect(editor).toBe(await findComposerEditor());
});

test("Devices open the paired dashboard by connection ID and leave an unpaired device read-only", async () => {
  await openWorkspace(threadPath + "?sb_type=devices");
  const editor = await findComposerEditor();
  click(await button("Spare Mac"));
  await expect(
    within(panel()).findByRole("heading", { name: "Spare Mac" }),
  ).resolves.toBeVisible();
  expect(query().get("pnl_type")).toBe("device");
  click(await button("Build Mac"));
  expect(query().get("pnl_connectionId")).toBe(connectionId);
  expect(query().get("pnl_type")).toBe("dashboard");
  expect(location.pathname).toBe(threadPath);
  await expect(findComposerEditor()).resolves.toBe(editor);
});

test("The sidebar can be reopened without the rail, including over a split chat and panel", async () => {
  await openWorkspace(threadPath);
  click(await button("Hide sidebar"));
  click(await button("Show sidebar"));
  fireEvent.keyDown(document, { key: "2", code: "Digit2", altKey: true });
  click(await button("GitHub"));
  click(await button("Show sidebar"));
  const drawer = await screen.findByRole("dialog", { name: "Sidebar" });
  expect(query().get("sb_open")).toBe("1");
  click(await findFastControl("button", "Artifacts", drawer));
  expect(query().get("sb_open")).toBe("1");
  click(await findFastControl("button", "Release.txt", drawer));
  expect(query().has("sb_open")).toBeFalsy();
  await expect(
    within(panel()).findByText("Ship the build"),
  ).resolves.toBeVisible();
  click(await button("Toggle right panel"));
  await expect(button("Release.txt")).resolves.toBeVisible();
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
  await expect(button("Spare Mac")).resolves.toBeVisible();
  expect(queryFastControl("button", "Build Mac")).toBeNull();
  click(await button("Offline"));
  expect(query().has("sb_filter")).toBeFalsy();
  await fill(search, "Build");
  expect(query().get("sb_search")).toBe("Build");
  await expect(button("Build Mac")).resolves.toBeVisible();
  expect(query().get("pnl_connectorSlug")).toBe("github");
});

test("Artifact search uses the URL keyword on every cursor page and clears old results", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  await button("Release.txt");
  const search = await screen.findByPlaceholderText("Search artifacts");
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
  for (const value of ["la", "lau", "launch"]) {
    fireEvent.change(search, { target: { value } });
  }
  expect(query().get("sb_search")).toBe("launch");
  await button("Launch notes.txt");
  click(await button("Load more"));
  await expect(button("Launch plan.txt")).resolves.toBeVisible();
  await expect(button("Launch notes.txt")).resolves.toBeVisible();
  await fill(search, "");
  expect(query().has("sb_search")).toBeFalsy();
  await expect(button("Release.txt")).resolves.toBeVisible();
  expect(queryFastControl("button", "Launch plan.txt")).toBeNull();
});

test("An artifact renamed while Devices is selected is fresh when returning to Artifacts", async () => {
  await openWorkspace(threadPath + "?sb_type=artifacts");
  await button("Release.txt");
  click(await button("Devices"));
  await button("Build Mac");
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ id: documentId, title: "Renamed.txt" })],
      nextCursor: null,
    });
  });
  context.mocks.ably.trigger("artifact:changed", { artifactId: documentId });
  click(await button("Artifacts"));
  await expect(button("Renamed.txt")).resolves.toBeVisible();
  expect(queryFastControl("button", "Release.txt")).toBeNull();
});

test("Settings retains the links to the Skills and Channels directories", async () => {
  await openWorkspace("/?settings=preference&sb_type=devices");
  const dialog = await screen.findByRole("dialog");
  await expect(
    findFastControl("link", "Skills", dialog),
  ).resolves.toHaveAttribute("href", "/workflows?sb_type=devices");
  const channels = await findFastControl("link", "Channels", dialog);
  click(channels);
  await waitFor(() => {
    return expect(location.pathname).toBe("/works");
  });
  await expect(
    screen.findByPlaceholderText("Search devices"),
  ).resolves.toBeVisible();
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
});

test("Back restores each sidebar choice with its panel, without restarting the chat", async () => {
  await openWorkspace(threadPath + "?sb_type=unknown");
  const editor = await findComposerEditor();
  const chats = await button("Chats");
  fireEvent.keyDown(chats, { key: "ArrowRight" });
  click(await button("Acme Search"));
  await within(panel()).findByText("Acme Search", { selector: "h2" });
  expect(query().get("pnl_customConnectorId")).toBe(customConnector().id);
  click(await button("Devices"));
  await fill(await screen.findByPlaceholderText("Search devices"), "Spare");
  click(await button("Spare Mac"));
  await within(panel()).findByText("Spare Mac");
  click(await button("Artifacts"));
  window.history.back();
  await within(panel()).findByText("Acme Search", { selector: "h2" });
  await expect(
    screen.findByPlaceholderText("Search devices"),
  ).resolves.toHaveValue("Spare");
  await expect(button("Devices")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(findComposerEditor()).resolves.toBe(editor);
  window.history.forward();
  await within(panel()).findByText("Spare Mac");
  expect(query().has("sb_search")).toBeFalsy();
  await expect(button("Artifacts")).resolves.toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(findComposerEditor()).resolves.toBe(editor);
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
  click(await button("Chats"));
  click(await findFastControl("link", "Release notes"));
  await waitFor(() => {
    expect(location.pathname).toBe("/chats/" + next.id);
  });
  await expect(
    within(panel()).findByRole("heading", { name: "GitHub" }),
  ).resolves.toBeVisible();
  click(await button(pin));
  click(await findFastControl("link", "Launch checklist"));
  await waitFor(() => {
    expect(location.pathname).toBe(threadPath);
  });
  expect(query().has("pnl_type")).toBeFalsy();
  expect(queryFastControl("button", "Connect GitHub")).toBeNull();
});

test("Creating a custom connector opens it beside the current editor without changing the main page filters", async () => {
  await openWorkspace(threadPath + "?sb_type=connectors");
  const editor = await findComposerEditor();
  await button("GitHub");
  mockCustomConnectorStory(context);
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
  await expect(findComposerEditor()).resolves.toBe(editor);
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
