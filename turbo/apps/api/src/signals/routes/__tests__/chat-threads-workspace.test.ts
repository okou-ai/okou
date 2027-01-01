import { randomUUID } from "node:crypto";
import {
  chatThreadMetadataContract,
  chatThreadWorkspaceContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { createProjectOperationId } from "@okouai/core/project-operation-id";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import webClientCompatibility from "../../../lib/web-client-compatibility.json";
import { settleIncludingAbort } from "../../utils";
import { chatThreadRoutes } from "../chat-threads";
import { projectRoutes } from "../projects";
import { remoteDevicesRoutes } from "../remote-devices";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function member(
  orgId = `org_${randomUUID()}`,
): ApiTestUser & { readonly orgId: string } {
  const userId = `user_${randomUUID()}`;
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
  it("requires an App that can read deviceId before serving thread snapshots", async () => {
    signIn(member());
    const request = setupRawAppRequest({ context, routes: chatThreadRoutes });
    const snapshot = (version: string) => {
      return request(chatThreadsContract.snapshot.path, {
        headers: {
          ...headers,
          "X-Client-Type": "App",
          "X-Client-Version": version,
        },
      });
    };

    for (const version of ["1.9.0", "1.16.0"]) {
      const rejected = await snapshot(version);
      expect(rejected.status).toBe(426);
      expect(rejected.headers.get("cache-control")).toBe("no-store");
    }
    expect((await snapshot("1.17.0")).status).toBe(200);
  });

  it("preserves folder bindings with and without the App device fields header", async () => {
    const owner = member();
    const { hostId } = await createComputerUseBddApi(
      context,
    ).startComputerUseHost(owner, { hostName: "Studio" });
    signIn(owner);
    const id = createProjectOperationId(now(), randomUUID());
    const path = "~/workspace/site";
    await accept(
      projectsApi.create({
        headers,
        body: { id, eventId: id, name: "Site", deviceId: hostId, path },
      }),
      [201],
    );
    const created = await accept(
      threadsApi.create({
        headers,
        body: { model: null, workspace: { deviceId: hostId, path } },
      }),
      [201],
    );
    // The typed client reparses both wire shapes into deviceId.
    const request = setupRawAppRequest({
      context,
      routes: [...chatThreadRoutes, ...projectRoutes],
    });
    const appHeaders = {
      ...headers,
      "X-Client-Type": "App",
      "X-Client-Version": webClientCompatibility.minimumSupportedVersion,
    };
    const legacy = { connectionId: hostId, path };
    for (const clientHeaders of [
      appHeaders,
      { ...appHeaders, "X-Okou-Device-Fields": "1" },
    ]) {
      const threads = await accept(
        request(chatThreadsContract.events.path, { headers: clientHeaders }),
        [200],
      );
      const projects = await accept(
        request(projectsContract.events.path, { headers: clientHeaders }),
        [200],
      );
      const workspace =
        clientHeaders === appHeaders ? legacy : { ...legacy, deviceId: hostId };
      expect(threads.body).toMatchObject({
        events: expect.arrayContaining([
          expect.objectContaining({ chatThreadId: created.body.id, workspace }),
        ]),
      });
      const folder =
        clientHeaders === appHeaders ? legacy : { deviceId: hostId, path };
      expect(projects.body).toMatchObject({
        events: [{ projectId: id, ...folder }],
      });
    }
  });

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
            deviceId: host.hostId,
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
      deviceId: host.hostId,
      path: "~/Downloads/V60_Smooth90_ClearOpening",
    });

    const initialMeta = await accept(
      metadataApi.get({ headers, params: { id: first.body.id } }),
      [200],
    );
    expect(initialMeta.body.workspace).toStrictEqual({
      connectionId: host.hostId,
      deviceId: host.hostId,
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
            deviceId: host.hostId,
            path: "~/code/okou",
          },
        },
      }),
      [200],
    );
    expect(updated.body.workspace).toStrictEqual({
      deviceId: host.hostId,
      path: "~/code/okou",
    });

    const secondMeta = await accept(
      metadataApi.get({ headers, params: { id: second.body.id } }),
      [200],
    );
    expect(secondMeta.body.workspace).toStrictEqual({
      connectionId: host.hostId,
      deviceId: host.hostId,
      path: "~/code/okou",
    });

    const recent = await accept(workspaceApi.recent({ headers }), [200]);
    expect(recent.body.workspaces).toStrictEqual([
      { deviceId: host.hostId, path: "~/code/okou" },
      {
        deviceId: host.hostId,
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
        workspace: {
          deviceId: host.hostId,
          connectionId: host.hostId,
          path: "~/code/okou",
        },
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
          deviceId: otherHost.hostId,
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
          deviceId: otherHost.hostId,
          path: "~/Projects/secret",
        },
      },
    });
    expect(updateRejected.status).toBe(404);
  });

  it(
    "passes the current project ID for on-demand workspace lookup",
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
            deviceId: host.hostId,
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
      expect(execution.prompt).toContain(
        `okou project get ${projectId} --json`,
      );
    },
  );

  it("allows deleting a remote device even when a local-folder project references its Desktop connection", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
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
          deviceId: host.hostId,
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
      deviceId: host.hostId,
      path: "~/workspace/okou",
    });
  });
});
