import { randomUUID } from "node:crypto";
import {
  chatThreadWorkspaceContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { settleIncludingAbort } from "../../utils";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { chatThreadWorkspaceRoutes } from "../chat-threads-workspace";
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
  userId = `user_${randomUUID()}`,
): ApiTestUser {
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
  routes: [...chatThreadCreateRoutes, ...chatThreadWorkspaceRoutes],
});
const threadsApi = app(chatThreadsContract);
const workspaceApi = app(chatThreadWorkspaceContract);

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
  });

  it("rejects Desktop connections owned by another member on create and update", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const other = member(owner.orgId ?? undefined);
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
      const created = await accept(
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
      expect(prompt).toContain("- Desktop: online, last seen ");
      expect(prompt).toContain("Device access: not allowed right now");
      expect(prompt).toContain(
        `okou pipe forward <port> --connection-id ${host.hostId}`,
      );
      expect(prompt).toContain("cloud sandbox with its own file system");
    },
  );
});
