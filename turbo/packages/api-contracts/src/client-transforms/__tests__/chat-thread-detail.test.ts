import { describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_IOS,
} from "../../contracts/client-headers";
import { chatThreadDetailTransforms } from "../chat-thread-detail";
import { selectClientResponseTransforms } from "../select";

// `responses["200"].schema` of GET /api/chat-threads/:id for both the ios and
// android owners in `current.json` of the `runtime-api-schema-prod` release,
// downloaded on 2026-12-07.
const previousDetailJsonSchema: core.JSONSchema.JSONSchema = {
  $schema: "https://json-schema.org/draft/2020-12/schema",
  additionalProperties: false,
  properties: {
    cancellationRecoveryPending: { type: "boolean" },
    lastReadAt: { type: ["string", "null"] },
  },
  required: ["lastReadAt", "cancellationRecoveryPending"],
  type: "object",
};
const previousDetailSchema = fromJSONSchema(previousDetailJsonSchema);

const currentBody = { lastReadAt: "2026-12-07T00:00:00.000Z" };

describe("chat thread detail native transforms", () => {
  it("documents that the current body breaks the old shape", () => {
    expect(previousDetailSchema.safeParse(currentBody).success).toBe(false);
  });

  it.each([CLIENT_TYPE_IOS, CLIENT_TYPE_ANDROID])(
    "renders the old shape for installed %s builds",
    (client) => {
      const [transform, ...rest] = selectClientResponseTransforms({
        transforms: chatThreadDetailTransforms,
        client,
        version: "0.73.0",
        method: "GET",
        path: "/api/chat-threads/:id",
        status: 200,
      });

      expect(rest).toStrictEqual([]);
      expect(
        previousDetailSchema.parse(transform?.transform(currentBody)),
      ).toStrictEqual({
        lastReadAt: "2026-12-07T00:00:00.000Z",
        cancellationRecoveryPending: false,
      });
    },
  );
});
