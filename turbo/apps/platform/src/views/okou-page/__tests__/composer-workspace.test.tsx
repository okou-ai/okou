import {
  chatThreadWorkspaceContract,
  chatThreadsContract,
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

function mockDesktopDirectory() {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: deviceId,
          displayName: "Ethan's MacBook Air",
          accessAllowed: true,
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
  click(await findFastControl("button", "Workspace"));
  click(await findFastControl("button", /Ethan's MacBook Air/));
  click(await findFastControl("button", /V60_Smooth90_ClearOpening/));

  await findFastControl("button", "Workspace: V60_Smooth90_ClearOpening");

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

  await findFastControl("button", "Workspace");
  expect(updates).toStrictEqual([{ connectionId, path: "~/code/okou" }, null]);
});
