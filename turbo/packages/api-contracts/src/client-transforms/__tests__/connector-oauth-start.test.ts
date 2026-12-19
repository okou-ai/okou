import { describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_IOS,
} from "../../contracts/client-headers";
import {
  connectorOauthStartIosTransforms,
  connectorOpenIdStartIosTransforms,
} from "../connector-oauth-start";
import { selectClientResponseTransforms } from "../select";

// `responses["200"].schema` of POST /api/connectors/:connectorSlug/oauth/start
// and /openid/start in `runtime-api-schema.json` before #57546.
const uuidJsonSchema: core.JSONSchema.JSONSchema = {
  format: "uuid",
  pattern:
    "^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)$",
  type: "string",
};

const previousOauthStartJsonSchema: core.JSONSchema.JSONSchema = {
  $schema: "https://json-schema.org/draft/2020-12/schema",
  additionalProperties: false,
  properties: {
    authorizationUrl: { type: "string" },
    connectionId: uuidJsonSchema,
    nativeAppAuthorization: {
      additionalProperties: false,
      properties: {
        callbackUrl: { type: "string" },
        exchangeUrl: { type: "string" },
        provider: {
          enum: ["strava", "tiktok", "dropbox", "spotify"],
          type: "string",
        },
      },
      required: ["provider"],
      type: "object",
    },
    nativeCallbackUrl: { type: "string" },
    oauthAttemptId: uuidJsonSchema,
  },
  required: ["authorizationUrl", "oauthAttemptId"],
  type: "object",
};

const previousOauthStartSchema = fromJSONSchema(previousOauthStartJsonSchema);

const ATTEMPT_ID = "11111111-2222-4333-8444-555555555555";

const currentGoogleNativeStartBody = {
  authorizationUrl: "https://accounts.google.com/o/oauth2/v2/auth?state=s",
  nativeCallbackUrl: `https://app.okou.ai/native/connector-authorization?attemptId=${ATTEMPT_ID}`,
  oauthAttemptId: ATTEMPT_ID,
  nativeAppAuthorization: {
    provider: "google" as const,
    serverClientId: "google-web-client-id.apps.googleusercontent.com",
    scopes: ["https://www.googleapis.com/auth/gmail.modify"],
    state: "android-https-v1:test-state",
  },
};

const currentIosStravaStartBody = {
  authorizationUrl: "https://www.strava.com/oauth/mobile/authorize?state=s",
  nativeCallbackUrl: `https://app.okou.ai/native/connector-authorization?attemptId=${ATTEMPT_ID}`,
  oauthAttemptId: ATTEMPT_ID,
  nativeAppAuthorization: {
    provider: "strava" as const,
  },
};

describe("connector oauth start iOS transforms", () => {
  it("documents that provider: google breaks the previous iOS shape", () => {
    expect(
      previousOauthStartSchema.safeParse(currentGoogleNativeStartBody).success,
    ).toBe(false);
  });

  it("renders the old shape for installed iOS builds while leaving Android responses untouched", () => {
    for (const { transforms, path } of [
      {
        transforms: connectorOauthStartIosTransforms,
        path: "/api/connectors/:connectorSlug/oauth/start",
      },
      {
        transforms: connectorOpenIdStartIosTransforms,
        path: "/api/connectors/:connectorSlug/openid/start",
      },
    ]) {
      const [transform, ...rest] = selectClientResponseTransforms({
        transforms,
        client: CLIENT_TYPE_IOS,
        version: "0.73.0",
        method: "POST",
        path,
        status: 200,
      });

      expect(rest).toStrictEqual([]);
      expect(
        previousOauthStartSchema.parse(
          transform?.transform(currentGoogleNativeStartBody),
        ),
      ).toStrictEqual({
        authorizationUrl: currentGoogleNativeStartBody.authorizationUrl,
        nativeCallbackUrl: currentGoogleNativeStartBody.nativeCallbackUrl,
        oauthAttemptId: ATTEMPT_ID,
      });
      expect(
        previousOauthStartSchema.parse(
          transform?.transform(currentIosStravaStartBody),
        ),
      ).toStrictEqual(currentIosStravaStartBody);

      expect(
        selectClientResponseTransforms({
          transforms,
          client: CLIENT_TYPE_ANDROID,
          version: "0.172.0",
          method: "POST",
          path,
          status: 200,
        }),
      ).toStrictEqual([]);
    }
  });
});
