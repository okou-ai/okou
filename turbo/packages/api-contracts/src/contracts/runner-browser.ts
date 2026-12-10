import { literal, object, string, url, uuid, type infer as zInfer } from "zod";

import { authHeadersSchema, initContract } from "./base";
import { browserActiveSessionSchema, browserExtensionSchema } from "./browser";
import { apiErrorSchema } from "./errors";
import { runnerHeartbeatGenerationSchema } from "./runner-primitives";

const c = initContract();

export const RUNNER_BROWSER_CDP_URL_MAX_LENGTH = 8192;

const runnerBrowserIdentitySchema = object({
  runnerId: uuid(),
  heartbeatGeneration: runnerHeartbeatGenerationSchema,
}).strict();

export type RunnerBrowserIdentity = zInfer<typeof runnerBrowserIdentitySchema>;

export const runnerBrowserInvalidateSchema = object({
  runId: uuid(),
  instanceId: uuid().nullable(),
}).strict();

export type RunnerBrowserInvalidate = zInfer<
  typeof runnerBrowserInvalidateSchema
>;

const runnerBrowserRunParamsSchema = object({ runId: uuid() }).strict();
const runnerBrowserRequestSchema = object({
  runnerIdentity: runnerBrowserIdentitySchema,
}).strict();

export const runnerBrowserCreateInputSchema = object({
  name: string().trim().min(1).max(64).optional(),
}).strict();

export type RunnerBrowserCreateInput = zInfer<
  typeof runnerBrowserCreateInputSchema
>;

const runnerBrowserConnectionSchema = object({
  browser: browserActiveSessionSchema,
  cdpUrl: url()
    .max(RUNNER_BROWSER_CDP_URL_MAX_LENGTH)
    .refine((value) => {
      return (
        new TextEncoder().encode(value).byteLength <=
        RUNNER_BROWSER_CDP_URL_MAX_LENGTH
      );
    }),
  extension: browserExtensionSchema,
}).strict();

export type RunnerBrowserConnection = zInfer<
  typeof runnerBrowserConnectionSchema
>;

const browserErrorResponses = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
  502: apiErrorSchema,
  503: apiErrorSchema,
} as const;

export const runnerBrowserContract = c.router({
  use: {
    method: "POST",
    path: "/api/runners/runs/:runId/browser/use",
    headers: authHeadersSchema,
    pathParams: runnerBrowserRunParamsSchema,
    body: runnerBrowserRequestSchema,
    responses: {
      200: runnerBrowserConnectionSchema,
      ...browserErrorResponses,
    },
    summary:
      "Resolve the current Run's Browser connection for the official Runner",
  },
  create: {
    method: "POST",
    path: "/api/runners/runs/:runId/browser/create",
    headers: authHeadersSchema,
    pathParams: runnerBrowserRunParamsSchema,
    body: runnerBrowserRequestSchema.extend(
      runnerBrowserCreateInputSchema.shape,
    ),
    responses: {
      201: runnerBrowserConnectionSchema,
      ...browserErrorResponses,
    },
    summary:
      "Open a named Browser window for the current Run's official Runner",
  },
  restart: {
    method: "POST",
    path: "/api/runners/runs/:runId/browser/restart",
    headers: authHeadersSchema,
    pathParams: runnerBrowserRunParamsSchema,
    body: runnerBrowserRequestSchema.extend({ instanceId: uuid() }),
    responses: {
      200: object({ ok: literal(true) }).strict(),
      ...browserErrorResponses,
    },
    summary:
      "Stop the exact Browser instance for the current Run's official Runner",
  },
});
