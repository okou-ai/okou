import {
  discriminatedUnion,
  iso,
  literal,
  never as zNever,
  number,
  object,
  string,
  url,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

export { BROWSER_IDLE_LEASE_MINUTES } from "../validators/browser";

const c = initContract();

// Transient viewer measurements; the API and viewer apply the same raster budget.
const browserInitialDisplaySchema = object({
  width: number().positive().max(65_536),
  height: number().positive().max(65_536),
  dpr: number().positive().max(32),
});
export const browserStatusSchema = zEnum(["active", "suspended"]);

export const browserSuspensionReasonSchema = literal("idle");

export const browserWindowContextSchema = object({
  instanceId: uuid(),
  primaryWindowId: number().int().nonnegative().safe(),
}).strict();

export type BrowserWindowContext = zInfer<typeof browserWindowContextSchema>;

const browserSessionBaseSchema = object({
  threadId: uuid(),
  name: string().min(1).max(64),
  status: browserStatusSchema,
  viewerUrl: url(),
  liveUrl: url().nullable(),
  screenshotUrl: url().nullable(),
  timeoutMinutes: number().int().positive(),
  // When Okou reclaims the live provider instance unless somebody leases it
  // again. Null once no provider instance is running.
  idleExpiresAt: iso.datetime().nullable(),
  suspendedAt: iso.datetime().nullable(),
  suspensionReason: browserSuspensionReasonSchema.nullable(),
  createdAt: iso.datetime(),
  updatedAt: iso.datetime(),
}).strict();

export const browserActiveSessionSchema = browserSessionBaseSchema.extend({
  status: literal("active"),
  window: browserWindowContextSchema,
});

export const browserSessionSchema = discriminatedUnion("status", [
  browserActiveSessionSchema,
  browserSessionBaseSchema.extend({
    status: literal("suspended"),
    window: zNever().optional(),
  }),
]);

export type BrowserStatus = zInfer<typeof browserStatusSchema>;
export type BrowserSuspensionReason = zInfer<
  typeof browserSuspensionReasonSchema
>;
export type BrowserSession = zInfer<typeof browserSessionSchema>;

const browserThreadParamsSchema = object({
  threadId: uuid(),
});

const browserResponseSchema = object({
  browser: browserSessionSchema,
});

const browserResizeRequestSchema = object({
  aspectRatio: number().positive().finite(),
});

export const browserExtensionSchema = object({
  id: uuid(),
  runtimeId: string().regex(/^[a-p]{32}$/u),
  version: string().min(1),
});

export type BrowserExtension = zInfer<typeof browserExtensionSchema>;

const browserViewerConnectionSchema = browserResponseSchema.extend({
  browser: browserActiveSessionSchema,
  cdpUrl: url({ protocol: /^wss$/u }),
  extension: browserExtensionSchema,
});

export type BrowserViewerConnection = zInfer<
  typeof browserViewerConnectionSchema
>;

const browserViewerAcquisitionSchema = browserResponseSchema.extend({
  // Present only for signed-in callers explicitly acquiring the shared viewer.
  viewer: browserViewerConnectionSchema.nullable().optional(),
});

export type BrowserViewerAcquisition = zInfer<
  typeof browserViewerAcquisitionSchema
>;

const browserViewerQuerySchema = object({
  viewer: literal("native").optional(),
}).optional();

const emptyBodySchema = object({});
const commonErrorResponses = {
  400: apiErrorSchema,
  401: apiErrorSchema,
  403: apiErrorSchema,
  404: apiErrorSchema,
  409: apiErrorSchema,
  502: apiErrorSchema,
  503: apiErrorSchema,
} as const;

export const browserContract = c.router({
  lease: {
    method: "POST",
    path: "/api/browsers/lease",
    headers: authHeadersSchema,
    body: emptyBodySchema,
    responses: {
      200: browserResponseSchema,
      ...commonErrorResponses,
    },
    summary: "Extend the idle lease of the current chat thread's live browser",
  },
  leaseByThread: {
    method: "POST",
    path: "/api/chat-threads/:threadId/browser/lease",
    headers: authHeadersSchema,
    pathParams: browserThreadParamsSchema,
    body: emptyBodySchema,
    responses: {
      200: browserResponseSchema,
      ...commonErrorResponses,
    },
    summary: "Extend the idle lease of a live browser from its viewer",
  },
  open: {
    method: "POST",
    path: "/api/chat-threads/:threadId/browser/open",
    headers: authHeadersSchema,
    pathParams: browserThreadParamsSchema,
    query: browserViewerQuerySchema,
    body: object({
      initialDisplay: browserInitialDisplaySchema.optional(),
      // Correlates a native viewer's open response with its realtime echo.
      operationId: uuid().optional(),
    }),
    responses: {
      200: browserViewerAcquisitionSchema,
      ...commonErrorResponses,
    },
    summary: "Open a chat thread's managed browser",
  },
  takeOver: {
    method: "POST",
    path: "/api/chat-threads/:threadId/browser/take-over",
    headers: authHeadersSchema,
    pathParams: browserThreadParamsSchema,
    body: emptyBodySchema,
    responses: {
      200: emptyBodySchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary: "Ask the current Run to leave the browser to the member",
  },
  close: {
    method: "POST",
    path: "/api/chat-threads/:threadId/browser/close",
    headers: authHeadersSchema,
    pathParams: browserThreadParamsSchema,
    body: emptyBodySchema,
    responses: {
      200: emptyBodySchema,
      ...commonErrorResponses,
    },
    summary: "Record that the managed browser sidebar was closed",
  },
  resizeByThread: {
    method: "POST",
    path: "/api/chat-threads/:threadId/browser/resize",
    headers: authHeadersSchema,
    pathParams: browserThreadParamsSchema,
    body: browserResizeRequestSchema,
    responses: {
      200: browserResponseSchema,
      ...commonErrorResponses,
    },
    summary: "Resize a live browser to match a viewer aspect ratio",
  },
  current: {
    method: "GET",
    path: "/api/browsers/current",
    headers: authHeadersSchema,
    responses: {
      200: browserResponseSchema,
      ...commonErrorResponses,
    },
    summary: "Get the current chat thread's managed browser",
  },
  get: {
    method: "GET",
    path: "/api/chat-threads/:threadId/browser",
    headers: authHeadersSchema,
    pathParams: browserThreadParamsSchema,
    query: browserViewerQuerySchema,
    responses: {
      200: browserViewerAcquisitionSchema,
      ...commonErrorResponses,
    } as const,
    summary: "Get a chat thread's managed browser",
  },
});

export type BrowserContract = typeof browserContract;
