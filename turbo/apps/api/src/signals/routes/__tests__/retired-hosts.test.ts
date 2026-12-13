import { randomUUID } from "node:crypto";
import { computerUseAuthorizationRequestsContract } from "@okouai/api-contracts/contracts/computer-use";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { retiredHostRoutes } from "../retired-hosts";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

describe("retired host routes", () => {
  it("returns 404 for retired Computer Use authorization get and apply requests", async () => {
    const api = setupApp({ context, routes: retiredHostRoutes })(
      computerUseAuthorizationRequestsContract,
    );
    const requestToken = "retired_request_token";
    const expected = {
      error: {
        code: "NOT_FOUND",
        message: "Computer Use authorization request not found",
      },
    };

    const readResponse = await accept(
      api.get({ headers, params: { requestToken } }),
      [404],
    );
    expect(readResponse.body).toStrictEqual(expected);

    const applyResponse = await accept(
      api.apply({
        headers,
        params: { requestToken },
        body: { computerUseHostId: randomUUID() },
      }),
      [404],
    );
    expect(applyResponse.body).toStrictEqual(expected);
  });
});
