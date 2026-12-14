import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { mockRelayNode } from "../../../__tests__/node-tunnel-fixture.ts";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow, mockNow, now } from "../../../lib/time.ts";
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
}) {
  const fileAccess = {
    expiresAt:
      (options?.accessAllowed ?? true) ? "2099-01-01T00:00:00.000Z" : null,
  };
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
              kind: "desktop",
              displayName: "Ethan's MacBook Pro",
              lastSeenAt: TIMESTAMP,
              sshDependencyIds: [],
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

async function openComputerFolders(): Promise<HTMLElement> {
  await projectEditor(context, [], { path: "chat" });
  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Local folder (optional)", dialog));
  click(
    await within(dialog).findByRole("option", { name: "Ethan's MacBook Pro" }),
  );
  return dialog;
}

test("creates a local-folder Project from the sidebar dialog", async () => {
  installDesktopDevice();
  let createdId: string | undefined;
  let capturedBody: {
    readonly name: string;
    readonly connectionId?: string;
    readonly path?: string;
  } | null = null;

  await projectEditor(context, [], { path: "chat" });
  context.mocks.api(projectsContract.create, ({ body, respond }) => {
    createdId = body.id;
    capturedBody = {
      name: body.name,
      connectionId: body.connectionId,
      path: body.path,
    };
    return respond(201, {
      id: body.id,
      name: body.name,
      connectionId: body.connectionId ?? null,
      path: body.path ?? null,
      createdAt: TIMESTAMP,
      updatedAt: TIMESTAMP,
    });
  });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });

  click(await findFastControl("button", "Local folder (optional)", dialog));
  click(
    await within(dialog).findByRole("option", { name: "Ethan's MacBook Pro" }),
  );
  click(await findFastControl("button", "Enter path", dialog));
  await fill(
    within(dialog).getByLabelText("Folder path"),
    "/Users/ethan/dev/okou-app",
  );
  click(await findFastControl("button", "Select folder", dialog));

  // Selecting a folder auto-fills an empty project name from its basename.
  expect(within(dialog).getByLabelText("Project name")).toHaveValue("okou-app");

  click(await findFastControl("button", "Create project", dialog));
  await waitFor(() => {
    expect(location.pathname).toBe("/projects/" + createdId);
    expect(capturedBody).toStrictEqual({
      name: "okou-app",
      connectionId: CONNECTION_ID,
      path: "/Users/ethan/dev/okou-app",
    });
  });
});

test("a rejected folder binding keeps the selected path and name available for retry", async () => {
  installDesktopDevice();
  mockRelayNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();
  click(await findFastControl("button", "dev", dialog));
  await findFastControl("button", "okou", dialog);
  click(await findFastControl("button", "Select “dev”", dialog));
  await fill(within(dialog).getByLabelText("Project name"), "Release");
  let reject = true;
  context.mocks.api(projectsContract.create, ({ body, respond }) => {
    if (reject) {
      return respond(409, {
        error: { code: "CONFLICT", message: "Folder unavailable" },
      });
    }
    return respond(201, {
      ...project(body.name),
      id: body.id,
      connectionId: body.connectionId,
      path: body.path,
    });
  });
  click(await findFastControl("button", "Create project", dialog));
  await within(dialog).findByText("Could not save Project");
  expect(within(dialog).getByLabelText("Project name")).toHaveValue("Release");
  expect(within(dialog).getByText("~/dev")).toBeInTheDocument();
  reject = false;
  click(await findFastControl("button", "Create project", dialog));
  await screen.findByLabelText("Remove Release");
});

test("reports an offline computer from the node tunnel instead of falling back to the directory pipe", async () => {
  installDesktopDevice();
  context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "The computer is offline" },
    });
  });
  await projectEditor(context, [], { path: "chat" });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Local folder (optional)", dialog));
  click(
    await within(dialog).findByRole("option", { name: "Ethan's MacBook Pro" }),
  );

  await expect(
    within(dialog).findByText("Computer is offline."),
  ).resolves.toBeInTheDocument();
});

test("lists a computer's folders through the node tunnel and opens a subfolder", async () => {
  installDesktopDevice();
  mockRelayNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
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

test("shows the node's permission error for a folder it cannot read", async () => {
  installDesktopDevice();
  mockRelayNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();

  click(await findFastControl("button", "Private", dialog));

  await expect(
    within(dialog).findByText("Permission denied for this folder."),
  ).resolves.toBeInTheDocument();
});

test("keeps browsing folders after the node tunnel connection drops", async () => {
  installDesktopDevice();
  const node = mockRelayNode(context, {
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
  const node = mockRelayNode(context, {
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

test("renews the ticket of a live node tunnel session before it expires", async () => {
  let clock = new Date(TIMESTAMP).getTime();
  mockNow(() => {
    return clock;
  }, context.signal);
  installDesktopDevice();
  const node = mockRelayNode(context, {
    nodeId: CONNECTION_ID,
    fs: homeFolderFs,
  });
  const dialog = await openComputerFolders();
  const dev = await findFastControl("button", "dev", dialog);

  // Twenty seconds before the five-minute ticket expires: inside the client's
  // renewal margin, with the session still open.
  clock += 280_000;
  click(dev);

  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
  // The client re-authenticated the open session and sent the new ticket.
  expect(node.reauthTickets()).toContain("node-ticket-2");
  expect(node.requestBearers().at(-1)).toBe("node-ticket-2");
});

/**
 * A computer the browser reaches through the relay. Every wake the node
 * misses moves the elapsed-time clock past the longest relay window, so the
 * client gives up on that pipe at once.
 */
function installRelayNode(answersWake: (wake: number) => boolean): void {
  let elapsed = 0;
  mockMonotonicNow(() => {
    return elapsed;
  }, context.signal);
  mockRelayNode(context, {
    nodeId: CONNECTION_ID,
    fs: homeFolderFs,
    answersWake,
    onMissedWake: () => {
      elapsed += 10_000;
    },
  });
}

test("browses a shared computer without agent approval after a missed relay wake", async () => {
  installDesktopDevice({ accessAllowed: false, sharedWithMe: true });
  installRelayNode((wake) => {
    return wake > 1;
  });
  const dialog = await openComputerFolders();

  await expect(
    findFastControl("button", "dev", dialog),
  ).resolves.toBeInTheDocument();
  expect(within(dialog).getByText("~")).toBeInTheDocument();
});

test("reports a timeout when a computer answers none of the relay wakes", async () => {
  installDesktopDevice();
  installRelayNode(() => {
    return false;
  });
  const dialog = await openComputerFolders();

  await expect(
    within(dialog).findByText("Timed out reading folders."),
  ).resolves.toBeInTheDocument();
});

test("reports a timeout when the node does not answer a folder request in time", async () => {
  installDesktopDevice();
  let elapsed = 0;
  mockMonotonicNow(() => {
    return elapsed;
  }, context.signal);
  mockRelayNode(context, {
    nodeId: CONNECTION_ID,
    fs: (request) => {
      return request.query.get("path") === `${HOME}/dev`
        ? null
        : homeFolderFs(request);
    },
    // The node holds the request past the 16 s budget of a node request.
    onUnansweredRequest: () => {
      elapsed += 20_000;
    },
  });
  const dialog = await openComputerFolders();

  click(await findFastControl("button", "dev", dialog));

  await expect(
    within(dialog).findByText("Timed out reading folders."),
  ).resolves.toBeInTheDocument();
});

test("suggests the local folder's files for an @ mention through the node tunnel", async () => {
  installDesktopDevice();
  mockRelayNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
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

  await fill(await findComposerEditor(), "@read");

  const menu = await screen.findByTestId("chat-thread-suggestion-menu");
  await expect(
    within(menu).findByText("README.md"),
  ).resolves.toBeInTheDocument();
  expect(within(menu).getByText("docs/readme")).toBeInTheDocument();
});

test("offers the existing project instead of creating a duplicate when selecting a folder already linked to an existing Project", async () => {
  installDesktopDevice();
  const existing = {
    ...project("Okou Repo"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/okou",
  };
  await projectEditor(context, [existing], { path: "chat" });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });

  click(await findFastControl("button", "Local folder (optional)", dialog));
  click(
    await within(dialog).findByRole("option", { name: "Ethan's MacBook Pro" }),
  );
  click(await findFastControl("button", "Enter path", dialog));
  await fill(
    within(dialog).getByLabelText("Folder path"),
    "/Users/ethan/dev/okou",
  );
  click(await findFastControl("button", "Select folder", dialog));

  const alert = await within(dialog).findByRole("alert");
  expect(alert).toHaveTextContent(
    'This folder is already linked to "Okou Repo".',
  );
  expect(queryFastControl("button", "Create project", dialog)).toBeNull();

  click(await findFastControl("button", "Open project", dialog));
  await waitFor(() => {
    expect(location.pathname).toBe(`/projects/${existing.id}`);
  });
});

test("renders a segmented Project and read-only local folder chip on a new chat and clears both on remove", async () => {
  installDesktopDevice({ accessAllowed: true });
  const localProject = {
    ...project("Health"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/Downloads",
  };
  await projectEditor(context, [localProject], {
    path: `/projects/${localProject.id}`,
  });

  const removeButton = await findFastControl("button", "Remove Health");
  const folderSegment = await screen.findByTestId(
    "composer-project-local-folder",
  );
  expect(folderSegment).toHaveTextContent("Downloads");
  expect(folderSegment.closest("button")).toBeNull();

  const user = userEvent.setup();
  await user.hover(folderSegment);
  await waitFor(() => {
    expect(
      screen.getByText("Ethan's MacBook Pro · /Users/ethan/Downloads"),
    ).toBeInTheDocument();
    expect(screen.getByText("Access active")).toBeInTheDocument();
  });

  click(removeButton);
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(
      screen.queryByTestId("composer-project-local-folder"),
    ).not.toBeInTheDocument();
  });
});

test("shows the folder and its access status in a local project thread", async () => {
  installDesktopDevice({ accessAllowed: false });
  const localProject = {
    ...project("Skill Test"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/workspace/skill-test",
  };
  const thread = chatListThread(901, "Inspect skills", {
    projectId: localProject.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  await projectEditor(context, [localProject], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });

  const folderPill = await findFastControl("button", "skill-test");
  expect(folderPill).toHaveTextContent("skill-test");
  expect(folderPill).toBeEnabled();

  const user = userEvent.setup();
  await user.hover(folderPill);
  await waitFor(() => {
    expect(
      screen.getByText(
        "Ethan's MacBook Pro · /Users/ethan/workspace/skill-test",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Needs access")).toBeInTheDocument();
  });
});

test("a local folder opens the bound terminal and desktop and grants two hours of Mac access without changing the chat", async () => {
  const localProject = {
    ...project("Build"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/gfw",
  };
  const thread = chatListThread(902, "Build site", {
    projectId: localProject.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, { enabled: [FeatureSwitchKey.WebTerminal] });
  });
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
              sshDependencyIds: [],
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
        body.service === "all" &&
        body.action === "allow" &&
        body.expiresIn === "2h"
      ) {
        expiresAt = new Date(now() + 7_200_000).toISOString();
      }
      return respond(204);
    },
  );
  context.mocks.api(nodeTunnelContract.openTerminal, ({ respond, body }) => {
    return body.connectionId === CONNECTION_ID
      ? respond(403, {
          error: { code: "REMOTE_DEVICE_ACCESS_REQUIRED", message: "Denied" },
        })
      : respond(409, { error: { code: "HOST_OFFLINE", message: "Offline" } });
  });
  context.mocks.api(nodeTunnelContract.openDesktop, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "Offline" },
    });
  });
  await projectEditor(context, [localProject], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });
  click(await findFastControl("button", "gfw"));
  const menu = within(await screen.findByRole("dialog"));
  expect(menu.getByText("Build Mac")).toBeInTheDocument();
  click(await menu.findByText("Agent access"));
  click(await menu.findByText("All services"));
  click(await menu.findByText("Allow 2h"));
  await menu.findByText("2 hours");
  click(await menu.findByText("Terminal"));
  const terminal = await screen.findByRole("region", { name: "Terminal" });
  await within(terminal).findByText("Access denied.");
  click(await findFastControl("button", "gfw"));
  click(await screen.findByText("Desktop"));
  const desktop = await screen.findByRole("region", { name: "Desktop" });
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
  await projectEditor(context, [local, project("Cloud notes")], {
    projectPicker: true,
  });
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
  const trigger = await findFastControl(
    "button",
    /Build.*MacBook Pro.*dev\/site/,
  );
  click(trigger);
  click(await findFastControl("button", "No project"));
  await waitFor(() => {
    expect(location.pathname).toBe("/");
  });
  await expect(findFastControl("button", "Project")).resolves.toBeEnabled();
});

test("shows the existing chat's project and device folder as read-only context", async () => {
  installDesktopDevice();
  const local = {
    ...project("Website"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/site",
  };
  const thread = chatListThread(904, "Edit site", { projectId: local.id });
  mockChatLifecycle(context, { threadId: thread.id });
  await projectEditor(context, [local], {
    projectPicker: true,
    threads: [thread],
    path: "/chats/" + thread.id,
  });
  const location = await screen.findByTitle(
    "Ethan's MacBook Pro · /Users/ethan/dev/site",
  );
  expect(location.closest("button")).toBeNull();
  expect(location.closest("[data-chat-composer]")).toHaveTextContent("Website");
});

test("starts a project with a device folder from the new chat picker", async () => {
  installDesktopDevice();
  mockRelayNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  await projectEditor(context, [], { projectPicker: true });
  click(await findFastControl("button", "Project"));
  click(await findFastControl("button", "New Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Local folder (optional)", dialog));
  const search =
    await within(dialog).findByPlaceholderText("Search computers…");
  await fill(search, "missing");
  await within(dialog).findByText("No matching devices");
  await fill(search, "macbook");
  await within(dialog).findByRole("option", { name: "Ethan's MacBook Pro" });
  await userEvent.keyboard("{Enter}");
  await expect(within(dialog).findByText("Documents")).resolves.toBeVisible();
});

test("a project waits for the selected node's file grant before browsing", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, { enabled: [FeatureSwitchKey.RemoteNodeSidebar] });
  });
  let allowed = false;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: DEVICE_ID,
          displayName: "Build Mac",
          accessAllowed: allowed,
          accessExpiresAt: null,
          services: [
            {
              service: "fs",
              action: allowed ? "allow" : "ask",
              expiresAt: null,
            },
          ],
          connections: [
            {
              id: CONNECTION_ID,
              kind: "desktop",
              displayName: "Build Mac",
              lastSeenAt: TIMESTAMP,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  const changes: unknown[] = [];
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ respond, body }) => {
      changes.push(body);
      allowed = true;
      return respond(204);
    },
  );
  mockRelayNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  await projectEditor(context, [], { path: "chat" });
  click(await findFastControl("button", "Create Project"));
  const editor = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Local folder (optional)", editor));
  await fill(
    await within(editor).findByPlaceholderText("Search computers…"),
    "build",
  );
  await within(editor).findByRole("option", { name: /Build Mac/ });
  await userEvent.keyboard("{Enter}");
  const permissions = await screen.findByRole("dialog", { name: "Build Mac" });
  const proceed = await findFastControl("button", "Select folder", permissions);
  expect(proceed).toBeDisabled();
  click(await findFastControl("button", "Allow", permissions));
  await waitFor(() => {
    expect(proceed).toBeEnabled();
  });
  expect(changes).toStrictEqual([
    { service: "fs", action: "allow", expiresIn: "1h" },
  ]);
  click(proceed);
  await within(editor).findByText("Documents");
});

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
    context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
      return respond(200, {
        enabled: [
          FeatureSwitchKey.RemoteNodeSidebar,
          FeatureSwitchKey.ComposerProjectPicker,
        ],
      });
    });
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
                sshDependencyIds: [],
              },
            ],
          },
        ],
      });
    });
    context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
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
      findFastControl("button", "Dashboard", node),
    ).resolves.toHaveAttribute("aria-pressed", "true");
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
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, { enabled: [FeatureSwitchKey.RemoteNodeSidebar] });
  });
  context.mocks.api(
    remoteDevicesContract.setServiceAccess,
    ({ body, params, respond }) => {
      if (
        params.deviceId === DEVICE_ID &&
        body.service === "fs" &&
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
  const dialog = await screen.findByRole("dialog", {
    name: "Ethan's MacBook Pro",
  });
  const group = await within(dialog).findByRole("group", {
    name: "Access files",
  });
  await user.click(await findFastControl("button", "Allow", group));
  await within(group).findByText("1 hour");
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(trigger).toHaveFocus();
  });
});
