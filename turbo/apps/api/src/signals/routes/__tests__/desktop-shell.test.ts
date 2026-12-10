import { randomUUID } from "node:crypto";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { afterEach, describe, expect, it, onTestFinished } from "vitest";
import type { infer as zInfer } from "zod";
import type { desktopShellSessionSchema } from "@okouai/api-contracts/contracts/desktop-shell-schemas";
import {
  computerUseAccessRevokedEvent,
  computerUseHostChannelName,
} from "@okouai/api-contracts/contracts/realtime";
import {
  remoteDevicesContract,
  type RemoteDeviceAccess,
} from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import {
  accept,
  testContext,
  type TestContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, now, withMockNowForTest } from "../../../lib/time";
import { settleIncludingAbort } from "../../utils";
import { remoteDevicesRoutes } from "../remote-devices";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createPublicComputerUseHosts } from "./helpers/public-computer-use-hosts";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const SHELL_COMMAND_KINDS = Object.freeze([
  "shell.cmd",
  "shell.list",
  "shell.status",
  "shell.close",
] as const);

function shellCapabilities(permissionId: string): readonly string[] {
  return [...SHELL_COMMAND_KINDS, `shell.permission:${permissionId}`];
}

function shellHostOptions(
  permissionId: string,
  overrides: {
    readonly hostName?: string;
    readonly installationId?: string;
    readonly permissions?: {
      readonly accessibility: boolean;
      readonly screenRecording: boolean;
    };
  } = {},
) {
  return {
    supportedCapabilities: shellCapabilities(permissionId),
    ...overrides,
  };
}

function shellSessionFixture(
  id: string,
  overrides: Partial<zInfer<typeof desktopShellSessionSchema>> = {},
) {
  return {
    id,
    state: "open" as const,
    initialCwd: "/Users/test",
    cwd: "/Users/test",
    commandState: "running" as const,
    exitCode: null,
    shellExitCode: null,
    shellExitSignal: null,
    closeReason: null,
    oldestCursor: 0,
    endCursor: 12,
    cols: 120,
    rows: 40,
    ...overrides,
  };
}

function orgActor(actor: ApiTestUser) {
  if (!actor.orgId) {
    throw new Error("Expected an organization member");
  }
  return {
    userId: actor.userId,
    orgId: actor.orgId,
    orgRole: actor.orgRole,
  };
}

function expectShellQueued<T extends { readonly commandId: string }>(response: {
  readonly body: T | { readonly error: { readonly code: string } };
}): T {
  if ("commandId" in response.body) {
    return response.body;
  }
  throw new Error(
    `Expected queued Shell command body, got ${response.body.error.code}`,
  );
}

interface DesktopShellSuiteApis {
  readonly bdd: ReturnType<typeof createBddApi>;
  readonly runs: ReturnType<typeof createRunsApi>;
  readonly chatFixture: ReturnType<typeof createChatEventsFixture>;
  readonly webhooks: ReturnType<typeof createWebhookCallbackApi>;
}

/** Lightweight Desktop Shell scenario using built-in limited-free Runs and one direct runner. */
function createDesktopShellFixture(
  context: TestContext,
  apis: DesktopShellSuiteApis,
) {
  const { bdd, runs, chatFixture, webhooks } = apis;
  const hosts = createPublicComputerUseHosts(context);
  const member = bdd.user();

  let restoreExternal = captureConnectorExternalState(context);
  let acceptedTime = now();
  const activeRuns = new Map<string, string>();

  onTestFinished(async () => {
    const previous = captureConnectorExternalState(context);
    restoreExternal();
    const errors: unknown[] = [];
    const cleaned = await settleIncludingAbort(() => {
      return withMockNowForTest(acceptedTime, async () => {
        for (const [runId, sandboxToken] of activeRuns) {
          const cancelled = await settleIncludingAbort(async () => {
            const cancelResponse = await runs.requestCancelRun(
              member,
              runId,
              [200, 400],
            );
            if (cancelResponse.status === 200) {
              await webhooks.requestAgentComplete(
                { runId, exitCode: 1, error: "Run cancelled" },
                { authorization: `Bearer ${sandboxToken}` },
                [200],
              );
            }
          });
          if (!cancelled.ok) {
            errors.push(cancelled.error);
          }
        }
        activeRuns.clear();
        const stoppedHosts = await settleIncludingAbort(() => {
          return hosts.cleanup();
        });
        if (!stoppedHosts.ok) {
          errors.push(stoppedHosts.error);
        }
      });
    });
    previous();
    if (!cleaned.ok) {
      errors.push(cleaned.error);
    }
    if (errors.length === 1) {
      throw errors[0];
    }
    if (errors.length > 1) {
      throw new AggregateError(errors, "Desktop Shell fixture cleanup failed");
    }
  });

  function run<T>(operation: () => Promise<T>): Promise<T> {
    acceptedTime = now();
    return operation();
  }

  const computerUseBase = createComputerUseBddApi(context, run);
  const computerUse = {
    ...computerUseBase,
    startComputerUseHost(
      actor: ApiTestUser,
      options?: Parameters<typeof computerUseBase.startComputerUseHost>[1],
    ) {
      return hosts.start(actor, run, options);
    },
  };

  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
    data: member.orgId
      ? [
          {
            role: member.orgRole ?? "org:admin",
            organization: { id: member.orgId },
          },
        ]
      : [],
  });
  chatFixture.chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", "bdd-desktop-shell-key");
  const readyPromise = run(async () => {
    await Promise.all([
      runs.configureRunnerGroup({ maxConcurrent: 4 }),
      deliverOrganizationCreated(context, member),
    ]);
    restoreExternal = captureConnectorExternalState(context);
  });

  function ensurePrepared(): Promise<void> {
    return readyPromise;
  }

  async function cancelRun(runId: string, sandboxToken: string) {
    await run(async () => {
      await runs.requestCancelRun(member, runId, [200]);
      await webhooks.requestAgentComplete(
        { runId, exitCode: 1, error: "Run cancelled" },
        { authorization: `Bearer ${sandboxToken}` },
        [200],
      );
      activeRuns.delete(runId);
    });
  }

  async function launchRun(hostId?: string, threadId?: string) {
    await ensurePrepared();
    for (const [previousRunId, previousSandboxToken] of activeRuns) {
      await cancelRun(previousRunId, previousSandboxToken);
    }
    return await run(async () => {
      const launched = await chatFixture.sendChatRun(member, {
        prompt: "Use the selected Desktop",
        model: null,
        computerUseHostId: hostId ?? null,
        ...(threadId ? { threadId } : {}),
      });
      const execution = await runs.executionInput(launched.runId);
      const token = execution.platformEnvironment.OKOU_TOKEN;
      if (!token) {
        throw new Error("Expected the execution's Okou token");
      }
      activeRuns.set(launched.runId, execution.sandboxToken);
      return {
        token,
        runId: launched.runId,
        threadId: launched.threadId,
        sandboxToken: execution.sandboxToken,
      };
    });
  }

  return {
    member,
    memberIdentity: orgActor(member),
    computerUse,
    run,
    launchRun,
  };
}

describe("Desktop Shell command pipeline", () => {
  const context = testContext();
  const suiteApis: DesktopShellSuiteApis = {
    bdd: createBddApi(context),
    runs: createRunsApi(context),
    chatFixture: createChatEventsFixture(context),
    webhooks: createWebhookCallbackApi(context),
  };

  afterEach(() => {
    clearMockNow();
  });

  it(
    "pf-342 uses live Remote Device access to admit and claim Shell operations",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fixture = createDesktopShellFixture(context, suiteApis);
      const { member, memberIdentity } = fixture;
      const permissionId = randomUUID();
      const capabilities = shellCapabilities(permissionId);
      const remoteDevices = setupApp({
        context,
        routes: remoteDevicesRoutes,
      })(remoteDevicesContract);

      function memberHeaders() {
        createRouteMocks(context).clerk.session(
          memberIdentity.userId,
          memberIdentity.orgId,
          memberIdentity.orgRole,
        );
        return { authorization: "Bearer clerk-session" };
      }

      async function setAccess(deviceId: string, body: RemoteDeviceAccess) {
        await fixture.run(() => {
          return accept(
            remoteDevices.setAccess({
              headers: memberHeaders(),
              params: { deviceId },
              body,
            }),
            [200],
          );
        });
      }

      await fixture.run(() => {
        return updateFeatureSwitchesForUser(context, memberIdentity, {
          [FeatureSwitchKey.RemoteDevices]: true,
        });
      });

      const host = await fixture.computerUse.startComputerUseHost(
        member,
        shellHostOptions(permissionId),
      );
      const directory = await fixture.run(() => {
        return accept(remoteDevices.list({ headers: memberHeaders() }), [200]);
      });
      const device = directory.body.devices.find((candidate) => {
        return candidate.connections.some((connection) => {
          return connection.kind === "desktop" && connection.id === host.hostId;
        });
      });
      if (!device) {
        throw new Error(`Expected remote device for host ${host.hostId}`);
      }

      const run = await fixture.launchRun();

      // Legacy shell authorization is replaced by Remote Device access.
      const legacyAuth = await fixture.computerUse.requestDesktopShellAccess(
        { bearer: run.token },
        "Run pwd in local shell",
        [409],
      );
      expect(legacyAuth.body).toMatchObject({
        error: { code: "REMOTE_DEVICE_ACCESS_REQUIRED" },
      });

      // Denied Remote Device access blocks Shell admission with 404.
      await setAccess(device.id, { mode: "denied" });
      const deniedCreate =
        await fixture.computerUse.requestCreateDesktopShellCommand(
          { bearer: run.token },
          {
            hostId: host.hostId,
            kind: "shell.cmd",
            command: "pwd",
            waitMs: 1000,
          },
          [404],
        );
      expect(deniedCreate.body).toMatchObject({
        error: {
          code: "NOT_FOUND",
          message: expect.stringContaining("okou remote request-access"),
        },
      });
      await expect(
        fixture.computerUse.claimNextComputerUseCommand(
          host.connection,
          capabilities,
        ),
      ).resolves.toStrictEqual({ status: "idle" });

      // Allowing the Remote Device admits and claims Shell without legacy approval.
      await setAccess(device.id, { mode: "always" });
      const allowedCreate =
        await fixture.computerUse.requestCreateDesktopShellCommand(
          { bearer: run.token },
          {
            hostId: host.hostId,
            kind: "shell.cmd",
            command: "pwd",
            waitMs: 1000,
          },
          [200],
        );
      const claimed = await fixture.computerUse.claimNextComputerUseCommand(
        host.connection,
        capabilities,
      );
      expect(claimed.status).toBe("command");
      if (claimed.status === "command") {
        expect(claimed.command).toMatchObject({
          id: expectShellQueued(allowedCreate).commandId,
          hostId: host.hostId,
          kind: "shell.cmd",
          threadId: run.threadId,
        });
        const secretOutput = "secret-shell-output-token";
        await fixture.computerUse.completeComputerUseCommandWith(
          host.connection,
          claimed.command.id,
          {
            status: "succeeded",
            result: {
              outputBase64: Buffer.from(secretOutput, "utf8").toString(
                "base64",
              ),
              session: shellSessionFixture(randomUUID()),
            },
          },
        );
        const shellAudit = await fixture.computerUse.listComputerUseAuditEvents(
          fixture.member,
          { commandId: claimed.command.id },
        );
        expect(shellAudit.auditEvents).toHaveLength(1);
        expect(shellAudit.auditEvents[0]).toMatchObject({
          commandId: claimed.command.id,
          hostId: host.hostId,
          kind: "shell.cmd",
          event: "completed",
          redactedResult: expect.objectContaining({
            outputBytes: Buffer.byteLength(secretOutput, "utf8"),
          }),
        });
        const serializedAudit = JSON.stringify(shellAudit.auditEvents[0]);
        expect(serializedAudit).not.toContain(secretOutput);
        expect(serializedAudit).not.toContain("outputBase64");
      }

      // Denying Remote Device access before dispatch blocks claim, fails queued Shell, and notifies the host.
      const queuedAfter =
        await fixture.computerUse.requestCreateDesktopShellCommand(
          { bearer: run.token },
          {
            hostId: host.hostId,
            kind: "shell.list",
            waitMs: 10_000,
          },
          [200],
        );
      await setAccess(device.id, { mode: "denied" });
      await flushWaitUntilForTest();
      expect(
        channelsPublishedTo(context.mocks, computerUseAccessRevokedEvent),
      ).toContain(
        computerUseHostChannelName(
          memberIdentity.userId,
          memberIdentity.orgId,
          host.hostId,
          host.connection.connectionGeneration,
        ),
      );
      await expect(
        fixture.computerUse.claimNextComputerUseCommand(
          host.connection,
          capabilities,
        ),
      ).resolves.toStrictEqual({ status: "idle" });

      // Even after restoring Remote Device access, the interrupted command stays failed and is never replayed.
      await setAccess(device.id, { mode: "always" });
      await expect(
        fixture.computerUse.claimNextComputerUseCommand(
          host.connection,
          capabilities,
        ),
      ).resolves.toStrictEqual({ status: "idle" });

      const failedQueued = await fixture.computerUse.readComputerUseCommand(
        { bearer: run.token },
        expectShellQueued(queuedAfter).commandId,
      );
      expect(failedQueued).toMatchObject({
        status: "failed",
        error: {
          code: "permission_denied",
          message: expect.stringContaining(
            "Shell access changed before dispatch",
          ),
        },
      });
    },
  );
});
