import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { workflowsCollectionContract } from "@okouai/api-contracts/contracts/workflows";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  type Project,
  projectsContract,
} from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { mockTunnelNode } from "../../../__tests__/node-tunnel-fixture.ts";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { now } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  composerWorkflow,
  findComposerEditor,
} from "./chat-composer-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";

const context = testContext();
const DEVICE_ID = "11111111-1111-4111-8111-111111111111";
const TIMESTAMP = "2026-12-10T05:00:00.000Z";
const HOME = "/Users/ethan";
const HOME_FOLDERS: ReadonlyMap<string, readonly string[]> = new Map([
  [HOME, ["Documents", "Private", "dev"]],
  [`${HOME}/dev`, ["okou"]],
]);

function installDesktopDevice(options?: {
  readonly accessAllowed?: boolean;
  readonly sharedWithMe?: boolean;
}) {
  const fileAccess = {
    expiresAt:
      (options?.accessAllowed ?? true) ? "2099-01-01T00:00:00.000Z" : null,
  };
  const kind = "desktop" as const;
  mockDeviceDirectory(context, () => {
    const { expiresAt } = fileAccess;
    return {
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
              id: DEVICE_ID,
              kind,
              displayName: "Ethan's MacBook Pro",
              lastSeenAt: TIMESTAMP,
            },
          ],
        },
      ],
    };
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
    deviceId: DEVICE_ID,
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
      deviceId: body.deviceId,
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
    deviceId: DEVICE_ID,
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

test("Skills distinguishes same-name Okou and folder commands in the slash menu", async () => {
  installDesktopDevice();
  const local = {
    ...project("Local repo"),
    deviceId: DEVICE_ID,
    path: "/Users/ethan/dev/okou",
  };
  const name = "folder-recap";
  const workflow = composerWorkflow(name, null);
  context.mocks.api(workflowsCollectionContract.composer, ({ respond }) => {
    return respond(200, [workflow]);
  });
  context.mocks.api(projectsContract.skills, ({ params, respond }) => {
    return respond(200, {
      projectId: params.id,
      revision: "1:0",
      skills: [
        {
          name,
          description: "Summarize",
          argumentHint: null,
          path: ".agents/skills/folder-recap/SKILL.md",
          scope: "workspace",
        },
      ],
    });
  });
  await projectEditor(context, [local], {
    path: "/projects/" + local.id,
    featureSwitches: { [FeatureSwitchKey.WorkflowAsSkills]: true },
  });
  const editor = await findComposerEditor();
  await userEvent.click(editor);
  await userEvent.keyboard("/folder");
  const menu = await screen.findByTestId("slash-workflow-menu");
  await findFastControl("button", /folder-recap.*Project skill/, menu);
  click(await findFastControl("button", /folder-recap.*Okou skill/, menu));
  expect(editor).toHaveTextContent("/folder-recap");
});

test("lists a computer's folders through the node tunnel and opens a subfolder", async () => {
  installDesktopDevice();
  mockTunnelNode(context, { nodeId: DEVICE_ID, fs: homeFolderFs });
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
  mockTunnelNode(context, { nodeId: DEVICE_ID, fs: homeFolderFs });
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
  mockTunnelNode(context, { nodeId: DEVICE_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();

  click(await findFastControl("button", "Private", dialog));

  await expect(
    within(dialog).findByText("Permission denied for this folder."),
  ).resolves.toBeInTheDocument();
});

test("keeps browsing folders after the node tunnel connection drops", async () => {
  installDesktopDevice();
  const node = mockTunnelNode(context, {
    nodeId: DEVICE_ID,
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
    nodeId: DEVICE_ID,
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

test("IME preedit preserves the in-flight file search for an unchanged @ mention", async () => {
  installDesktopDevice();
  const searching = context.mocks.deferred<void>();
  const results = context.mocks.deferred<void>();
  let filesMoved = false;
  mockTunnelNode(context, {
    nodeId: DEVICE_ID,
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
    deviceId: DEVICE_ID,
    path: `${HOME}/dev/okou`,
  };
  const thread = chatListThread(902, "Review the docs", {
    projectId: localProject.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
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
    deviceId: DEVICE_ID,
    path: "/Users/ethan/dev/gfw",
  };
  const thread = chatListThread(902, "Build site", {
    projectId: localProject.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  let expiresAt: string | null = null;
  mockDeviceDirectory(context, () => {
    return {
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
              id: DEVICE_ID,
              kind: "desktop",
              supportsRemoteDesktop: true,
              supportsTerminal: true,
              displayName: "Build Mac",
              lastSeenAt: TIMESTAMP,
            },
          ],
        },
      ],
    };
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
    deviceId: DEVICE_ID,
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

test("browses project folders when Agent file access is set to deny", async () => {
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: DEVICE_ID,
          displayName: "Build Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          services: [
            {
              service: "fs",
              action: "deny",
              expiresAt: null,
            },
          ],
          connections: [
            {
              id: DEVICE_ID,
              kind: "desktop",
              displayName: "Build Mac",
              lastSeenAt: TIMESTAMP,
            },
          ],
        },
      ],
    };
  });
  mockTunnelNode(context, { nodeId: DEVICE_ID, fs: homeFolderFs });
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
  await within(editor).findByRole("option", {
    name: /Build Mac/,
  });
  await userEvent.keyboard("{Enter}");
  click(await findFastControl("button", "dev", editor));
  await findFastControl("button", "okou", editor);
  click(await findFastControl("button", "Select “dev”", editor));
  expect(within(editor).getByText("~/dev")).toBeInTheDocument();
});

test("the project picker opens the bound node from a chat without leaving the page", async () => {
  const local = {
    ...project("Build"),
    deviceId: DEVICE_ID,
    path: "/Users/ethan/dev/site",
  };
  const thread = chatListThread(905, "Edit site", { projectId: local.id });
  mockChatLifecycle(context, { threadId: thread.id });
  mockDeviceDirectory(context, () => {
    return {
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
              id: DEVICE_ID,
              kind: "desktop",
              displayName: "Build Mac",
              lastSeenAt: TIMESTAMP,
            },
          ],
        },
      ],
    };
  });
  context.mocks.api(nodeTunnelContract.connectV3, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "Offline" },
    });
  });
  const path = "/chats/" + thread.id;
  await projectEditor(context, [local], { threads: [thread], path });
  click(await findFastControl("button", /Build Mac.*site/));
  click(
    await within(await screen.findByRole("dialog")).findByText("Build Mac"),
  );
  const node = await screen.findByRole("region", { name: "Build Mac" });
  await expect(
    findFastControl("button", "Dashboard", node),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe(path);
});

test("the project menu manages this user's permissions on the bound shared computer", async () => {
  const user = userEvent.setup();
  const fileAccess = installDesktopDevice({
    sharedWithMe: true,
    accessAllowed: false,
  });
  const local = {
    ...project("Build"),
    deviceId: DEVICE_ID,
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

function projectPanel(id: string) {
  return `?pnl_type=node&pnl_tool=project&pnl_deviceId=${DEVICE_ID}&pnl_projectId=${id}`;
}

async function openGitReview(
  status: { status: number; body: unknown },
  patch = "",
) {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    deviceId: DEVICE_ID,
    path: HOME + "/dev/site",
  };
  mockTunnelNode(context, {
    nodeId: DEVICE_ID,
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
  const panel = projectPanel(local.id);
  await projectEditor(context, [local], {
    path: "/projects/" + local.id + panel,
  });
  return panel;
}

test("the project menu lists only folders on this computer and discards the previous file", async () => {
  installDesktopDevice();
  const site = {
    ...project("Website"),
    deviceId: DEVICE_ID,
    path: HOME + "/site",
  };
  const docs = {
    ...project("Docs"),
    deviceId: DEVICE_ID,
    path: HOME + "/docs",
  };
  const other = {
    ...project("Another laptop"),
    deviceId: crypto.randomUUID(),
    path: site.path,
  };
  mockTunnelNode(context, {
    nodeId: DEVICE_ID,
    fs({ path, query }) {
      if (path === "/v1/fs/git/status") {
        return {
          status: 200,
          body: {
            branch: query.get("path") === site.path ? "site-edit" : "docs-edit",
            oid: "abcd1234",
            files: [{ path: "README.md", xy: ".M" }],
          },
        };
      }
      if (path === "/v1/fs/git/diff") {
        return { status: 200, body: { text: "Site changes" } };
      }
      return { status: 404, body: {} };
    },
  });
  await projectEditor(context, [site, docs, other, project("No folder")], {
    path: "/artifacts" + projectPanel(site.id),
  });
  await screen.findByText("site-edit");
  click(await findFastControl("button", /README.md/u));
  await screen.findByText("Site changes");
  const user = userEvent.setup();
  const trigger = await findFastControl("button", "Website");
  trigger.focus();
  await user.keyboard("{Enter}");
  const menu = await screen.findByRole("menu");
  expect(
    within(menu).getByText(site.path).closest('[role="menuitemradio"]'),
  ).toHaveAttribute("aria-checked", "true");
  expect(within(menu).queryByText(other.name)).toBeNull();
  expect(within(menu).queryByText("No folder")).toBeNull();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
  await user.click(trigger);
  await user.click(
    within(await screen.findByRole("menu")).getByText(docs.path),
  );
  await screen.findByText("docs-edit");
  expect(screen.queryByRole("menu")).toBeNull();
  expect(location.search).toBe(projectPanel(docs.id));
  expect(screen.queryByText("Site changes")).toBeNull();
  expect(queryFastControl("radio", "Diff")).toBeNull();
});

test("a project link cannot open a different computer's folder", async () => {
  installDesktopDevice();
  const other = {
    ...project("Private"),
    deviceId: crypto.randomUUID(),
    path: HOME + "/private",
  };
  await projectEditor(context, [other], {
    path: "/artifacts" + projectPanel(other.id),
  });
  await screen.findByText("No connected folder is available for this project.");
  expect(screen.queryByText(other.path)).toBeNull();
});

test("Git recovers from a failed initial connection via Retry without reopening the panel", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    deviceId: DEVICE_ID,
    path: HOME + "/dev/site",
  };
  mockTunnelNode(context, {
    nodeId: DEVICE_ID,
    fs() {
      return {
        status: 200,
        body: { branch: "main", oid: "abcd1234", files: [] },
      };
    },
  });
  const allowConnection = context.mocks.deferred<void>();
  let requests = 0;
  context.mocks.http.post("*" + nodeTunnelContract.connectV3.path, async () => {
    requests++;
    if (requests === 1) {
      return HttpResponse.json(
        {
          error: {
            code: "INTERNAL_SERVER_ERROR",
            message: "Connection failed",
          },
        },
        { status: 500 },
      );
    }
    await allowConnection.promise;
    return undefined;
  });
  await projectEditor(context, [local], {
    path: "/artifacts" + projectPanel(local.id),
  });
  await screen.findByText("Could not read changes");
  click(await findFastControl("button", "Retry"));
  allowConnection.resolve();
  await expect(screen.findByText("No changes")).resolves.toBeInTheDocument();
  expect(requests).toBe(2);
});

test("Git recovers in place when the first connection fails and the host comes back", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    deviceId: DEVICE_ID,
    path: HOME + "/dev/site",
  };
  let available = false;
  mockTunnelNode(context, {
    nodeId: DEVICE_ID,
    controlAvailable() {
      return available;
    },
    fs({ path }) {
      if (path === "/v1/fs/git/status") {
        return { status: 200, body: { branch: "main", oid: null, files: [] } };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  await projectEditor(context, [local], {
    path: "/projects/" + local.id + projectPanel(local.id),
  });
  await screen.findByText("Could not read changes");

  available = true;
  context.mocks.ably.trigger("computerUseHostsChanged");
  await screen.findByText("Edits in this folder will appear here.");
  expect(screen.queryByText("Could not read changes")).toBeNull();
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

test("opens an independent Git panel connection and reuses it for the patch and file", async () => {
  showProjectRows();
  installDesktopDevice();
  const local = {
    ...project("Website"),
    deviceId: DEVICE_ID,
    path: HOME + "/dev/site",
  };
  const thread = chatListThread(905, "Change the page", {
    projectId: local.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  const fileResponse = context.mocks.deferred<void>();
  const node = mockTunnelNode(context, {
    nodeId: DEVICE_ID,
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
  expect(selection.get("pnl_file")).toBe("src/find.ts");
  expect(selection.get("pnl_change")).toBe("unstaged");
  expect(selection.get("pnl_view")).toBe("diff");
  click(await findFastControl("radio", "File"));
  expect(new URLSearchParams(location.search).get("pnl_view")).toBe("file");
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
    expect(location.search).toBe(projectPanel(local.id));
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

test("a run finishing in an unopened chat refreshes the project panel and summary", async () => {
  installDesktopDevice();
  showProjectRows();
  const local = {
    ...project("Docs"),
    deviceId: DEVICE_ID,
    path: HOME + "/dev/docs",
  };
  const thread = chatListThread(906, "Edit docs", { projectId: local.id });
  const files = [{ path: "intro.md", xy: ".M" }];
  const reading = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  const delivered = context.mocks.deferred<void>();
  mockTunnelNode(context, {
    nodeId: DEVICE_ID,
    async fs({ path }) {
      const head = { branch: "dev", oid: null };
      if (path === "/v1/fs/git/summary") {
        return { status: 200, body: { ...head, count: files.length } };
      }
      if (path === "/v1/fs/git/status") {
        const snapshot = files.slice();
        if (snapshot.length === 2) {
          reading.resolve();
          await release.promise;
          delivered.resolve();
        }
        return { status: 200, body: { ...head, files: snapshot } };
      }
      return { status: 404, body: { error: { code: "not_found" } } };
    },
  });
  await projectEditor(context, [local], {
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
  expect(location.search).toBe(projectPanel(local.id));

  files.push({ path: "install.md", xy: "??" });
  context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
  await reading.promise;
  await within(summary).findByText("2");
  files.push({ path: "deploy.md", xy: "??" });
  context.mocks.ably.trigger("chatRunFinished", { threadId: thread.id });
  try {
    await within(summary).findByText("3");
    await findFastControl("button", /deploy\.md/);
  } finally {
    release.resolve();
  }
  await delivered.promise;
  click(await findFastControl("button", /deploy\.md/));
  expect(new URLSearchParams(location.search).get("pnl_file")).toBe(
    "deploy.md",
  );
  await expect(
    findFastControl("button", /install\.md/),
  ).resolves.toBeInTheDocument();
});

test("opening Git from Side Chat replaces it with its own Project while the main chat stays mounted", async () => {
  installDesktopDevice();
  const website = {
    ...project("Website"),
    deviceId: DEVICE_ID,
    path: HOME + "/dev/site",
  };
  const docs = {
    ...project("Docs"),
    deviceId: DEVICE_ID,
    path: HOME + "/docs",
  };
  const main = chatListThread(920, "Review site", { projectId: website.id });
  const side = chatListThread(921, "Review notes", { projectId: docs.id });
  const node = mockTunnelNode(context, {
    nodeId: DEVICE_ID,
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
    threads: [main, side],
    path: "/chats/" + main.id + "?pnl_type=chat&pnl_threadId=" + side.id,
  });
  const original = await findFastControl("button", "Website local");
  click(await findFastControl("button", "Docs local"));
  await findFastControl("button", /docs-branch\.md/);
  expect(original).toBeInTheDocument();
  expect(location.pathname).toBe("/chats/" + main.id);
  expect(location.search).toBe(projectPanel(docs.id));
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
