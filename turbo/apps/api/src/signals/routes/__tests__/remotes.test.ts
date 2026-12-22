import { randomUUID } from "node:crypto";

import { remotesContract } from "@okouai/api-contracts/contracts/remotes";

import {
  accept,
  androidClientCompatibility,
  testContext,
} from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { remotesRoutes } from "../remotes";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { makeIrohTransport, setupOkouRelayEnv } from "./helpers/iroh-host";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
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

async function readOverview(actor: ApiTestUser) {
  signIn(actor);
  const response = await accept(
    setupApp({ context, routes: remotesRoutes })(remotesContract).overview({
      headers,
    }),
    [200],
  );
  return response.body;
}

describe("GET /api/remotes/overview", () => {
  it("remotes-004 lists only the member's own Desktop hosts", async () => {
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    const colleague = member(owner.orgId ?? undefined);
    const otherOrgSelf = member(undefined, owner.userId);
    await desktops.startComputerUseHost(owner, { hostName: "Owned Desktop" });
    await desktops.startComputerUseHost(colleague, {
      hostName: "Colleague Desktop",
    });
    await desktops.startComputerUseHost(otherOrgSelf, {
      hostName: "Other Org Desktop",
    });

    const overview = await readOverview(owner);

    expect(overview.computerUseHosts).toStrictEqual([
      expect.objectContaining({
        displayName: "Owned Desktop",
        hostName: "Owned Desktop",
        status: "online",
      }),
    ]);
  });

  it("excludes Android hosts from the computer-use overview", async () => {
    setupOkouRelayEnv();
    androidClientCompatibility.minimumSupportedVersion = "0.191.0";
    const desktops = createComputerUseBddApi(context);
    const owner = member();
    await publicPlanLifecycle(context, owner).update("active");
    await desktops.startComputerUseHost(owner, { hostName: "Owned Desktop" });
    const phoneInstallationId = randomUUID();
    await desktops.startComputerUseHost(owner, {
      installationId: phoneInstallationId,
      hostKind: "android",
      hostName: "Owned Phone",
      appVersion: "0.191.0",
      osVersion: "Android 17",
      permissions: { accessibility: false, screenRecording: false },
      irohTransport: {
        ...makeIrohTransport(phoneInstallationId).transport,
        directAddrs: [],
      },
    });

    const overview = await readOverview(owner);

    expect(overview.computerUseHosts).toStrictEqual([
      expect.objectContaining({
        displayName: "Owned Desktop",
        hostName: "Owned Desktop",
        status: "online",
      }),
    ]);
  });
});
