import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import {
  mockLoopbackNode,
  mockRelayNode,
} from "../../../__tests__/node-tunnel-fixture.ts";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { mockMonotonicNow, mockNow } from "../../../lib/time.ts";
import { setMockFeatureSwitches } from "../../../mocks/handlers/api-feature-switches.helpers.ts";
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

function installDesktopDevice(options?: { readonly accessAllowed?: boolean }) {
  const allowed = options?.accessAllowed ?? true;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: DEVICE_ID,
          displayName: "Ethan's MacBook Pro",
          accessAllowed: allowed,
          accessExpiresAt: allowed ? "2099-01-01T00:00:00.000Z" : null,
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

/** Turns on the `nodeTunnel` switch, which is off for ordinary accounts. */
function enableNodeTunnel(): void {
  setMockFeatureSwitches({ [FeatureSwitchKey.NodeTunnel]: true });
}

/**
 * The Desktop loopback server of a computer from before the node tunnel,
 * serving the folders of `HOME_FOLDERS`.
 */
function installDesktopLoopbackServer(): void {
  context.mocks.api(projectsContract.localConnections, ({ respond }) => {
    return respond(200, {
      connections: [
        { hostId: CONNECTION_ID, localPort: 49_152, localToken: "local-token" },
      ],
    });
  });
  context.mocks.http.get("http://127.0.0.1:49152/ping", () => {
    return HttpResponse.json({ hostId: CONNECTION_ID, appVersion: "1.7.0" });
  });
  context.mocks.http.get(
    "http://127.0.0.1:49152/directories",
    ({ request }) => {
      const folder = new URL(request.url).searchParams.get("path") ?? HOME;
      return HttpResponse.json(
        folderListing(folder, HOME_FOLDERS.get(folder) ?? []),
      );
    },
  );
}

/** Opens the Create Project dialog on the computer's folder list. */
async function openComputerFolders(): Promise<HTMLElement> {
  await projectEditor(context, [], { path: "chat" });
  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Attach local folder", dialog));
  click(await findFastControl("button", "Ethan's MacBook Pro", dialog));
  return dialog;
}

test("creates a local-folder Project from the sidebar dialog and omits the standalone composer workspace button", async () => {
  installDesktopDevice();
  let capturedBody: {
    readonly name: string;
    readonly connectionId?: string;
    readonly path?: string;
  } | null = null;

  await projectEditor(context, [], { path: "chat" });
  context.mocks.api(projectsContract.create, ({ body, respond }) => {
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

  // Standalone composer workspace trigger is no longer rendered.
  expect(queryFastControl("button", "Workspace")).toBeNull();

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });

  click(await findFastControl("button", "Attach local folder", dialog));
  click(await findFastControl("button", "Ethan's MacBook Pro", dialog));
  click(await findFastControl("button", "Enter path", dialog));
  await fill(
    within(dialog).getByLabelText("Folder path"),
    "/Users/ethan/dev/okou-app",
  );
  click(await findFastControl("button", "Done", dialog));

  // Selecting a folder auto-fills an empty project name from its basename.
  expect(within(dialog).getByLabelText("Project name")).toHaveValue("okou-app");

  click(await findFastControl("button", "Save", dialog));
  await waitFor(() => {
    expect(capturedBody).toStrictEqual({
      name: "okou-app",
      connectionId: CONNECTION_ID,
      path: "/Users/ethan/dev/okou-app",
    });
  });
});

test("reports an offline computer from the node tunnel instead of falling back to the directory pipe", async () => {
  enableNodeTunnel();
  installDesktopDevice();
  context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "The computer is offline" },
    });
  });
  await projectEditor(context, [], { path: "chat" });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Attach local folder", dialog));
  click(await findFastControl("button", "Ethan's MacBook Pro", dialog));

  await expect(
    within(dialog).findByText("Computer is offline."),
  ).resolves.toBeInTheDocument();
});

test("lists a computer's folders through the node tunnel and opens a subfolder", async () => {
  enableNodeTunnel();
  installDesktopDevice();
  mockLoopbackNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();

  const dev = await findFastControl("button", "dev", dialog);
  expect(queryFastControl("button", "Documents", dialog)).toBeInTheDocument();
  expect(within(dialog).getByText("~")).toBeInTheDocument();

  click(dev);
  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
  expect(within(dialog).getByText("~/dev")).toBeInTheDocument();
  expect(queryFastControl("button", "Documents", dialog)).toBeNull();
});

test("shows the node's permission error for a folder it cannot read", async () => {
  enableNodeTunnel();
  installDesktopDevice();
  mockLoopbackNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
  const dialog = await openComputerFolders();

  click(await findFastControl("button", "Private", dialog));

  await expect(
    within(dialog).findByText("Permission denied for this folder."),
  ).resolves.toBeInTheDocument();
});

test("keeps browsing folders after the node tunnel connection drops", async () => {
  enableNodeTunnel();
  installDesktopDevice();
  const node = mockLoopbackNode(context, {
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
  enableNodeTunnel();
  installDesktopDevice();
  const node = mockLoopbackNode(context, {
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
  enableNodeTunnel();
  installDesktopDevice();
  const node = mockLoopbackNode(context, {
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

test("wakes a computer again through the relay when it misses the first wake", async () => {
  enableNodeTunnel();
  installDesktopDevice();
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
  enableNodeTunnel();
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
  enableNodeTunnel();
  installDesktopDevice();
  let elapsed = 0;
  mockMonotonicNow(() => {
    return elapsed;
  }, context.signal);
  mockLoopbackNode(context, {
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
  enableNodeTunnel();
  installDesktopDevice();
  mockLoopbackNode(context, { nodeId: CONNECTION_ID, fs: homeFolderFs });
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

// N2: remove with the 404 fallback in `apiFailure` (node-tunnel-transport.ts).
test("lists folders through the Desktop loopback server when the API predates the node tunnel routes", async () => {
  enableNodeTunnel();
  installDesktopDevice();
  // Page tests validate responses against the contract, so this 404 carries
  // the contract's error shape rather than the API's unknown-route body.
  context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Not found" },
    });
  });
  installDesktopLoopbackServer();
  const dialog = await openComputerFolders();

  await expect(
    findFastControl("button", "dev", dialog),
  ).resolves.toBeInTheDocument();
  expect(queryFastControl("button", "Documents", dialog)).toBeInTheDocument();
});

// Remove with the `nodeTunnel` feature switch.
test("lists folders through the Desktop loopback server while the node tunnel switch is off", async () => {
  installDesktopDevice();
  // An account without the switch does not depend on the tunnel routes.
  context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
    return respond(503, {
      error: {
        code: "SERVICE_UNAVAILABLE",
        message: "Tickets are unavailable",
      },
    });
  });
  installDesktopLoopbackServer();
  const dialog = await openComputerFolders();

  await expect(
    findFastControl("button", "dev", dialog),
  ).resolves.toBeInTheDocument();
});

// N2: remove with the `unsupported` outcome in node-tunnel-transport.ts.
test("keeps using the Desktop loopback server after the API reports a computer without the node tunnel", async () => {
  enableNodeTunnel();
  installDesktopDevice();
  let reported = false;
  context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
    if (reported) {
      return respond(503, {
        error: {
          code: "SERVICE_UNAVAILABLE",
          message: "Tickets are unavailable",
        },
      });
    }
    reported = true;
    return respond(409, {
      error: {
        code: "NODE_TUNNEL_UNSUPPORTED",
        message: "This computer does not support the node tunnel yet",
      },
    });
  });
  installDesktopLoopbackServer();
  const dialog = await openComputerFolders();

  click(await findFastControl("button", "dev", dialog));

  await expect(
    findFastControl("button", "okou", dialog),
  ).resolves.toBeInTheDocument();
});

test("warns and disables Save when selecting a folder already linked to an existing Project", async () => {
  installDesktopDevice();
  const existing = {
    ...project("Okou Repo"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/okou",
  };
  await projectEditor(context, [existing], { path: "chat" });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });

  click(await findFastControl("button", "Attach local folder", dialog));
  click(await findFastControl("button", "Ethan's MacBook Pro", dialog));
  click(await findFastControl("button", "Enter path", dialog));
  await fill(
    within(dialog).getByLabelText("Folder path"),
    "/Users/ethan/dev/okou",
  );
  click(await findFastControl("button", "Done", dialog));

  const alert = await within(dialog).findByRole("alert");
  expect(alert).toHaveTextContent(
    'This folder is already linked to "Okou Repo".',
  );
  await expect(
    findFastControl("button", "Save", dialog),
  ).resolves.toBeDisabled();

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

test("renders a read-only local folder pill in an existing thread belonging to a local-folder Project", async () => {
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

  const folderPill = await screen.findByTestId("composer-project-local-folder");
  expect(folderPill).toHaveTextContent("skill-test");
  expect(folderPill.closest("button")).toBeNull();
  expect(queryFastControl("button", "Workspace")).toBeNull();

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
