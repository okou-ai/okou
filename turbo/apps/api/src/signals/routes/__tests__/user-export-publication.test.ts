import { userExportContract } from "@okouai/api-contracts/contracts/user-export";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { userExportRoutes } from "../user-export";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const exportsApi = setupApp({ context, routes: userExportRoutes })(
  userExportContract,
);

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

test("ops-logs.bdd-002 admits one active export and keeps its status private to the owner", async () => {
  const member = bdd.user({ orgRole: "org:member" });
  const peer = bdd.user({ orgId: member.orgId, orgRole: "org:member" });
  const headers = signIn(member);

  const before = await accept(exportsApi.get({ headers }), [200]);
  const first = await accept(
    exportsApi.post({ headers, body: undefined }),
    [202],
  );
  const repeated = await accept(
    exportsApi.post({ headers, body: undefined }),
    [202],
  );
  const active = await accept(exportsApi.get({ headers }), [200]);
  const peerStatus = await accept(
    exportsApi.get({ headers: signIn(peer) }),
    [200],
  );

  const idle = { job: null, canExport: true, nextExportAt: null };
  expect(before.body).toMatchObject(idle);
  expect(first.body).toMatchObject({ status: "pending" });
  expect(repeated.body).toMatchObject({
    jobId: first.body.jobId,
    status: expect.stringMatching(/^(pending|running)$/u),
  });
  expect(active.body).toMatchObject({
    job: {
      id: first.body.jobId,
      status: expect.stringMatching(/^(pending|running)$/u),
      downloadUrl: null,
    },
    canExport: false,
  });
  expect(peerStatus.body).toMatchObject(idle);
});
