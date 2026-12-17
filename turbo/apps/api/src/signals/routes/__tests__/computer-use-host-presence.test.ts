import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { randomUUID } from "node:crypto";
import { server } from "../../../mocks/server";
import { http, HttpResponse } from "msw";
import { computerUseSessionHostsContract } from "@okouai/api-contracts/contracts/computer-use";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { computerUseRoutes } from "../computer-use";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";

const context = testContext();
const computerUse = createComputerUseBddApi(context);
const sessionHeaders = Object.freeze({ authorization: "Bearer clerk-session" });

interface PresenceHost {
  readonly actor: ApiTestUser;
  readonly hostId: string;
  readonly connectionGeneration: number;
  readonly installationId: string;
}

function sessionHosts() {
  return setupApp({ context, routes: computerUseRoutes })(
    computerUseSessionHostsContract,
  );
}

function desktopSession(actor: ApiTestUser, status = "active") {
  const sessionId = `sess_${actor.userId}`;
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { ...actor, sessionId };
    },
  });
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId: actor.userId,
    status,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: [
        {
          organization: { id: actor.orgId ?? "" },
          publicUserData: { userId: actor.userId },
          role: actor.orgRole ?? "org:admin",
        },
      ],
      totalCount: 1,
    },
  );
}

function runtimeBody(
  hostName = "BDD Desktop",
  supportedCapabilities = ["node.tunnel.v2"],
) {
  return {
    hostName,
    appVersion: "1.9.1",
    osVersion: "macOS 15",
    supportedCapabilities,
    permissions: { accessibility: true, screenRecording: true },
  };
}

function setPresence(present: boolean | ((path: string) => boolean)) {
  server.use(
    http.get("*/v1/nodes/:host/:generation/presence", ({ request }) => {
      const online =
        typeof present === "function"
          ? present(new URL(request.url).pathname)
          : present;
      return new HttpResponse(null, { status: online ? 204 : 409 });
    }),
  );
}
async function registerPresenceHost(
  actor: ApiTestUser,
  options: { installationId?: string } = {},
): Promise<PresenceHost> {
  desktopSession(actor);
  const installationId = options.installationId ?? randomUUID();
  const response = await accept(
    sessionHosts().register({
      headers: sessionHeaders,
      body: {
        ...runtimeBody(),
        installationId,
        rendezvous: true,
      },
    }),
    [200],
  );
  return {
    actor,
    hostId: response.body.hostId,
    connectionGeneration: response.body.connectionGeneration,
    installationId,
  };
}

async function presentAdminHost(): Promise<PresenceHost> {
  const bdd = createBddApi(context);
  const admin = bdd.user();
  await bdd.provisionWorkspace(admin);
  setPresence(true);
  return await registerPresenceHost(admin);
}

async function listedHost(host: PresenceHost) {
  const listing = await computerUse.listComputerUseHosts(host.actor);
  const listed = listing.hosts.find((candidate) => {
    return candidate.id === host.hostId;
  });
  if (!listed) {
    throw new Error("Expected the Desktop host in the listing");
  }
  return listed;
}

function hostPath(host: PresenceHost) {
  desktopSession(host.actor);
  return {
    headers: sessionHeaders,
    params: { hostId: host.hostId },
    body: { connectionGeneration: host.connectionGeneration },
  };
}

test("computer-use-host-presence-001 keeps an idle present host online and follows presence leave", async () => {
  const host = await presentAdminHost();
  mockNow(now() + 120_000);

  await expect(listedHost(host)).resolves.toMatchObject({ status: "online" });

  setPresence(false);
  await expect(listedHost(host)).resolves.toMatchObject({
    status: "offline",
  });
});

test("a replaced connection cannot borrow another listed host's presence", async () => {
  const first = await presentAdminHost();
  await publicPlanLifecycle(context, first.actor).update("active");
  const second = await registerPresenceHost(first.actor, {});
  await registerPresenceHost(first.actor, {
    installationId: first.installationId,
  });
  setPresence((channel) => {
    return [first, second].some((host) => {
      return channel.endsWith(
        `/${host.hostId}/${host.connectionGeneration}/presence`,
      );
    });
  });
  mockNow(now() + 31_000);

  const { hosts } = await computerUse.listComputerUseHosts(first.actor);
  expect(hosts).toStrictEqual(
    expect.arrayContaining([
      expect.objectContaining({ id: first.hostId, status: "offline" }),
      expect.objectContaining({ id: second.hostId, status: "online" }),
    ]),
  );
});

test("computer-use-host-presence-008 syncs changed capabilities and keeps stop authoritative over presence", async () => {
  const host = await presentAdminHost();

  await accept(
    sessionHosts().state({
      ...hostPath(host),
      body: {
        ...runtimeBody("Updated Mac", ["app.state", "node.rendezvous.v1"]),
        connectionGeneration: host.connectionGeneration,
      },
    }),
    [200],
  );
  await expect(listedHost(host)).resolves.toMatchObject({
    displayName: "Updated Mac",
    supportedCapabilities: ["app.state", "node.rendezvous.v1"],
  });

  await accept(sessionHosts().stop(hostPath(host)), [200]);
  await expect(listedHost(host)).resolves.toMatchObject({
    status: "offline",
  });
  await accept(sessionHosts().rendezvous(hostPath(host)), [409]);
});

test("computer-use-host-presence-006 removes a revoked host session despite retained presence", async () => {
  const host = await presentAdminHost();
  mockNow(now() + 31_000);
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: `sess_${host.actor.userId}`,
    userId: host.actor.userId,
    status: "revoked",
  });

  await expect(listedHost(host)).resolves.toMatchObject({
    status: "offline",
  });
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { ...host.actor, sessionId: `sess_${host.actor.userId}` };
    },
  });
  await accept(
    sessionHosts().rendezvous({
      headers: sessionHeaders,
      params: { hostId: host.hostId },
      body: {
        connectionGeneration: host.connectionGeneration,
      },
    }),
    [409],
  );
});
