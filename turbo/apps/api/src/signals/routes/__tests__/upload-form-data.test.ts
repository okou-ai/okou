import { orgLogoContract } from "@okouai/api-contracts/contracts/org-logo";
import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { setupRawAppRequest } from "../../../__tests__/test-helpers";
import { orgLogoRoutes } from "../org-logo";
import { createBddApi } from "./helpers/api-bdd";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const request = setupRawAppRequest({ context, routes: orgLogoRoutes });

describe(`POST ${orgLogoContract.post.path}`, () => {
  it.each([
    ["application/json", "{}"],
    ["multipart/form-data; boundary=upload", "--upload\r\n"],
  ])("rejects invalid form data sent as %s", async (contentType, body) => {
    const actor = bdd.user({ orgRole: "org:admin" });
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );

    const response = await request(orgLogoContract.post.path, {
      method: "POST",
      headers: {
        authorization: "Bearer clerk-session",
        "content-type": contentType,
      },
      body,
    });

    expect(response.status).toBe(400);
    expect(response.body).toMatchObject({ error: { code: "BAD_REQUEST" } });
  });
});
