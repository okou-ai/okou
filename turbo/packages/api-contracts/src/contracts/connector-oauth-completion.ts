import {
  discriminatedUnion,
  literal,
  object,
  record,
  string,
  uuid,
  type infer as zInfer,
} from "zod";

import { connectorNativeAppReturnSchema } from "../validators/connectors";
import { authHeadersSchema, initContract } from "./base";
import { connectorSlugSchema } from "./connector-identity";
import { connectorOauthCallbackResultSchema } from "./connectors-slug-callback";
import { apiErrorSchema } from "./errors";

// A native client keeps a random 32-byte base64url proof locally. Register
// only the lowercase hex SHA-256 digest of that string at start.
const nativeProof = string().regex(/^[A-Za-z0-9_-]{43}$/u);
export const connectorOAuthBindingRequestSchema = discriminatedUnion("mode", [
  object({ mode: literal("web"), confirmationId: uuid().optional() }).strict(),
  object({
    mode: literal("native"),
    proofHash: string().regex(/^[0-9a-f]{64}$/u),
  }).strict(),
]);

export type ConnectorOAuthBindingRequest = zInfer<
  typeof connectorOAuthBindingRequestSchema
>;

const target = discriminatedUnion("kind", [
  object({ kind: literal("builtin"), connectorSlug: connectorSlugSchema }),
  object({ kind: literal("automatic") }),
  object({ kind: literal("custom") }),
]);
export type ConnectorOAuthReturnTarget = zInfer<typeof target>;

export const connectorOAuthProviderResultSchema = record(
  string().min(1).max(128),
  string().max(8192),
);
const ticket = string().regex(/^[A-Za-z0-9_-]{43}$/u);

const c = initContract();
export const connectorOAuthCompletionContract = c.router({
  // App-hosted callbacks use this endpoint instead of the legacy JSON GET.
  submitReturn: {
    method: "POST",
    path: "/api/connector-oauth/returns",
    headers: authHeadersSchema,
    body: object({
      target,
      query: connectorOAuthProviderResultSchema,
    }).strict(),
    responses: {
      200: object({
        attemptId: uuid(),
        ticket,
        nativeAppReturn: connectorNativeAppReturnSchema.optional(),
        desktopReturn: literal(true).optional(),
      }),
      400: apiErrorSchema,
      409: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Stage a connector OAuth return for authenticated completion",
  },
  complete: {
    method: "POST",
    path: "/api/connector-oauth/complete",
    headers: authHeadersSchema,
    body: discriminatedUnion("kind", [
      object({
        kind: literal("return"),
        attemptId: uuid(),
        ticket,
        proof: nativeProof.optional(),
      }).strict(),
      object({
        kind: literal("sdk"),
        attemptId: uuid(),
        proof: nativeProof,
        query: connectorOAuthProviderResultSchema,
      }).strict(),
    ]),
    responses: {
      200: connectorOauthCallbackResultSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Complete connector OAuth in the initiating client",
  },
});

export type ConnectorOAuthCompletionRequest = zInfer<
  typeof connectorOAuthCompletionContract.complete.body
>;
