import { orgLogoContract } from "@okouai/api-contracts/contracts/org-logo";
import { voiceIoTranscribeContract } from "@okouai/api-contracts/contracts/voice-io-transcribe";
import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { setupRawAppRequest } from "../../../__tests__/test-helpers";
import { orgLogoRoutes } from "../org-logo";
import { voiceIoTranscribeRoutes } from "../voice-io-transcribe";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const request = setupRawAppRequest({
  context,
  routes: [...orgLogoRoutes, ...voiceIoTranscribeRoutes],
});

describe.each([orgLogoContract.post, voiceIoTranscribeContract.segment])(
  "POST $path",
  ({ path }) => {
    it.each([
      ["application/json", "{}"],
      ["multipart/form-data; boundary=upload", "--upload\r\n"],
    ])("rejects invalid form data sent as %s", async (contentType, body) => {
      const actor = bdd.user({ orgRole: "org:admin" });
      if (path === voiceIoTranscribeContract.segment.path) {
        await runs.grantProEntitlement(actor);
      }
      createRouteMocks(context).clerk.session(
        actor.userId,
        actor.orgId,
        actor.orgRole,
      );

      const response = await request(path, {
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
  },
);
