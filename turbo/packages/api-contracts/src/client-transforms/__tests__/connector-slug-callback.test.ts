import { describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import { CLIENT_TYPE_IOS } from "../../contracts/client-headers";
import { connectorSlugCallbackIosTransforms } from "../connector-slug-callback";
import { selectClientResponseTransforms } from "../select";

// `responses["200"].schema` of GET /api/connectors/:connectorSlug/callback for
// the ios owner in `runtime-api-schema.json` before #57545.
const previousNativeAppReturnJsonSchema: core.JSONSchema.JSONSchema = {
  additionalProperties: false,
  properties: {
    attemptId: {
      format: "uuid",
      pattern:
        "^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$",
      type: "string",
    },
    httpsHost: {
      enum: ["app.okou.ai", "staging-app.omby.ai"],
      type: "string",
    },
    platform: {
      const: "ios",
      type: "string",
    },
  },
  required: ["platform", "attemptId"],
  type: "object",
};

const uuidJsonSchema: core.JSONSchema.JSONSchema = {
  format: "uuid",
  pattern:
    "^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$",
  type: "string",
};

const previousCallbackResultJsonSchema: core.JSONSchema.JSONSchema = {
  $schema: "https://json-schema.org/draft/2020-12/schema",
  oneOf: [
    {
      additionalProperties: false,
      properties: {
        customConnectorId: uuidJsonSchema,
        nativeAppReturn: previousNativeAppReturnJsonSchema,
        status: { const: "success", type: "string" },
        username: { type: ["string", "null"] },
      },
      required: ["status", "username"],
      type: "object",
    },
    {
      additionalProperties: false,
      properties: {
        customConnectorId: uuidJsonSchema,
        message: { type: "string" },
        nativeAppReturn: previousNativeAppReturnJsonSchema,
        status: { const: "error", type: "string" },
      },
      required: ["status", "message"],
      type: "object",
    },
  ],
};

const previousCallbackResultSchema = fromJSONSchema(
  previousCallbackResultJsonSchema,
);

const ATTEMPT_ID = "11111111-2222-4333-8444-555555555555";

const currentAndroidSuccessBody = {
  status: "success" as const,
  username: "octocat",
  nativeAppReturn: {
    platform: "android" as const,
    attemptId: ATTEMPT_ID,
    httpsHost: "app.okou.ai" as const,
  },
};

const currentIosSuccessBody = {
  status: "success" as const,
  username: "octocat",
  nativeAppReturn: {
    platform: "ios" as const,
    attemptId: ATTEMPT_ID,
    httpsHost: "app.okou.ai" as const,
  },
};

describe("connector slug callback iOS transforms", () => {
  it("documents that an Android nativeAppReturn breaks the old iOS shape", () => {
    expect(
      previousCallbackResultSchema.safeParse(currentAndroidSuccessBody).success,
    ).toBe(false);
  });

  it("renders the old shape for installed iOS builds while preserving iOS return metadata", () => {
    const [transform, ...rest] = selectClientResponseTransforms({
      transforms: connectorSlugCallbackIosTransforms,
      client: CLIENT_TYPE_IOS,
      version: "0.73.0",
      method: "GET",
      path: "/api/connectors/:connectorSlug/callback",
      status: 200,
    });

    expect(rest).toStrictEqual([]);
    expect(
      previousCallbackResultSchema.parse(
        transform?.transform(currentAndroidSuccessBody),
      ),
    ).toStrictEqual({
      status: "success",
      username: "octocat",
    });
    expect(
      previousCallbackResultSchema.parse(
        transform?.transform(currentIosSuccessBody),
      ),
    ).toStrictEqual(currentIosSuccessBody);
  });
});
