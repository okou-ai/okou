import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  mockChatEventRows,
  normalizeMockChatEvents,
} from "./chat-event-test-helpers.ts";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  type Project,
  projectsContract,
} from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { mockTunnelNode } from "../../../__tests__/node-tunnel-fixture.ts";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";

const context = testContext();
const CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const DEVICE_ID = "22222222-2222-4222-8222-222222222222";
const TIMESTAMP = "2026-12-10T05:00:00.000Z";
const HOME = "/Users/ethan";
const HOME_FOLDERS: ReadonlyMap<string, readonly string[]> = new Map([
  [HOME, ["Documents", "Private", "dev"]],
  [`${HOME}/dev`, ["okou"]],
]);

function installDesktopDevice(options?: {
  readonly accessAllowed?: boolean;
  readonly sharedWithMe?: boolean;
  readonly kind?: "desktop" | "standalone";
}) {
  const fileAccess = {
    expiresAt:
      (options?.accessAllowed ?? true) ? "2099-01-01T00:00:00.000Z" : null,
  };
  const kind = options?.kind ?? "desktop";
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    const { expiresAt } = fileAccess;
    return respond(200, {
      devices: [
        {
          id: DEVICE_ID,
          displayName: "Ethan's MacBook Pro",
          accessAllowed: expiresAt !== null,
          ...(options?.sharedWithMe
            ? {
                sharedWithMe: true,
                managed: true,
                ownerAccess: true,
                services: [
                  {
                    service: "fs" as const,
                    action: expiresAt ? ("allow" as const) : ("ask" as const),
                    expiresAt,
                  },
                ],
              }
            : {}),
          accessExpiresAt: expiresAt,
          connections: [
            {
              id: CONNECTION_ID,
              kind,
              displayName: "Ethan's MacBook Pro",
              lastSeenAt: TIMESTAMP,
            },
          ],
        },
      ],
    });
  });
  return fileAccess;
}

function folderListing(path: string, names: readonly string[]) {
  return {
    path,
    parentPath: path.slice(0, path.lastIndexOf("/")) || "/",
    homePath: HOME,
    directories: names.map((name) => {
      return { name, path: `${path}/${name}` };
    }),
    truncated: false,
  };
}

/**
 * `svc:fs` of a node whose home holds `HOME_FOLDERS`, a `Private` folder it
 * cannot read, and the `dev/okou` workspace.
 */
function homeFolderFs({
  path,
  query,
}: {
  readonly path: string;
  readonly query: URLSearchParams;
}) {
  if (path === "/v1/fs/list") {
    const folder = query.get("path") ?? HOME;
    const names = HOME_FOLDERS.get(folder);
    if (names) {
      return { status: 200, body: folderListing(folder, names) };
    }
    if (folder === `${HOME}/Private`) {
      return {
        status: 403,
        body: {
          error: { code: "permission_denied", message: "Permission denied" },
        },
      };
    }
  }
  if (
    path === "/v1/fs/search" &&
    query.get("workspace") === `${HOME}/dev/okou`
  ) {
    return {
      status: 200,
      body: {
        items:
          query.get("q") === "read"
            ? [
                { path: "README.md", kind: "file" },
                { path: "docs/readme", kind: "directory" },
              ]
            : [],
        truncated: false,
      },
    };
  }
  return {
    status: 404,
    body: { error: { code: "not_found", message: "Not found" } },
  };
}

async function openComputerFolders(
  projects: Project[] = [],
): Promise<HTMLElement> {
  await projectEditor(context, projects, { path: "chat" });
  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Local folder (optional)", dialog));
  click(
    await within(dialog).findByRole("option", { name: /Ethan's MacBook Pro/ }),
  );
  return dialog;
}

test("opens a new Project using an existing folder immediately and shows its skills once confirmed", async () => {
  installDesktopDevice();
  const gate = context.mocks.deferred<void>();
  const submitted = context.mocks.deferred<Project>();
  const existing = {
    ...project("Okou Repo"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/okou-app",
  };
  const dialog = await openComputerFolders([existing]);
  context.mocks.api(projectsContract.skills, ({ params, respond }) => {
    if (!gate.settled()) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Not persisted yet" },
      });
    }
    return respond(200, {
      projectId: params.id,
      revision: "1:0",
      skills: [
        {
          name: "folder-recap",
          description: "Summarize",
          argumentHint: null,
          path: ".agents/skills/folder-recap/SKILL.md",
          scope: "workspace",
        },
      ],
    });
  });
  context.mocks.api(projectsContract.create, async ({ body, respond }) => {
    const created = {
      ...project(body.name),
      id: body.id,
      connectionId: body.connectionId,
      path: body.path,
    };
    submitted.resolve(created);
    await gate.promise;
    return respond(201, created);
  });

  click(await findFastControl("button", "Enter path", dialog));
  await fill(within(dialog).getByLabelText("Folder path"), existing.path);
  click(await findFastControl("button", "Select “okou-app”", dialog));

  // Selecting a folder auto-fills an empty project name from its basename.
  expect(within(dialog).getByLabelText("Project name")).toHaveValue("okou-app");

  click(await findFastControl("button", "Create project", dialog));
  const created = await submitted.promise;
  expect(created).toMatchObject({
    name: "okou-app",
    connectionId: CONNECTION_ID,
    path: existing.path,
  });
  expect(created.id).not.toBe(existing.id);
  await waitFor(() => {
    expect(location.pathname).toBe("/projects/" + created.id);
  });
  await findFastControl("button", "okou-app");
  await userEvent.click(await findComposerEditor());
  await userEvent.keyboard("/folder");
  gate.resolve();
  const menu = await screen.findByTestId("slash-workflow-menu");
  await findFastControl("button", /folder-recap/, menu);
});

test("reports an offline computer from the node tunnel", async () => {
  installDesktopDevice();
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "The computer is offline" },
    });
  });
  await projectEditor(context, [], { path: "chat" });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Local folder (optional)", dialog));
  click(
    await within(dialog).findByRole("option", { name: /Ethan's MacBook Pro/ }),
  );

  await expect(
    within(dialog).findByText("Computer is offline."),
  ).resolves.toBeInTheDocument();
});

test("lists a computer's folders through the node tunnel and opens a subfolder", async () => {
  installDesktopDevice();
  mockTunnelNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();

  expect(queryFastControl("button", "Create project", dialog)).toBeNull();
  const dev = await findFastControl("button", "dev", dialog);
  expect(queryFastControl("button", "Documents", dialog)).toBeInTheDocument();
  expect(within(dialog).getByText("~")).toBeInTheDocument();

  click(dev);
  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
  click(await findFastControl("button", "~", dialog));
  await findFastControl("button", "Documents", dialog);
  click(await findFastControl("button", "dev", dialog));
  await findFastControl("button", "okou", dialog);
  expect(queryFastControl("button", "Documents", dialog)).toBeNull();
  click(await findFastControl("button", "Select “dev”", dialog));
  await fill(within(dialog).getByLabelText("Project name"), "Campaign");
  click(await findFastControl("button", "Select folder", dialog));
  await findFastControl("button", "okou", dialog);
  click(await findFastControl("button", "Cancel", dialog));
  await expect(
    within(dialog).findByLabelText("Project name"),
  ).resolves.toHaveValue("Campaign");
  expect(within(dialog).getByText("~/dev")).toBeInTheDocument();
});

test("edits the folder path inline to jump directly to a directory and recovers from Escape", async () => {
  installDesktopDevice();
  mockTunnelNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();
  await findFastControl("button", "dev", dialog);

  click(await findFastControl("button", "Enter path", dialog));
  const pathInput = within(dialog).getByLabelText("Folder path");
  expect(pathInput).toHaveValue(HOME);
  expect(queryFastControl("button", "dev", dialog)).toBeInTheDocument();

  await fill(pathInput, `${HOME}/dev`);
  await userEvent.keyboard("{Enter}");
  await findFastControl("button", "okou", dialog);
  expect(within(dialog).queryByLabelText("Folder path")).toBeNull();
  expect(within(dialog).getByText("dev")).toHaveAttribute(
    "aria-current",
    "location",
  );

  click(await findFastControl("button", "Enter path", dialog));
  await fill(within(dialog).getByLabelText("Folder path"), `${HOME}/missing`);
  await userEvent.keyboard("{Enter}");
  await expect(
    within(dialog).findByText("Folder not found."),
  ).resolves.toBeInTheDocument();
  expect(within(dialog).getByLabelText("Folder path")).toHaveValue(
    `${HOME}/missing`,
  );

  await userEvent.keyboard("{Escape}");
  expect(within(dialog).queryByLabelText("Folder path")).toBeNull();
  expect(within(dialog).queryByText("Folder not found.")).toBeNull();
  expect(queryFastControl("button", "okou", dialog)).toBeInTheDocument();
});

test("shows the node's permission error for a folder it cannot read", async () => {
  installDesktopDevice();
  mockTunnelNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();

  click(await findFastControl("button", "Private", dialog));

  await expect(
    within(dialog).findByText("Permission denied for this folder."),
  ).resolves.toBeInTheDocument();
});

test("keeps browsing folders after the node tunnel connection drops", async () => {
  installDesktopDevice();
  const node = mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs: homeFolderFs,
  });
  const dialog = await openComputerFolders();
  const dev = await findFastControl("button", "dev", dialog);

  node.crash();
  click(dev);

  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
});

test("keeps browsing folders when the dropped node tunnel session was due for a new ticket", async () => {
  installDesktopDevice();
  const node = mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs: homeFolderFs,
    // Inside the client's renewal margin, so the next request asks for a new
    // ticket. The crash has already evicted the session, so it opens a new one.
    ticketTtlSeconds: 20,
  });
  const dialog = await openComputerFolders();
  const dev = await findFastControl("button", "dev", dialog);

  node.crash();
  click(dev);

  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
});

test("a new folder request gets a fresh ticket after the previous session closes", async () => {
  installDesktopDevice();
  const node = mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs: homeFolderFs,
  });
  const dialog = await openComputerFolders();
  const dev = await findFastControl("button", "dev", dialog);
  await waitFor(() => {
    expect(node.activeConnections()).toBe(0);
  });
  click(dev);

  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
  expect(node.fsSessionTickets()).toStrictEqual([
    "node-ticket-1",
    "node-ticket-2",
  ]);
});

test("a missing folder can be opened by retrying the same path after it becomes available", async () => {
  installDesktopDevice();
  let available = false;
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs: (request) => {
      return !available && request.query.get("path") === `${HOME}/dev`
        ? { status: 404, body: { error: { code: "not_found" } } }
        : homeFolderFs(request);
    },
  });
  const dialog = await openComputerFolders();

  click(await findFastControl("button", "dev", dialog));

  await expect(
    within(dialog).findByText("Folder not found."),
  ).resolves.toBeInTheDocument();

  available = true;
  click(await findFastControl("button", "Retry", dialog));
  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
});

test("IME preedit preserves the in-flight file search for an unchanged @ mention", async () => {
  installDesktopDevice();
  const searching = context.mocks.deferred<void>();
  const results = context.mocks.deferred<void>();
  let filesMoved = false;
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs: async (request) => {
      if (
        request.path === "/v1/fs/search" &&
        request.query.get("q") === "read"
      ) {
        if (filesMoved) {
          return { status: 200, body: { items: [], truncated: false } };
        }
        searching.resolve();
        await results.promise;
      }
      return homeFolderFs(request);
    },
  });
  const localProject = {
    ...project("Okou"),
    connectionId: CONNECTION_ID,
    path: `${HOME}/dev/okou`,
  };
  const thread = chatListThread(902, "Review the docs", {
    projectId: localProject.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  context.mocks.api(artifactMentionCandidatesContract.list, ({ respond }) => {
    return respond(200, {
      projectId: localProject.id,
      artifacts: [],
      nextCursor: null,
    });
  });
  await projectEditor(context, [localProject], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });

  const editor = await findComposerEditor();
  await fill(editor, "@read");
  await searching.promise;
  // Only the search already in flight has a snapshot of the original files.
  filesMoved = true;
  fireEvent.compositionStart(editor);
  fireEvent(
    editor,
    Object.assign(new Event("compositionupdate", { bubbles: true }), {
      data: "w",
    }),
  );
  fireEvent.compositionEnd(editor, { data: "" });
  results.resolve();

  const menu = await screen.findByTestId("chat-thread-suggestion-menu");
  await expect(
    within(menu).findByText("README.md"),
  ).resolves.toBeInTheDocument();
  expect(within(menu).getByText("docs/readme")).toBeInTheDocument();
});

test("a local folder opens the bound terminal and desktop and grants an hour of Mac access without changing the chat", async () => {
  const localProject = {
    ...project("Build"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/gfw",
  };
  const thread = chatListThread(902, "Build site", {
    projectId: localProject.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  let expiresAt: string | null = null;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: DEVICE_ID,
          displayName: "Build Mac",
          ownerAccess: true,
          unifiedAccess: true,
          batchAccess: true,
          accessAllowed: !!expiresAt,
          accessExpiresAt: expiresAt,
          services: [
            { service: "exec", action: expiresAt ? "allow" : "ask", expiresAt },
          ],
          connections: [
            {
              id: CONNECTION_ID,
              kind: "desktop",
              supportsRemoteDesktop: true,
              supportsTerminal: true,
              displayName: "Build Mac",
              lastSeenAt: TIMESTAMP,
            },
          ],
        },
      ],
    });
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ respond, body, params }) => {
      if (
        params.deviceId === DEVICE_ID &&
        body.service === "control" &&
        body.action === "allow" &&
        body.expiresIn === "1h"
      ) {
        expiresAt = new Date(now() + 3_600_000).toISOString();
      }
      return respond(204);
    },
  );
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(403, {
      error: { code: "REMOTE_DEVICE_ACCESS_REQUIRED", message: "Denied" },
    });
  });
  await projectEditor(context, [localProject], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });
  click(await findFastControl("button", /Build Mac.*gfw/));
  const menu = within(await screen.findByRole("dialog"));
  expect(menu.getByText("Build Mac")).toBeInTheDocument();
  click(await menu.findByText("Allow for 1 hour"));
  await waitFor(() => {
    expect(expiresAt).not.toBeNull();
  });
  click(await findFastControl("button", /Build Mac.*gfw/));
  click(await screen.findByText("Terminal"));
  const terminal = await screen.findByRole("region", { name: "Build Mac" });
  await within(terminal).findByText("Access denied.");
  click(await findFastControl("button", /Build Mac.*gfw/));
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "Offline" },
    });
  });
  click(
    await findFastControl(
      "button",
      "Desktop",
      await screen.findByRole("dialog"),
    ),
  );
  const desktop = await screen.findByRole("region", { name: "Build Mac" });
  await within(desktop).findByText(/Device unavailable/);
  expect(location.pathname).toBe(`/chats/${thread.id}`);
});

test("searches a project by computer or path and clears it from the new chat", async () => {
  installDesktopDevice();
  const local = {
    ...project("Build"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/site",
  };
  await projectEditor(context, [local, project("Cloud notes")]);
  click(await findFastControl("button", "Project"));
  const menu = within(
    await screen.findByRole("dialog", { name: "Select project" }),
  );
  const search = menu.getByRole("searchbox");
  await fill(search, "macbook");
  await expect(menu.findByText("Build")).resolves.toBeVisible();
  expect(menu.queryByText("Cloud notes")).toBeNull();
  await fill(search, "dev/site");
  click(await menu.findByText("Build"));
  const device = await findFastControl("button", /MacBook Pro.*dev\/site/);
  const composer = device.closest<HTMLElement>("[data-chat-composer]")!;
  click(await findFastControl("button", "Build", composer));
  click(await findFastControl("button", "No project"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  await expect(findFastControl("button", "Project")).resolves.toBeEnabled();
});

test("shows the existing chat's project beside its computer menu", async () => {
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/site",
  };
  const thread = chatListThread(904, "Edit site", { projectId: local.id });
  mockChatLifecycle(context, { threadId: thread.id });
  await projectEditor(context, [local], {
    threads: [thread],
    path: "/chats/" + thread.id,
  });
  const location = await findFastControl("button", /MacBook Pro.*dev\/site/);
  expect(location.closest("[data-chat-composer]")).toHaveTextContent("Website");
});

test("starts a project with a device folder from the new chat picker", async () => {
  installDesktopDevice();
  mockTunnelNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  await projectEditor(context, []);
  click(await findFastControl("button", "Project"));
  click(await findFastControl("button", "New Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Local folder (optional)", dialog));
  const search =
    await within(dialog).findByPlaceholderText("Search computers…");
  await fill(search, "missing");
  await within(dialog).findByText("No matching devices");
  await fill(search, "macbook");
  await within(dialog).findByRole("option", { name: /Ethan's MacBook Pro/ });
  await userEvent.keyboard("{Enter}");
  await expect(within(dialog).findByText("Documents")).resolves.toBeVisible();
});

test.each(["ask", "deny"] as const)(
  "browses project folders when Agent file access is set to %s",
  async (action) => {
    context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
      return respond(200, {
        devices: [
          {
            id: DEVICE_ID,
            displayName: "Build Mac",
            accessAllowed: false,
            accessExpiresAt: null,
            services: [
              {
                service: "fs",
                action,
                expiresAt: null,
              },
            ],
            connections: [
              {
                id: CONNECTION_ID,
                kind: "desktop",
                displayName: "Build Mac",
                lastSeenAt: TIMESTAMP,
              },
            ],
          },
        ],
      });
    });
    mockTunnelNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
    await projectEditor(context, [], { path: "chat" });
    click(await findFastControl("button", "Create Project"));
    const editor = await screen.findByRole("dialog", {
      name: "Create Project",
    });
    click(await findFastControl("button", "Local folder (optional)", editor));
    await fill(
      await within(editor).findByPlaceholderText("Search computers…"),
      "build",
    );
    const device = await within(editor).findByRole("option", {
      name: /Build Mac/,
    });
    if (action === "ask") {
      click(device);
    } else {
      await userEvent.keyboard("{Enter}");
    }
    click(await findFastControl("button", "dev", editor));
    await findFastControl("button", "okou", editor);
    click(await findFastControl("button", "Select “dev”", editor));
    expect(within(editor).getByText("~/dev")).toBeInTheDocument();
  },
);

test.each(["project", "chat"])(
  "the project picker opens the bound node from a %s without leaving the page",
  async (entry) => {
    const local = {
      ...project("Build"),
      connectionId: CONNECTION_ID,
      path: "/Users/ethan/dev/site",
    };
    const thread = chatListThread(905, "Edit site", { projectId: local.id });
    mockChatLifecycle(context, { threadId: thread.id });
    context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
      return respond(200, {
        devices: [
          {
            id: DEVICE_ID,
            displayName: "Build Mac",
            ownerAccess: true,
            supportsResources: true,
            accessAllowed: true,
            accessExpiresAt: null,
            connections: [
              {
                id: CONNECTION_ID,
                kind: "desktop",
                displayName: "Build Mac",
                lastSeenAt: TIMESTAMP,
              },
            ],
          },
        ],
      });
    });
    context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
      return respond(409, {
        error: { code: "HOST_OFFLINE", message: "Offline" },
      });
    });
    const path =
      entry === "chat" ? "/chats/" + thread.id : "/projects/" + local.id;
    await projectEditor(context, [local], { threads: [thread], path });
    click(await findFastControl("button", /Build Mac.*site/));
    click(
      await within(await screen.findByRole("dialog")).findByText("Build Mac"),
    );
    const node = await screen.findByRole("region", { name: "Build Mac" });
    await expect(
      findFastControl("tab", "Dashboard", node),
    ).resolves.toHaveAttribute("aria-selected", "true");
    expect(location.pathname).toBe(path);
  },
);

test("the project menu manages this user's permissions on the bound shared computer", async () => {
  const user = userEvent.setup();
  const fileAccess = installDesktopDevice({
    sharedWithMe: true,
    accessAllowed: false,
  });
  const local = {
    ...project("Build"),
    connectionId: CONNECTION_ID,
    path: "/Users/dev/site",
  };
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, params, respond }) => {
      if (
        params.deviceId === DEVICE_ID &&
        body.service === "control" &&
        body.action === "allow" &&
        body.expiresIn === "1h"
      ) {
        fileAccess.expiresAt = new Date(now() + 3_600_000).toISOString();
      }
      return respond(204);
    },
  );
  await projectEditor(context, [local], { path: "chat" });
  const trigger = await findFastControl("button", "Options for Build");
  trigger.focus();
  await user.keyboard("{Enter}");
  const permissions = await findFastControl("menuitem", "Device permissions");
  await user.keyboard("{ArrowDown}");
  expect(permissions).toHaveFocus();
  await user.keyboard("{Enter}");
  await user.click(await findFastControl("menuitem", "Allow for 1 hour"));
  await waitFor(() => {
    expect(fileAccess.expiresAt).not.toBeNull();
  });
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
});

function showProjectRows() {
  vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockImplementation(
    function (this: HTMLElement) {
      return this.getAttribute("aria-label") === "Chat threads" ? 180 : 0;
    },
  );
}

function findPatch(text: string) {
  return waitFor(() => {
    const preview = document
      .querySelector("diffs-container")
      ?.shadowRoot?.querySelector("pre");
    expect(preview).toHaveTextContent(text);
    return preview;
  });
}

async function openGitReview(
  status: { status: number; body: unknown },
  patch = "",
) {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path, query }) {
      if (path === "/v1/fs/git/status") {
        return status;
      }
      if (path === "/v1/fs/git/diff") {
        return {
          status: 200,
          body: { text: query.get("kind") === "staged" ? "Index edit" : patch },
        };
      }
      if (path === "/v1/fs/git/file") {
        return {
          status: 200,
          body: {
            text: query.get("file") === "literal.txt" ? "Empty file" : "",
          },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  const panel = "?pnl_type=local&pnl_projectId=" + local.id;
  await projectEditor(context, [local], {
    path: "/projects/" + local.id + panel,
  });
  return panel;
}

test("a clean repository before the first commit explains where changes will appear", async () => {
  await openGitReview({
    status: 200,
    body: { branch: "main", oid: null, files: [] },
  });
  await screen.findByText("Edits in this folder will appear here.");
  expect(screen.getByText("No commits yet")).toBeInTheDocument();
  expect(screen.getByText("No changes")).toBeInTheDocument();
});

test("a failed status read explains how to choose a repository", async () => {
  await openGitReview({
    status: 422,
    body: { error: { code: "not_repository" } },
  });
  await screen.findByText("Choose a folder in a Git repository.");
  expect(screen.getByText("Not a Git repository")).toBeInTheDocument();
});

test("a partially staged path stays reviewable when the other group is collapsed", async () => {
  const panel = await openGitReview({
    status: 200,
    body: {
      branch: null,
      oid: "abcd1234",
      files: [
        { path: "src/main.ts", xy: "MM" },
        { path: "conflict.ts", xy: "UU" },
        { path: "empty.txt", xy: "??" },
      ],
    },
  });
  const group = await findFastControl("button", "Unstaged 2");
  expect(screen.getByText("abcd1234")).toBeInTheDocument();
  expect(screen.getByText("Files · 3")).toBeInTheDocument();
  await expect(
    findFastControl("button", "Unstaged · conflict.ts · UU"),
  ).resolves.toBeInTheDocument();
  click(group);
  expect(group).toHaveAttribute("aria-expanded", "false");
  const staged = await findFastControl("button", "Staged · src/main.ts · M");
  click(staged);
  await screen.findByText("Index edit");
  const close = await findFastControl("button", "Close preview");
  close.focus();
  await userEvent.keyboard("{Enter}");
  await waitFor(() => {
    expect(location.search).toBe(panel);
  });
  expect(staged).toHaveFocus();
  expect(group).toHaveAttribute("aria-expanded", "false");
  click(staged);
  const stagedGroup = await findFastControl("button", "Staged 2");
  click(stagedGroup);
  click(await findFastControl("button", "Close preview"));
  expect(stagedGroup).toHaveFocus();
  click(group);
  await expect(
    findFastControl("button", "Unstaged · src/main.ts · M"),
  ).resolves.toBeInTheDocument();
});

test("the Git preview shows source and line numbers across separate hunks", async () => {
  await openGitReview(
    {
      status: 200,
      body: {
        branch: "main",
        oid: "abcd1234",
        files: [{ path: "notes.md", xy: " M" }],
      },
    },
    [
      "diff --git a/notes.md b/notes.md",
      "index abcd123..abcd456 100644",
      "--- a/notes.md",
      "+++ b/notes.md",
      "@@ -17,2 +17,3 @@ Section",
      " first line",
      "--- old",
      "+++ new",
      "+extra",
      "@@ -42 +43 @@",
      "-previous",
      "+current",
      String.raw`\ No newline at end of file`,
      "",
    ].join("\n"),
  );
  click(await findFastControl("button", /notes\.md/));
  const preview = await findPatch("++ new");
  expect(preview).toHaveTextContent("-- old");
  expect(preview).toHaveTextContent("19");
  expect(preview).toHaveTextContent("42");
  expect(preview).toHaveTextContent("43");
  expect(preview).toHaveTextContent(/no newline at end of file/i);
  expect(preview).not.toHaveTextContent(/diff --git|@@|index abcd123/u);
});

test("an empty untracked file distinguishes an empty patch from empty file contents", async () => {
  await openGitReview({
    status: 200,
    body: {
      branch: "main",
      oid: "abcd1234",
      files: [
        { path: "empty.txt", xy: "??" },
        { path: "literal.txt", xy: "??" },
      ],
    },
  });
  click(await findFastControl("button", /empty\.txt/));
  await screen.findByText("No text changes");
  click(await findFastControl("radio", "File"));
  await expect(screen.findByText("Empty file")).resolves.toHaveAttribute(
    "role",
    "status",
  );
  click(await findFastControl("radio", "Diff"));
  await screen.findByText("No text changes");
  click(await findFastControl("button", /literal\.txt/));
  click(await findFastControl("radio", "File"));
  await expect(screen.findByRole("code")).resolves.toHaveTextContent(
    "Empty file",
  );
});

test("a Git link over the artifact library resolves the project binding without a chat", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [], nextCursor: null });
  });
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path, query }) {
      if (path === "/v1/fs/git/status" && query.get("path") === local.path) {
        return {
          status: 200,
          body: {
            branch: "lib/review",
            oid: "12345678",
            files: [{ path: "src/find.ts", xy: ".M" }],
          },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.ProjectGitStatus]: false },
    path: "/artifacts?pnl_type=local&pnl_projectId=" + local.id,
  });
  await findFastControl("button", /find\.ts/);
  expect(location.pathname).toBe("/artifacts");
});

test("with Git shortcuts off an expanded local project still shows its chats without fetching a summary", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  const thread = chatListThread(905, "Change the page", {
    projectId: local.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  const node = mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      throw new Error("Unexpected filesystem request " + path);
    },
  });
  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.ProjectGitStatus]: false },
    threads: [thread],
    path: "/chats/" + thread.id,
  });
  await findFastControl("link", "Change the page");
  expect(
    queryFastControl("button", "Open local workspace for Website"),
  ).toBeNull();
  expect(queryFastControl("button", "Website local")).toBeNull();
  expect(node.fsSessionTickets()).toHaveLength(0);
});

test("opens an independent Git panel connection and reuses it for the patch and file", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  const thread = chatListThread(905, "Change the page", {
    projectId: local.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  const fileResponse = context.mocks.deferred<void>();
  const node = mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    async fs({ path, query }) {
      if (query.get("path") === local.path) {
        if (path === "/v1/fs/git/summary") {
          return {
            status: 200,
            body: { branch: "fix/search", oid: "12345678", count: 1 },
          };
        }
        if (path === "/v1/fs/git/status") {
          return {
            status: 200,
            body: {
              branch: "fix/search",
              oid: "12345678",
              files: [{ path: "src/find.ts", xy: ".M" }],
            },
          };
        }
        if (query.get("file") === "src/find.ts") {
          if (path === "/v1/fs/git/diff" && query.get("kind") === "unstaged") {
            return {
              status: 200,
              body: {
                text: "--- a/src/find.ts\n+++ b/src/find.ts\n@@ -1 +1 @@\n-oldLine\n+newLine\n",
              },
            };
          }
          if (path === "/v1/fs/git/file") {
            await fileResponse.promise;
            return {
              status: 200,
              body: { text: "const newLine = '<span>safe</span>';\n" },
            };
          }
        }
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  await projectEditor(context, [local], {
    threads: [thread],
    path: "/chats/" + thread.id,
  });
  const summary = await findFastControl(
    "button",
    "Open local workspace for Website",
  );
  await within(summary).findByText("fix/search");
  expect(node.fsSessionTickets()).toStrictEqual(["node-ticket-1"]);
  click(await findFastControl("button", "Website local"));
  await findFastControl("button", /find\.ts/);
  expect(node.fsSessionTickets()).toStrictEqual([
    "node-ticket-1",
    "node-ticket-2",
  ]);
  click(await findFastControl("button", /find\.ts/));
  const patch = await findPatch("oldLine");
  expect(patch).toHaveTextContent("newLine");
  const selection = new URLSearchParams(location.search);
  expect(selection.get("pnl_gitFile")).toBe("src/find.ts");
  expect(selection.get("pnl_gitKind")).toBe("unstaged");
  expect(selection.get("pnl_gitView")).toBe("diff");
  click(await findFastControl("radio", "File"));
  expect(new URLSearchParams(location.search).get("pnl_gitView")).toBe("file");
  expect(patch).not.toBeInTheDocument();
  fileResponse.resolve();
  const source = await screen.findByRole("code");
  expect(source).toHaveTextContent("const newLine = '<span>safe</span>';");
  expect(within(source).getByText("const")).toBeInTheDocument();
  const divider = await screen.findByRole("separator", {
    name: "Resize changed files list",
  });
  fireEvent.keyDown(divider, { key: "ArrowDown" });
  expect(divider).toHaveAttribute("aria-valuenow", "43");
  click(summary);
  await waitFor(() => {
    expect(location.search).toBe("?pnl_type=local&pnl_projectId=" + local.id);
  });
  expect(location.pathname).toBe("/chats/" + thread.id);
  const file = await findFastControl("button", /find\.ts/);
  expect(document.querySelector("diffs-container")).toBeNull();
  click(file);
  await findPatch("oldLine");
  await expect(
    screen.findByRole("separator", { name: "Resize changed files list" }),
  ).resolves.toHaveAttribute("aria-valuenow", "43");
  expect(node.fsSessionTickets()).toStrictEqual([
    "node-ticket-1",
    "node-ticket-2",
    "node-ticket-2",
    "node-ticket-2",
    "node-ticket-2",
  ]);
});

test("limits sidebar Git reads to visible folders and releases the computer after each summary", async () => {
  installDesktopDevice();
  showProjectRows();
  const folders = Array.from({ length: 24 }, (_, index) => {
    return {
      ...project("Folder " + index),
      connectionId: index < 3 ? CONNECTION_ID : null,
      path: index < 3 ? HOME + "/folder" + index : null,
      sortOrder: String(index).padStart(3, "0"),
    };
  });
  const node = mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path, query }) {
      if (path === "/v1/fs/git/summary") {
        return {
          status: 200,
          body: {
            branch: "branch-" + query.get("path")?.slice(-1),
            oid: "12345678",
            count: 0,
          },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  await projectEditor(context, folders, {
    featureSwitches: { [FeatureSwitchKey.ProjectGitStatus]: true },
  });
  for (const index of [0, 1, 2]) {
    const header = await findFastControl(
      "button",
      "Show or hide chats in Folder " + index,
    );
    expect(header).toHaveAttribute("aria-expanded", "false");
    click(header);
    await findFastControl("button", "Open local workspace for Folder " + index);
  }
  await screen.findByText("branch-0");
  await expect(
    findFastControl("button", "Open local workspace for Folder 0"),
  ).resolves.toHaveAccessibleDescription("branch-0");
  await screen.findByText("branch-1");
  expect(node.fsSessionTickets()).toStrictEqual([
    "node-ticket-1",
    "node-ticket-2",
  ]);
  expect(node.activeConnections()).toBe(0);
  const viewport = screen.getByLabelText("Chat threads");
  viewport.scrollTop = 500;
  fireEvent.scroll(viewport);
  await waitFor(() => {
    expect(node.activeConnections()).toBe(0);
  });
});

test("a run finishing in an unopened chat refreshes the project panel and summary", async () => {
  showProjectRows();
  const local = {
    ...project("Docs"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/docs",
  };
  const thread = chatListThread(906, "Edit docs", { projectId: local.id });
  const files = [{ path: "intro.md", xy: ".M" }];
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      const head = { branch: "dev", oid: null };
      if (path === "/v1/fs/git/summary") {
        return { status: 200, body: { ...head, count: files.length } };
      }
      if (path === "/v1/fs/git/status") {
        return { status: 200, body: { ...head, files } };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.ProjectGitStatus]: true },
    threads: [thread],
  });
  click(await findFastControl("button", "Show or hide chats in Docs"));
  const summary = await findFastControl(
    "button",
    "Open local workspace for Docs",
  );
  await within(summary).findByText("1");
  click(summary);
  await findFastControl("button", /intro\.md/);
  expect(location.pathname).toBe("/");
  expect(location.search).toBe("?pnl_type=local&pnl_projectId=" + local.id);

  files.push({ path: "install.md", xy: "??" });
  context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
  await within(summary).findByText("2");
  await expect(
    findFastControl("button", /install\.md/),
  ).resolves.toBeInTheDocument();
});

test("message sync keeps the selected diff visible until the refreshed patch arrives", async () => {
  showProjectRows();
  const local = {
    ...project("Search"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/search",
  };
  const thread = chatListThread(909, "Find matches", { projectId: local.id });
  const refreshedPatch = context.mocks.deferred<void>();
  let updated = false;
  const requests: string[] = [];
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    async fs({ path, query }) {
      requests.push(path);
      const files = [{ path: "index.ts", xy: ".M" }];
      if (updated) {
        files.push({ path: "other.ts", xy: ".M" });
      }
      const branch = "dev";
      if (path === "/v1/fs/git/summary") {
        return {
          status: 200,
          body: {
            branch,
            oid: null,
            count: files.length,
            lines: updated
              ? { additions: 23, deletions: 12 }
              : { additions: 1, deletions: 0 },
          },
        };
      }
      if (path === "/v1/fs/git/status") {
        return { status: 200, body: { branch, oid: null, files } };
      }
      if (path === "/v1/fs/git/diff" && query.get("file") === "index.ts") {
        if (updated) {
          await refreshedPatch.promise;
        }
        return {
          status: 200,
          body: {
            text:
              "--- a/index.ts\n+++ b/index.ts\n@@ -1 +1 @@\n-old\n+" +
              (updated ? "afterSync" : "firstEdit") +
              "\n",
          },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  const chatEvents = [
    {
      role: "user" as const,
      content: "Original request",
      createdAt: TIMESTAMP,
      seqId: 1,
      id: crypto.randomUUID(),
      runId: crypto.randomUUID(),
    },
  ];
  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.ProjectGitStatus]: true },
    threads: [thread],
    path: "/chats/" + thread.id,
    chat: { threadId: thread.id, chatEvents },
  });
  const summary = within(
    await findFastControl("button", "Open local workspace for Search"),
  );
  await screen.findByText("Original request");
  await summary.findByText("+1");
  expect(summary.queryByText("−0")).not.toBeInTheDocument();
  click(await findFastControl("button", "Search local"));
  click(await findFastControl("button", /index\.ts/));
  const first = await findPatch("firstEdit");
  chatEvents.push({
    ...chatEvents[0]!,
    seqId: 2,
    content: "Find the new match",
    id: crypto.randomUUID(),
    runId: crypto.randomUUID(),
  });
  const rows = mockChatEventRows(
    normalizeMockChatEvents(chatEvents, thread.id),
  );
  context.mocks.api(chatThreadEventsContract.catchUp, ({ respond }) => {
    return respond(200, {
      events: { [thread.id]: rows.slice(1) },
      notFoundThreads: [],
    });
  });
  updated = true;
  context.mocks.ably.trigger("chatThreadMessageCreated:" + thread.id, {
    threadId: thread.id,
  });
  await screen.findByText("Find the new match");
  await summary.findByText("+23");
  expect(summary.getByText("−12")).toBeInTheDocument();
  await findFastControl("button", /other\.ts/);
  expect(first).toBeInTheDocument();
  refreshedPatch.resolve();
  await findPatch("afterSync");
  expect(first).not.toBeInTheDocument();
  expect(requests).not.toContain("/v1/fs/git/file");
});

test("opening Git from Side Chat replaces it with its own Project while the main chat stays mounted", async () => {
  installDesktopDevice();
  const website = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  const docs = {
    ...project("Docs"),
    connectionId: CONNECTION_ID,
    path: HOME + "/docs",
  };
  const main = chatListThread(920, "Review site", { projectId: website.id });
  const side = chatListThread(921, "Review notes", { projectId: docs.id });
  const node = mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path, query }) {
      const branch =
        query.get("path") === docs.path ? "docs-branch" : "site-branch";
      if (path === "/v1/fs/git/summary") {
        return { status: 200, body: { branch, oid: "12345678", count: 1 } };
      }
      return {
        status: 200,
        body: {
          branch,
          oid: "12345678",
          files: [{ path: branch + ".md", xy: ".M" }],
        },
      };
    },
  });
  await projectEditor(context, [website, docs], {
    featureSwitches: { [FeatureSwitchKey.ProjectGitStatus]: true },
    threads: [main, side],
    path: "/chats/" + main.id + "?pnl_type=chat&pnl_threadId=" + side.id,
  });
  const original = await findFastControl("button", "Website local");
  click(await findFastControl("button", "Docs local"));
  await findFastControl("button", /docs-branch\.md/);
  expect(original).toBeInTheDocument();
  expect(location.pathname).toBe("/chats/" + main.id);
  expect(location.search).toBe("?pnl_type=local&pnl_projectId=" + docs.id);
  expect(queryFastControl("button", "Docs local")).toBeNull();
  expect(node.activeConnections()).toBe(1);
  window.history.back();
  await findFastControl("button", "Docs local");
  expect(original).toBeInTheDocument();
  await waitFor(() => {
    expect(node.activeConnections()).toBe(0);
  });
  window.history.forward();
  await findFastControl("button", /docs-branch\.md/);
  expect(original).toBeInTheDocument();
});

test("shows sidebar agent badges, pins approvals across tabs, and preserves selected diff in URL", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  const thread = chatListThread(930, "Ship local panel", {
    projectId: local.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });

  const resolvedRequests: { id: string; body: unknown }[] = [];
  let pushSessions: ((snapshot: unknown) => void) | null = null;
  const hooks = {
    claude: "ready",
    codex: "ready",
    antigravity: "ready",
  } as const;
  const startedAtMs = now() - 45_000;
  const expiresAtMs = now() + 90_000;

  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      if (path === "/v1/fs/git/summary") {
        return {
          status: 200,
          body: { branch: "feat/local", oid: "12345678", count: 1 },
        };
      }
      if (path === "/v1/fs/git/status") {
        return {
          status: 200,
          body: {
            branch: "feat/local",
            oid: "12345678",
            files: [{ path: "src/app.ts", xy: ".M" }],
          },
        };
      }
      if (path === "/v1/fs/git/diff") {
        return {
          status: 200,
          body: {
            text: "--- a/src/app.ts\n+++ b/src/app.ts\n@@ -1 +1 @@\n-before\n+after\n",
          },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
    localAgent: {
      summary(send) {
        send({
          revision: 1,
          hooks,
          byCwd: [
            {
              cwd: local.path + "/packages/ui",
              waiting: 1,
              running: 1,
              total: 2,
            },
          ],
        });
      },
      sessions(_path, send) {
        pushSessions = send;
        send({
          revision: 1,
          path: local.path,
          hooks,
          approvals: [
            {
              id: "apr-1",
              harness: "claude",
              sessionId: "sess-1",
              toolName: "Bash",
              command: "pnpm test --run",
              createdAtMs: startedAtMs,
              expiresAtMs,
            },
            {
              id: "apr-2",
              harness: "codex",
              sessionId: "sess-2",
              toolName: "Bash",
              command: "git status",
              createdAtMs: startedAtMs + 1000,
              expiresAtMs: expiresAtMs + 1000,
            },
          ],
          sessions: [
            {
              key: "claude:sess-1",
              harness: "claude",
              sessionId: "sess-1",
              cwd: local.path,
              status: "waiting_approval",
              startedAtMs,
              updatedAtMs: startedAtMs + 10_000,
              activity: "pnpm test --run",
              canApprove: true,
              subagents: [
                {
                  id: "sub-1",
                  name: "Codebase search",
                  status: "running",
                  startedAtMs: startedAtMs + 5000,
                },
              ],
            },
            {
              key: "antigravity:sess-3",
              harness: "antigravity",
              sessionId: "sess-3",
              cwd: local.path,
              status: "running",
              startedAtMs,
              updatedAtMs: startedAtMs + 12_000,
              activity: "Editing README.md",
              canApprove: false,
              subagents: [],
            },
          ],
        });
      },
      approve(approvalId, body) {
        resolvedRequests.push({ id: approvalId, body });
        pushSessions?.({
          revision: 2,
          path: local.path,
          hooks,
          approvals: [],
          sessions: [
            {
              key: "claude:sess-1",
              harness: "claude",
              sessionId: "sess-1",
              cwd: local.path,
              status: "running",
              startedAtMs,
              updatedAtMs: now(),
              activity: "Running tests",
              canApprove: true,
              subagents: [],
            },
          ],
          lastResolution: {
            approvalId,
            harness: "claude",
            outcome: "allowed",
            atMs: now(),
          },
        });
        return { status: 200, body: { ok: true } };
      },
    },
  });

  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
    threads: [thread],
    path: "/chats/" + thread.id,
  });

  // Waiting badge overrides running count on the single-line sidebar row.
  const summary = await findFastControl(
    "button",
    "Open local workspace for Website",
  );
  await expect(
    within(summary).findByLabelText("1 waiting for approval"),
  ).resolves.toBeInTheDocument();

  // Open Local Panel from chat header; defaults to Changes because files > 0.
  click(await findFastControl("button", "Website local"));
  await findFastControl("button", /app\.ts/);
  const approvalSlot = await screen.findByTestId("local-agent-approval-slot");
  expect(within(approvalSlot).getByText("Claude Code")).toBeInTheDocument();
  expect(within(approvalSlot).getByText("pnpm test --run")).toBeInTheDocument();
  expect(within(approvalSlot).getByText("+1")).toBeInTheDocument();

  // Select a diff file, switch to Agents tab, and confirm pnl_gitFile is preserved.
  click(await findFastControl("button", /app\.ts/));
  await findPatch("after");
  click(await findFastControl("radio", /Agents/));
  const agentsParams = new URLSearchParams(location.search);
  expect(agentsParams.get("pnl_type")).toBe("local");
  expect(agentsParams.get("pnl_localTab")).toBe("agents");
  expect(agentsParams.get("pnl_gitFile")).toBe("src/app.ts");
  expect(agentsParams.get("pnl_gitKind")).toBe("unstaged");

  // Agents view renders Claude + subagent + Antigravity status-only card.
  await screen.findByText("Codebase search");
  expect(screen.getByText("Antigravity")).toBeInTheDocument();
  expect(screen.getByText("Editing README.md")).toBeInTheDocument();

  // Approving clears the pinned slot and posts decision to svc:local-agent.
  click(await findFastControl("button", "Allow", approvalSlot));
  await waitFor(() => {
    expect(screen.queryByTestId("local-agent-approval-slot")).toBeNull();
  });
  expect(resolvedRequests).toStrictEqual([
    { id: "apr-1", body: { decision: "allow" } },
  ]);

  // Switching back to Changes restores the preserved diff selection.
  click(await findFastControl("radio", /Changes/));
  expect(new URLSearchParams(location.search).get("pnl_localTab")).toBe(
    "changes",
  );
  await findPatch("after");
});

test("defaults to Agents tab when repository is clean and agents are active, or shows hooks setup when missing", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Docs"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/docs",
  };
  const sessionStream: { push?: (snapshot: unknown) => void } = {};
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      if (path === "/v1/fs/git/status") {
        return {
          status: 200,
          body: { branch: "main", oid: "abcdef01", files: [] },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
    localAgent: {
      sessions(_path, send) {
        sessionStream.push = send;
        send({
          revision: 1,
          path: local.path,
          hooks: { claude: "ready", codex: "missing", antigravity: "missing" },
          approvals: [],
          sessions: [
            {
              key: "claude:sess-clean",
              harness: "claude",
              sessionId: "sess-clean",
              cwd: local.path,
              status: "running",
              startedAtMs: now() - 65_000,
              updatedAtMs: now() - 65_000,
              activity: "Reading docs/readme.md",
              canApprove: true,
              subagents: [],
            },
          ],
        });
      },
    },
  });

  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
    path: "/projects/" + local.id + "?pnl_type=local&pnl_projectId=" + local.id,
  });

  // Smart default selects Agents automatically when working tree is clean and an agent is active.
  // Session elapsed time reflects updatedAtMs even when there are no pending approvals.
  await screen.findByText("Reading docs/readme.md");
  expect(screen.getByText("1m")).toBeInTheDocument();
  await expect(findFastControl("radio", /Agents/)).resolves.toHaveAttribute(
    "aria-checked",
    "true",
  );

  // When agents clear mid-session, stay on Agents (no tab yank) and on Mac Desktop
  // guide users to Settings -> Permissions instead of a CLI command.
  sessionStream.push?.({
    revision: 2,
    path: local.path,
    hooks: {
      claude: "missing",
      codex: "missing",
      antigravity: "cli_not_found",
    },
    approvals: [],
    sessions: [],
  });
  await screen.findByText("Coding Agents not enabled");
  await expect(findFastControl("radio", /Agents/)).resolves.toHaveAttribute(
    "aria-checked",
    "true",
  );
  expect(
    screen.getByText(
      "Open Okou on your Mac, go to Settings → Permissions, and enable Coding Agents.",
    ),
  ).toBeInTheDocument();
  expect(screen.queryByText("okou-node doctor --fix")).toBeNull();
  expect(
    screen.getByText(
      "/Applications/Okou.app/Contents/Helpers/okou-node doctor --fix",
    ),
  ).toBeInTheDocument();

  // Outdated hooks on Desktop ask the user to update Coding Agents.
  sessionStream.push?.({
    revision: 3,
    path: local.path,
    hooks: {
      claude: "outdated",
      codex: "cli_not_found",
      antigravity: "cli_not_found",
    },
    approvals: [],
    sessions: [],
  });
  await screen.findByText("Coding Agents update needed");

  // When no supported CLIs exist on the computer, explain that instead of prompting hook setup.
  sessionStream.push?.({
    revision: 4,
    path: local.path,
    hooks: {
      claude: "cli_not_found",
      codex: "cli_not_found",
      antigravity: "cli_not_found",
    },
    approvals: [],
    sessions: [],
  });
  await screen.findByText("No supported coding agents found");
});

test("retries a lost agent stream and prompts for a node update on refusal", async () => {
  showProjectRows();
  installDesktopDevice({ kind: "standalone" });
  const local = {
    ...project("Server"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/server",
  };
  let attempts = 0;
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs: homeFolderFs,
    localAgent: {
      rejectSession() {
        attempts++;
        return attempts === 1 ? "reset" : "refused";
      },
    },
  });

  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
    path: `/projects/${local.id}?pnl_type=local&pnl_projectId=${local.id}&pnl_localTab=agents`,
  });

  await screen.findByText("Update Okou Node to view local agents");
  expect(attempts).toBe(2);
});

test("shows standalone CLI hook setup and update guidance for standalone nodes", async () => {
  showProjectRows();
  installDesktopDevice({ kind: "standalone" });
  const local = {
    ...project("Server"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/server",
  };
  const sessionStream: { push?: (snapshot: unknown) => void } = {};
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      if (path === "/v1/fs/git/status") {
        return {
          status: 200,
          body: { branch: "main", oid: "abcdef01", files: [] },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
    localAgent: {
      sessions(_path, send) {
        sessionStream.push = send;
        send({
          revision: 1,
          path: local.path,
          hooks: {
            claude: "missing",
            codex: "cli_not_found",
            antigravity: "cli_not_found",
          },
          approvals: [],
          sessions: [],
        });
      },
    },
  });

  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
    path:
      "/projects/" +
      local.id +
      "?pnl_type=local&pnl_projectId=" +
      local.id +
      "&pnl_localTab=agents",
  });

  await screen.findByText("Hooks not installed");
  expect(screen.getByText("okou-node doctor --fix")).toBeInTheDocument();

  sessionStream.push?.({
    revision: 2,
    path: local.path,
    hooks: {
      claude: "outdated",
      codex: "cli_not_found",
      antigravity: "cli_not_found",
    },
    approvals: [],
    sessions: [],
  });
  await screen.findByText("Hooks need an update");
  expect(screen.getByText("okou-node doctor --fix")).toBeInTheDocument();
});

test("recovers local agent sidebar badge after an initial 409 HOST_OFFLINE response", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  const thread = chatListThread(931, "Recover offline node", {
    projectId: local.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });

  const firstOfflineAttempt = context.mocks.deferred<void>();
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    firstOfflineAttempt.resolve();
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "The computer is offline" },
    });
  });

  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
    threads: [thread],
    path: "/chats/" + thread.id,
  });

  await firstOfflineAttempt.promise;

  // Bring the computer back online; 409 HOST_OFFLINE must not have blacklisted it.
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      if (path === "/v1/fs/git/summary") {
        return {
          status: 200,
          body: { branch: "main", oid: "12345678", count: 0 },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
    localAgent: {
      summary(send) {
        send({
          revision: 1,
          hooks: { claude: "ready", codex: "missing", antigravity: "missing" },
          byCwd: [{ cwd: local.path, waiting: 1, running: 0, total: 1 }],
        });
      },
    },
  });

  // Hide and restore tab visibility so summary streams reconnect immediately without waiting 5s.
  const hiddenSpy = vi.spyOn(document, "hidden", "get");
  hiddenSpy.mockReturnValue(true);
  document.dispatchEvent(new Event("visibilitychange"));
  hiddenSpy.mockReturnValue(false);
  document.dispatchEvent(new Event("visibilitychange"));
  hiddenSpy.mockRestore();

  const summary = await findFastControl(
    "button",
    "Open local workspace for Website",
  );
  await expect(
    within(summary).findByLabelText("1 waiting for approval"),
  ).resolves.toBeInTheDocument();
});

test("preserves deny reason draft and shows an error alert when an approval request fails", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  const hooks = {
    claude: "ready",
    codex: "ready",
    antigravity: "ready",
  } as const;
  const resolvedRequests: { id: string; body: unknown }[] = [];
  let pushSessions: ((snapshot: unknown) => void) | null = null;
  let attempts = 0;

  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      if (path === "/v1/fs/git/status") {
        return {
          status: 200,
          body: { branch: "main", oid: "12345678", files: [] },
        };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
    localAgent: {
      sessions(_path, send) {
        pushSessions = send;
        send({
          revision: 1,
          path: local.path,
          hooks,
          approvals: [
            {
              id: "apr-err-1",
              harness: "claude",
              sessionId: "sess-err-1",
              toolName: "Bash",
              command: "rm -rf dist",
              createdAtMs: now() - 5000,
              expiresAtMs: now() + 60_000,
            },
          ],
          sessions: [
            {
              key: "claude:sess-err-1",
              harness: "claude",
              sessionId: "sess-err-1",
              cwd: local.path,
              status: "waiting_approval",
              startedAtMs: now() - 5000,
              updatedAtMs: now(),
              activity: "rm -rf dist",
              canApprove: true,
              subagents: [],
            },
          ],
        });
      },
      approve(approvalId, body) {
        attempts += 1;
        resolvedRequests.push({ id: approvalId, body });
        if (attempts === 1) {
          return { status: 500, body: { error: { code: "internal" } } };
        }
        pushSessions?.({
          revision: 2,
          path: local.path,
          hooks,
          approvals: [],
          sessions: [],
        });
        return { status: 200, body: { ok: true } };
      },
    },
  });

  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
    path: "/projects/" + local.id + "?pnl_type=local&pnl_projectId=" + local.id,
  });

  const approvalSlot = await screen.findByTestId("local-agent-approval-slot");
  click(await findFastControl("button", "Reason", approvalSlot));
  const reasonInput =
    within(approvalSlot).getByPlaceholderText("Reason (optional)");
  await userEvent.type(reasonInput, "Keep dist folder{Enter}");

  await expect(
    within(approvalSlot).findByRole("alert"),
  ).resolves.toHaveTextContent(
    "Could not send decision. Try again or respond in the terminal.",
  );
  expect(reasonInput).toHaveValue("Keep dist folder");

  // Retrying via form submit succeeds and clears the approval slot.
  await userEvent.type(reasonInput, "{Enter}");
  await waitFor(() => {
    expect(screen.queryByTestId("local-agent-approval-slot")).toBeNull();
  });
  expect(resolvedRequests).toStrictEqual([
    {
      id: "apr-err-1",
      body: { decision: "deny", message: "Keep dist folder" },
    },
    {
      id: "apr-err-1",
      body: { decision: "deny", message: "Keep dist folder" },
    },
  ]);
});

test("renders failure state instead of hanging when Git status payload fails schema validation", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("BrokenRepo"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/broken",
  };
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path }) {
      if (path === "/v1/fs/git/status") {
        return { status: 200, body: { unexpected: true } };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });

  await projectEditor(context, [local], {
    featureSwitches: { [FeatureSwitchKey.LocalCodingAgents]: true },
    path: "/projects/" + local.id + "?pnl_type=local&pnl_projectId=" + local.id,
  });

  await expect(
    screen.findByText("Could not read changes"),
  ).resolves.toBeInTheDocument();
  await expect(findFastControl("radio", /Changes/)).resolves.toHaveAttribute(
    "aria-checked",
    "true",
  );
});

test("shows Git panel by default while hiding local coding agent entry points when localCodingAgents is off", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: HOME + "/dev/site",
  };
  const thread = chatListThread(940, "Check git panel defaults", {
    projectId: local.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  mockTunnelNode(context, {
    nodeId: CONNECTION_ID,
    fs({ path, query }) {
      if (query.get("path") === local.path) {
        if (path === "/v1/fs/git/summary") {
          return {
            status: 200,
            body: { branch: "main", oid: "12345678", count: 1 },
          };
        }
        if (path === "/v1/fs/git/status") {
          return {
            status: 200,
            body: {
              branch: "main",
              oid: "12345678",
              files: [{ path: "src/app.ts", xy: ".M" }],
            },
          };
        }
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
    localAgent: {
      summary() {
        throw new Error("Unexpected local-agent summary stream");
      },
      sessions() {
        throw new Error("Unexpected local-agent sessions stream");
      },
    },
  });

  await projectEditor(context, [local], {
    threads: [thread],
    path:
      "/chats/" +
      thread.id +
      "?pnl_type=local&pnl_projectId=" +
      local.id +
      "&pnl_localTab=agents",
  });

  const summary = await findFastControl(
    "button",
    "Open local workspace for Website",
  );
  await within(summary).findByText("main");
  await findFastControl("button", "Website local");
  await findFastControl("button", /app\.ts/);
  expect(queryFastControl("radio", /Changes/)).toBeNull();
  expect(queryFastControl("radio", /Agents/)).toBeNull();
  expect(screen.queryByTestId("local-agent-approval-slot")).toBeNull();
});
