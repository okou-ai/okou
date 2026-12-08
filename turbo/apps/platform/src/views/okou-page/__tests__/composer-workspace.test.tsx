import {
  chatThreadWorkspaceContract,
  chatThreadsContract,
  type WorkspaceDirectoryListing,
} from "@okouai/api-contracts/contracts/chat-threads";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { nowDate } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  chatListEvent,
  installChatListStream,
} from "./chat-list-test-helpers.ts";
import {
  createMessageExperienceHelpers,
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { fillComposer } from "./chat-test-helpers.ts";

const context = testContext();
const { installMessageExperienceChat } =
  createMessageExperienceHelpers(context);

const deviceId = "b0000000-0000-4000-8000-000000000010";
const connectionId = "b0000000-0000-4000-8000-000000000011";

function mockDesktopDirectory(options?: { readonly accessAllowed?: boolean }) {
  let allowed = options?.accessAllowed ?? true;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Ethan's MacBook Air",
          accessAllowed: allowed,
          accessExpiresAt: null,
          connections: [
            {
              id: connectionId,
              kind: "desktop",
              displayName: "Ethan's MacBook Air",
              lastSeenAt: nowDate().toISOString(),
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
  return {
    setAllowed(next: boolean) {
      allowed = next;
    },
  };
}

test("hides the composer workspace entry when ThreadWorkspace or RemoteDevices switch is off", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, { enabled: [FeatureSwitchKey.ThreadWorkspace] });
  });
  let recentCalled = false;
  context.mocks.api(chatThreadWorkspaceContract.recent, ({ respond }) => {
    recentCalled = true;
    return respond(200, { workspaces: [] });
  });

  await setupPage({ context, path: "/" });
  await findFastControl("button", "Send");

  expect(queryFastControl("button", "Workspace")).toBeNull();
  expect(recentCalled).toBeFalsy();
});

test("lets staff attach a workspace on a new chat and sends it when creating the thread", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: [
        FeatureSwitchKey.RemoteDevices,
        FeatureSwitchKey.ThreadWorkspace,
      ],
    });
  });
  mockDesktopDirectory();
  context.mocks.api(chatThreadWorkspaceContract.recent, ({ respond }) => {
    return respond(200, {
      workspaces: [
        {
          connectionId,
          path: "~/Downloads/V60_Smooth90_ClearOpening",
        },
      ],
    });
  });

  const createdBodies: unknown[] = [];
  context.mocks.api(chatThreadsContract.create, ({ body, respond }) => {
    createdBodies.push(body);
    return respond(201, {
      id: body.clientThreadId ?? context.resourceId,
      title: body.title ?? null,
      createdAt: nowDate().toISOString(),
      selectedModel: body.model ?? "auto",
      serviceTier: null,
    });
  });

  await setupPage({ context, path: "/" });
  const workspaceTrigger = await findFastControl("button", "Workspace");
  expect(workspaceTrigger).toHaveTextContent("");
  click(workspaceTrigger);
  click(await findFastControl("button", /Ethan's MacBook Air/));
  click(await findFastControl("button", /V60_Smooth90_ClearOpening/));

  const boundTrigger = await findFastControl(
    "button",
    "Workspace: V60_Smooth90_ClearOpening",
  );
  expect(boundTrigger).toHaveTextContent("V60_Smooth90_ClearOpening");

  const editor = await screen.findByRole("textbox");
  await fillComposer(editor, "Update diameter to 92 mm");
  click(await findFastControl("button", "Send"));

  await waitFor(() => {
    expect(createdBodies).toHaveLength(1);
  });
  expect(createdBodies[0]).toStrictEqual(
    expect.objectContaining({
      workspace: {
        connectionId,
        path: "~/Downloads/V60_Smooth90_ClearOpening",
      },
    }),
  );
});

test("loads, updates via entered path, and removes workspace on an existing chat", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: [
        FeatureSwitchKey.RemoteDevices,
        FeatureSwitchKey.ThreadWorkspace,
      ],
    });
  });
  mockDesktopDirectory();
  context.mocks.api(chatThreadWorkspaceContract.recent, ({ respond }) => {
    return respond(200, { workspaces: [] });
  });

  let storedWorkspace: { connectionId: string; path: string } | null = {
    connectionId,
    path: "~/Downloads/V60_Smooth90_ClearOpening",
  };
  const updates: unknown[] = [];

  context.mocks.api(chatThreadWorkspaceContract.get, ({ respond }) => {
    return respond(200, { workspace: storedWorkspace });
  });
  context.mocks.api(chatThreadWorkspaceContract.update, ({ body, respond }) => {
    storedWorkspace = body.workspace;
    updates.push(body.workspace);
    return respond(200, { workspace: storedWorkspace });
  });

  installMessageExperienceChat({
    threadId: context.resourceId,
    chatEvents: [
      {
        id: "m1",
        role: "assistant",
        content: "Ready.",
        runId: "c0000000-0000-4000-8000-000000000010",
        seqId: 1,
        createdAt: "2026-12-07T05:00:00Z",
      },
    ],
  });

  await setupPage({ context, path: `/chats/${context.resourceId}` });
  click(
    await findFastControl("button", "Workspace: V60_Smooth90_ClearOpening"),
  );
  click(await findFastControl("button", "Change folder…"));
  click(await findFastControl("button", "Enter path"));

  const pathInput = await screen.findByLabelText("Folder path");
  await fill(pathInput, "~/code/okou");
  click(await findFastControl("button", "Done"));

  await findFastControl("button", "Workspace: okou");
  expect(updates).toStrictEqual([{ connectionId, path: "~/code/okou" }]);

  click(await findFastControl("button", "Workspace: okou"));
  click(await findFastControl("button", "Remove workspace"));

  const clearedTrigger = await findFastControl("button", "Workspace");
  expect(clearedTrigger).toHaveTextContent("");
  expect(updates).toStrictEqual([{ connectionId, path: "~/code/okou" }, null]);
});

test("approves 1-hour device access, drills down and up through folders, and binds the selected folder", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: [
        FeatureSwitchKey.RemoteDevices,
        FeatureSwitchKey.ThreadWorkspace,
      ],
    });
  });
  const directoryState = mockDesktopDirectory({ accessAllowed: false });
  context.mocks.api(chatThreadWorkspaceContract.recent, ({ respond }) => {
    return respond(200, { workspaces: [] });
  });

  const accessRequests: unknown[] = [];
  context.mocks.api(remoteDevicesContract.setAccess, ({ body, respond }) => {
    accessRequests.push(body);
    directoryState.setAllowed(true);
    return respond(200, {
      id: deviceId,
      displayName: "Ethan's MacBook Air",
      accessAllowed: true,
      accessExpiresAt: new Date(nowDate().getTime() + 3_600_000).toISOString(),
    });
  });

  const requestedPaths: (string | undefined)[] = [];
  const listingsByCommand = new Map<
    string,
    {
      readonly polls: number;
      readonly listing: WorkspaceDirectoryListing;
    }
  >();
  let commandCounter = 0;

  context.mocks.api(
    chatThreadWorkspaceContract.browseDirectories,
    ({ body, respond }) => {
      requestedPaths.push(body.path);
      commandCounter += 1;
      const commandId = `b0000000-0000-4000-8000-00000000010${commandCounter}`;
      const path = body.path ?? "/Users/ethan";
      const listing =
        path === "/Users/ethan"
          ? {
              path: "/Users/ethan",
              parentPath: "/Users",
              homePath: "/Users/ethan",
              directories: [
                { name: "Downloads", path: "/Users/ethan/Downloads" },
                { name: "workspace", path: "/Users/ethan/workspace" },
              ],
              truncated: false,
            }
          : path === "/Users/ethan/workspace"
            ? {
                path: "/Users/ethan/workspace",
                parentPath: "/Users/ethan",
                homePath: "/Users/ethan",
                directories: [
                  {
                    name: "coffee-watch",
                    path: "/Users/ethan/workspace/coffee-watch",
                  },
                ],
                truncated: false,
              }
            : {
                path: "/Users/ethan/workspace/coffee-watch",
                parentPath: "/Users/ethan/workspace",
                homePath: "/Users/ethan",
                directories: [],
                truncated: false,
              };
      listingsByCommand.set(commandId, { polls: 0, listing });
      return respond(200, { commandId, status: "queued" });
    },
  );

  context.mocks.api(
    chatThreadWorkspaceContract.getDirectoryListing,
    ({ params, respond }) => {
      const entry = listingsByCommand.get(params.commandId);
      if (!entry) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Not found" },
        });
      }
      if (entry.polls === 0) {
        listingsByCommand.set(params.commandId, {
          ...entry,
          polls: 1,
        });
        return respond(200, { status: "running" });
      }
      return respond(200, { status: "succeeded", listing: entry.listing });
    },
  );

  await setupPage({ context, path: "/" });
  click(await findFastControl("button", "Workspace"));
  click(await findFastControl("button", /Ethan's MacBook Air/));

  // No browse request before access is approved.
  expect(requestedPaths).toStrictEqual([]);
  click(await findFastControl("button", "Allow for 1 hour"));

  await waitFor(() => {
    expect(accessRequests).toStrictEqual([{ mode: "for", hours: 1 }]);
  });

  // Home folder loads and lists subdirectories.
  click(await findFastControl("button", "workspace"));
  await findFastControl("button", "coffee-watch");

  // Go back up one level to home, then drill down to coffee-watch.
  click(await findFastControl("button", "Parent folder"));
  await findFastControl("button", "Downloads");

  click(await findFastControl("button", "workspace"));
  click(await findFastControl("button", "coffee-watch"));
  await screen.findByText("No subfolders");

  click(await findFastControl("button", "Use this folder"));
  await findFastControl("button", "Workspace: coffee-watch");
  expect(requestedPaths).toStrictEqual([
    undefined,
    "/Users/ethan/workspace",
    "/Users/ethan",
    "/Users/ethan/workspace",
    "/Users/ethan/workspace/coffee-watch",
  ]);
});

test("shows update guidance when Desktop does not support folder browsing yet", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: [
        FeatureSwitchKey.RemoteDevices,
        FeatureSwitchKey.ThreadWorkspace,
      ],
    });
  });
  mockDesktopDirectory({ accessAllowed: true });
  context.mocks.api(chatThreadWorkspaceContract.recent, ({ respond }) => {
    return respond(200, { workspaces: [] });
  });
  context.mocks.api(
    chatThreadWorkspaceContract.browseDirectories,
    ({ respond }) => {
      return respond(409, {
        error: {
          code: "HOST_UNSUPPORTED",
          message: "Update Okou Desktop on this computer to browse folders",
        },
      });
    },
  );

  await setupPage({ context, path: "/" });
  click(await findFastControl("button", "Workspace"));
  click(await findFastControl("button", /Ethan's MacBook Air/));

  await screen.findByText("Update Okou Desktop to browse folders.");
  // Manual path fallback stays available.
  await expect(findFastControl("button", "Enter path")).resolves.toBeTruthy();
});

test("waits for optimistic thread creation to settle before reading thread workspace", async () => {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: [
        FeatureSwitchKey.RemoteDevices,
        FeatureSwitchKey.ThreadWorkspace,
      ],
    });
  });
  mockDesktopDirectory();
  context.mocks.api(chatThreadWorkspaceContract.recent, ({ respond }) => {
    return respond(200, { workspaces: [] });
  });
  const stream = installChatListStream(context, { caseId: 371, snapshot: [] });
  const createStarted = context.mocks.deferred<{ id: string; event: string }>();
  const releaseCreate = context.mocks.deferred<void>();
  const createCompleted = context.mocks.deferred<void>();
  let persistedThreadId: string | null = null;
  const workspaceGets: string[] = [];

  context.mocks.api(chatThreadsContract.create, async ({ body, respond }) => {
    if (!body.clientThreadId || !body.eventId) {
      throw new Error("Missing client identity on create");
    }
    createStarted.resolve({ id: body.clientThreadId, event: body.eventId });
    await releaseCreate.promise;
    persistedThreadId = body.clientThreadId;
    createCompleted.resolve();
    return respond(201, {
      id: body.clientThreadId,
      title: body.title ?? null,
      createdAt: nowDate().toISOString(),
      selectedModel: body.model ?? "auto",
      serviceTier: null,
    });
  });

  context.mocks.api(chatThreadWorkspaceContract.get, ({ params, respond }) => {
    workspaceGets.push(params.id);
    if (params.id !== persistedThreadId) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Chat thread not found" },
      });
    }
    return respond(200, {
      workspace: { connectionId, path: "~/code/okou" },
    });
  });

  await setupPage({ context, path: "/" });
  await findFastControl("button", "Workspace");

  const editor = await screen.findByRole("textbox");
  await fillComposer(editor, "Hello from a brand new thread");
  click(await findFastControl("button", "Send"));

  const identity = await createStarted.promise;
  await waitFor(() => {
    expect(window.location.pathname).toBe(`/chats/${identity.id}`);
  });
  await findFastControl("button", "Workspace");
  expect(workspaceGets).toStrictEqual([]);
  expect(screen.queryByText("Chat thread not found")).not.toBeInTheDocument();

  releaseCreate.resolve();
  await createCompleted.promise;
  stream.setEvents([
    chatListEvent(371, 2, "created", identity.id, {
      id: identity.event,
      title: "Brand new thread",
    }),
  ]);
  context.mocks.ably.trigger("threadListChanged");

  await findFastControl("button", "Workspace: okou");
  expect(workspaceGets).toStrictEqual([identity.id]);
  expect(screen.queryByText("Chat thread not found")).not.toBeInTheDocument();
});
