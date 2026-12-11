import { randomUUID } from "node:crypto";
import {
  chatThreadMetadataContract,
  chatThreadWorkspaceContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { computerUsePipeWakeEvent } from "@okouai/api-contracts/contracts/realtime";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { settleIncludingAbort } from "../../utils";
import { chatThreadRoutes } from "../chat-threads";
import { projectRoutes } from "../projects";
import { remoteDevicesRoutes } from "../remote-devices";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publishedChannelMessages } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function member(
  orgId = `org_${randomUUID()}`,
  userId = `user_${randomUUID()}`,
): ApiTestUser & { readonly orgId: string } {
  return {
    userId,
    orgId,
    orgRole: "org:admin",
    email: `${userId}@example.test`,
  };
}

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId ?? "");
}

const app = setupApp({
  context,
  routes: [...chatThreadRoutes, ...projectRoutes, ...remoteDevicesRoutes],
});
const threadsApi = app(chatThreadsContract);
const metadataApi = app(chatThreadMetadataContract);
const workspaceApi = app(chatThreadWorkspaceContract);
const projectsApi = app(projectsContract);
const remoteDevicesApi = app(remoteDevicesContract);

describe("chat thread workspace routes and prompt injection", () => {
  it("sets, reads, updates, lists recent, and removes a thread workspace without granting device access", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const host = await desktops.startComputerUseHost(owner, {
      hostName: "Ethan's MacBook Air",
    });

    signIn(owner);
    const first = await accept(
      threadsApi.create({
        headers,
        body: {
          model: null,
          workspace: {
            connectionId: host.hostId,
            path: "~/Downloads/V60_Smooth90_ClearOpening",
          },
        },
      }),
      [201],
    );

    const initialRead = await accept(
      workspaceApi.get({ headers, params: { id: first.body.id } }),
      [200],
    );
    expect(initialRead.body.workspace).toStrictEqual({
      connectionId: host.hostId,
      path: "~/Downloads/V60_Smooth90_ClearOpening",
    });

    const initialMeta = await accept(
      metadataApi.get({ headers, params: { id: first.body.id } }),
      [200],
    );
    expect(initialMeta.body.workspace).toStrictEqual({
      connectionId: host.hostId,
      path: "~/Downloads/V60_Smooth90_ClearOpening",
    });

    const second = await accept(
      threadsApi.create({ headers, body: { model: null } }),
      [201],
    );
    const updated = await accept(
      workspaceApi.update({
        headers,
        params: { id: second.body.id },
        body: {
          workspace: {
            connectionId: host.hostId,
            path: "~/code/okou",
          },
        },
      }),
      [200],
    );
    expect(updated.body.workspace).toStrictEqual({
      connectionId: host.hostId,
      path: "~/code/okou",
    });

    const secondMeta = await accept(
      metadataApi.get({ headers, params: { id: second.body.id } }),
      [200],
    );
    expect(secondMeta.body.workspace).toStrictEqual({
      connectionId: host.hostId,
      path: "~/code/okou",
    });

    const recent = await accept(workspaceApi.recent({ headers }), [200]);
    expect(recent.body.workspaces).toStrictEqual([
      { connectionId: host.hostId, path: "~/code/okou" },
      {
        connectionId: host.hostId,
        path: "~/Downloads/V60_Smooth90_ClearOpening",
      },
    ]);

    const cleared = await accept(
      workspaceApi.update({
        headers,
        params: { id: second.body.id },
        body: { workspace: null },
      }),
      [200],
    );
    expect(cleared.body.workspace).toBeNull();

    const afterClear = await accept(
      workspaceApi.get({ headers, params: { id: second.body.id } }),
      [200],
    );
    expect(afterClear.body.workspace).toBeNull();

    const clearedMeta = await accept(
      metadataApi.get({ headers, params: { id: second.body.id } }),
      [200],
    );
    expect(clearedMeta.body.workspace).toBeNull();

    const events = await accept(
      threadsApi.events({ headers, query: {} }),
      [200],
    );
    const secondEvents = events.body.events.filter((event) => {
      return event.chatThreadId === second.body.id;
    });
    expect(
      secondEvents.map((event) => {
        return { kind: event.kind, workspace: event.workspace };
      }),
    ).toStrictEqual([
      { kind: "created", workspace: null },
      {
        kind: "sort_touched",
        workspace: { connectionId: host.hostId, path: "~/code/okou" },
      },
      { kind: "sort_touched", workspace: null },
    ]);
  });

  it("rejects Desktop connections owned by another member on create and update", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const other = member(owner.orgId);
    const otherHost = await desktops.startComputerUseHost(other, {
      hostName: "Colleague Mac",
    });

    signIn(owner);
    const createRejected = await threadsApi.create({
      headers,
      body: {
        model: null,
        workspace: {
          connectionId: otherHost.hostId,
          path: "~/Projects/secret",
        },
      },
    });
    expect(createRejected.status).toBe(404);

    const thread = await accept(
      threadsApi.create({ headers, body: { model: null } }),
      [201],
    );
    const updateRejected = await workspaceApi.update({
      headers,
      params: { id: thread.body.id },
      body: {
        workspace: {
          connectionId: otherHost.hostId,
          path: "~/Projects/secret",
        },
      },
    });
    expect(updateRejected.status).toBe(404);
  });

  it(
    "injects factual thread workspace context into the dispatched run system prompt",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createChatEventsFixture(context);
      const desktops = createComputerUseBddApi(context);
      const actor = fixture.bdd.user();
      let accepted = captureConnectorExternalState(context);
      let previous: (() => void) | undefined;
      let restoreSetupWebhook: (() => void) | undefined;
      onTestFinished(() => {
        previous?.();
      });

      const owner = publicRunOwner(context, actor, {
        continueAcceptedOperations: true,
        restoreEnvironment: () => {
          previous ??= captureConnectorExternalState(context);
          accepted();
          restoreSetupWebhook?.();
        },
      });
      function runOwned<T>(operation: () => Promise<T>) {
        return owner.run(() => {
          const pending = settleIncludingAbort(operation);
          accepted = captureConnectorExternalState(context);
          return pending.then((result) => {
            if (!result.ok) {
              throw result.error;
            }
            return result.value;
          });
        });
      }

      fixture.chatCallbacks.acceptChatObjectStorage();
      fixture.api.acceptStorageDownloads();
      fixture.api.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", undefined);
      fixture.chatCallbacks.disableVapid();

      const [host] = await Promise.all([
        desktops.startComputerUseHost(actor, {
          hostName: "Ethan's MacBook Air",
        }),
        fixture.api.configureRunnerGroup(),
        runOwned(() => {
          return fixture.api.grantProEntitlement(actor, {
            onExternalStateReady: (restoreWebhook) => {
              restoreSetupWebhook = restoreWebhook;
            },
          });
        }),
      ]);
      restoreSetupWebhook = undefined;

      signIn(actor);
      const projectId = createProjectOperationId(now(), randomUUID());
      await accept(
        projectsApi.create({
          headers,
          body: {
            id: projectId,
            eventId: projectId,
            name: "V60",
            connectionId: host.hostId,
            path: "~/Downloads/V60_Smooth90_ClearOpening",
          },
        }),
        [201],
      );
      const created = await accept(
        threadsApi.create({
          headers,
          body: {
            model: null,
            projectId,
          },
        }),
        [201],
      );

      const run = await runOwned(() => {
        return fixture.sendChatRun(actor, {
          threadId: created.body.id,
          prompt: "Update the V60 opening diameter to 92 mm",
          model: null,
        });
      });
      const { execution } = await runOwned(async () => {
        const result = await fixture.runExecution(run.runId);
        owner.rememberExecution(run.runId, result.execution.sandboxToken);
        return result;
      });
      const prompt = execution.appendSystemPrompt ?? "";

      expect(prompt).toContain("# Thread workspace");
      expect(prompt).toContain(
        `Ethan's MacBook Air (Desktop connection ${host.hostId}, device `,
      );
      expect(prompt).toContain(
        "- Folder: ~/Downloads/V60_Smooth90_ClearOpening",
      );
      expect(prompt).not.toContain("State when this run started");
      expect(prompt).toContain(
        `okou remote exec --connection-id ${host.hostId} --cwd "~/Downloads/V60_Smooth90_ClearOpening" --reason "<purpose>" '<command>'`,
      );
      expect(prompt).toContain(
        `okou remote download --connection-id ${host.hostId}`,
      );
      expect(prompt).toContain(
        `okou remote upload --connection-id ${host.hostId}`,
      );
      expect(prompt).toContain(
        `okou remote pipe <port> --connection-id ${host.hostId} --reason "<purpose>"`,
      );
      expect(prompt).toContain("Remote Device operations:");
      expect(prompt).toContain("cloud sandbox with its own file system");
    },
  );

  it("allows deleting a remote device even when a local-folder project references its Desktop connection", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });
    const host = await desktops.startComputerUseHost(owner, {
      hostName: "QingBuMBP",
    });

    signIn(owner);
    const projectId = createProjectOperationId(now(), randomUUID());
    await accept(
      projectsApi.create({
        headers,
        body: {
          id: projectId,
          eventId: projectId,
          name: "Local Folder Project",
          connectionId: host.hostId,
          path: "~/workspace/okou",
        },
      }),
      [201],
    );

    const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    const deviceId = directory.body.devices.find((device) => {
      return device.connections.some((connection) => {
        return connection.kind === "desktop" && connection.id === host.hostId;
      });
    })?.id;
    expect(deviceId).toBeDefined();
    if (!deviceId) {
      throw new Error("Expected Desktop device in directory");
    }

    await accept(
      remoteDevicesApi.delete({
        headers,
        params: { deviceId },
      }),
      [204],
    );

    const [afterDirectory, listedProjects] = await Promise.all([
      accept(remoteDevicesApi.list({ headers }), [200]),
      accept(projectsApi.list({ headers }), [200]),
    ]);
    expect(
      afterDirectory.body.devices.some((device) => {
        return device.id === deviceId;
      }),
    ).toBeFalsy();
    expect(
      listedProjects.body.projects.find((project) => {
        return project.id === projectId;
      }),
    ).toMatchObject({
      id: projectId,
      connectionId: host.hostId,
      path: "~/workspace/okou",
    });
  });

  it("issues browser directory pipe grants without hostSig, wakes the host via Ably, and rejects hosts without directories.pipe", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    await updateFeatureSwitchesForUser(context, owner, {
      [FeatureSwitchKey.RemoteDevices]: true,
    });

    const modernHost = await desktops.startComputerUseHost(owner, {
      hostName: "Direct Dir Mac",
      supportedCapabilities: ["directories.pipe"],
    });
    const unsupportedHost = await desktops.startComputerUseHost(owner, {
      hostName: "Unsupported Dir Mac",
      supportedCapabilities: ["pipe.direct"],
    });

    signIn(owner);
    const directory = await accept(remoteDevicesApi.list({ headers }), [200]);
    const findDeviceId = (connectionId: string): string => {
      const id = directory.body.devices.find((device) => {
        return device.connections.some((connection) => {
          return (
            connection.kind === "desktop" && connection.id === connectionId
          );
        });
      })?.id;
      if (!id) {
        throw new Error(`Expected remote device for ${connectionId}`);
      }
      return id;
    };
    const modernDeviceId = findDeviceId(modernHost.hostId);
    const unsupportedDeviceId = findDeviceId(unsupportedHost.hostId);

    // Without device authorization, createDirectoryPipe fails closed with 403.
    const unauthorized = await accept(
      workspaceApi.createDirectoryPipe({
        headers,
        body: { connectionId: modernHost.hostId },
      }),
      [403],
    );
    expect(unauthorized.body.error.code).toBe("REMOTE_DEVICE_ACCESS_REQUIRED");

    await Promise.all([
      accept(
        remoteDevicesApi.setAccess({
          headers,
          params: { deviceId: modernDeviceId },
          body: { mode: "always" },
        }),
        [200],
      ),
      accept(
        remoteDevicesApi.setAccess({
          headers,
          params: { deviceId: unsupportedDeviceId },
          body: { mode: "always" },
        }),
        [200],
      ),
    ]);

    // Host without directories.pipe is rejected with 409 HOST_UNSUPPORTED and no pipeWake.
    const unsupportedResponse = await accept(
      workspaceApi.createDirectoryPipe({
        headers,
        body: { connectionId: unsupportedHost.hostId },
      }),
      [409],
    );
    expect(unsupportedResponse.body.error.code).toBe("HOST_UNSUPPORTED");
    expect(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent),
    ).toHaveLength(0);

    // Modern host gets { mode: "pipe", ... } with clientSig only (never hostSig) + Ably pipeWake.
    const pipeResponse = await accept(
      workspaceApi.createDirectoryPipe({
        headers,
        body: { connectionId: modernHost.hostId },
      }),
      [200],
    );
    expect(pipeResponse.body.mode).toBe("pipe");
    expect("hostSig" in pipeResponse.body).toBeFalsy();

    const wakes = publishedChannelMessages(
      context.mocks,
      computerUsePipeWakeEvent,
    );
    expect(wakes).toHaveLength(1);
    expect(wakes[0]?.payload).toMatchObject({
      pipeId: pipeResponse.body.pipeId,
      sub: pipeResponse.body.sub,
      port: pipeResponse.body.port,
      exp: pipeResponse.body.exp,
      mode: "directories",
      relayUrl: pipeResponse.body.relayUrl,
    });

    // Idempotent wakeDirectoryPipe verifies clientSig and re-publishes Ably pipeWake.
    await accept(
      workspaceApi.wakeDirectoryPipe({
        headers,
        body: {
          connectionId: modernHost.hostId,
          pipeId: pipeResponse.body.pipeId,
          port: pipeResponse.body.port,
          exp: pipeResponse.body.exp,
          clientSig: pipeResponse.body.clientSig,
        },
      }),
      [200],
    );
    expect(
      publishedChannelMessages(context.mocks, computerUsePipeWakeEvent),
    ).toHaveLength(2);

    // Tampered clientSig is rejected.
    await accept(
      workspaceApi.wakeDirectoryPipe({
        headers,
        body: {
          connectionId: modernHost.hostId,
          pipeId: pipeResponse.body.pipeId,
          port: pipeResponse.body.port,
          exp: pipeResponse.body.exp,
          clientSig: "A".repeat(43),
        },
      }),
      [403],
    );

    // Revoking device access immediately blocks wakeDirectoryPipe.
    await accept(
      remoteDevicesApi.setAccess({
        headers,
        params: { deviceId: modernDeviceId },
        body: { mode: "denied" },
      }),
      [200],
    );
    await accept(
      workspaceApi.wakeDirectoryPipe({
        headers,
        body: {
          connectionId: modernHost.hostId,
          pipeId: pipeResponse.body.pipeId,
          port: pipeResponse.body.port,
          exp: pipeResponse.body.exp,
          clientSig: pipeResponse.body.clientSig,
        },
      }),
      [403],
    );
  });
});
