import { literal, number, object, string, type infer as zInfer } from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";
import { runnerGroupSchema } from "./runner-primitives";
import {
  artifactChangedPayloadSchema,
  browserSessionChangedPayloadSchema,
  sessionOutputDeltaSchema,
  walletChangedPayloadSchema,
  connectorChangedPayloadSchema,
  userPreferenceChangedPayloadSchema,
} from "../validators/realtime";
export {
  sessionOutputChannelName,
  artifactChangedPayloadSchema,
  artifactChangedTopic,
  browserSessionChangedPayloadSchema,
  sessionOutputDeltaSchema,
  walletChangedPayloadSchema,
  connectorChangedPayloadSchema,
  userPreferenceChangedPayloadSchema,
  type UserPreferenceKind,
  userPreferenceKinds,
  foregroundChannelName,
  mailDraftChangedEvent,
} from "../validators/realtime";

const c = initContract();

export type SessionOutputDelta = zInfer<typeof sessionOutputDeltaSchema>;

export const computerUseCommandsChangedEvent = "commandsChanged";
export const computerUseAccessChangedEvent = "accessChanged";
export const computerUseAccessRevokedEvent = "accessRevoked";
export const computerUseCommandResultChangedEvent = "resultChanged";
export const computerUseWorkspacesChangedEvent = "workspacesChanged";
export const computerUsePipeWakeEvent = "pipeWake";
export {
  workspacesChangedEvent,
  workspaceSkillsChangedEvent,
} from "../validators/workspaces";

/** One command's result; unrelated user and host events are outside this scope. */
export function computerUseCommandResultChannelName(
  userId: string,
  orgId: string,
  commandId: string,
): string {
  return `computer-use-result:${userId}:${orgId}:${commandId}`;
}

export function computerUseHostChannelScope(
  userId: string,
  orgId: string,
): string {
  return `computer-use-host:${userId}:${orgId}`;
}

export function computerUseHostChannelName(
  userId: string,
  orgId: string,
  hostId: string,
  connectionGeneration: number,
): string {
  return `${computerUseHostChannelScope(userId, orgId)}:${hostId}:${connectionGeneration}`;
}

export const computerUseCommandNotificationsSchema = object({
  channelName: string().min(1),
  eventName: literal(computerUseCommandsChangedEvent),
});

export type ConnectorChangedPayload = zInfer<
  typeof connectorChangedPayloadSchema
>;

export type WalletChangedPayload = zInfer<typeof walletChangedPayloadSchema>;

export type ArtifactChangedPayload = zInfer<
  typeof artifactChangedPayloadSchema
>;

export type BrowserSessionChangedPayload = zInfer<
  typeof browserSessionChangedPayloadSchema
>;

export type UserPreferenceChangedPayload = zInfer<
  typeof userPreferenceChangedPayloadSchema
>;

/**
 * Ably token request schema (matches Ably SDK's TokenRequest type)
 */
export const ablyTokenRequestSchema = object({
  keyName: string(),
  ttl: number().optional(),
  timestamp: number(),
  capability: string(),
  clientId: string().optional(),
  nonce: string(),
  mac: string(),
});

/**
 * Signed Ably JWT envelope returned by GET /api/realtime/token.
 */
const ablyJwtTokenSchema = object({
  token: string().min(1),
});

export const realtimeSubscriptionSchema = object({
  channelName: string(),
  eventName: string(),
  tokenRequest: ablyTokenRequestSchema,
});

export type RealtimeSubscription = zInfer<typeof realtimeSubscriptionSchema>;

/**
 * Runner realtime token contract for /api/runners/realtime/token
 */
export const runnerRealtimeTokenContract = c.router({
  /**
   * POST /api/runners/realtime/token
   * Get an Ably token to subscribe to a runner group's control channel
   */
  create: {
    method: "POST",
    path: "/api/runners/realtime/token",
    headers: authHeadersSchema,
    body: object({
      group: runnerGroupSchema,
    }),
    responses: {
      200: ablyTokenRequestSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get Ably token for runner group control notifications",
  },
});

export type RunnerRealtimeTokenContract = typeof runnerRealtimeTokenContract;

/**
 * Platform realtime token contract for /api/realtime/token
 * Used by the frontend to get an Ably token for subscribing to user- and active-org-scoped push signals.
 */
export const platformRealtimeTokenContract = c.router({
  /**
   * GET /api/realtime/token
   * Get a signed Ably JWT for the authenticated user and active organization
   */
  get: {
    method: "GET",
    path: "/api/realtime/token",
    headers: authHeadersSchema,
    responses: {
      200: ablyJwtTokenSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get Ably JWT for platform push notifications",
  },

  /**
   * POST /api/realtime/token
   * Get an Ably token for the authenticated user and active organization
   *
   * @deprecated Use `GET /api/realtime/token` (`platformRealtimeTokenContract.get`)
   * for locally signed Ably JWTs. Retained for installed legacy iOS, Android, and
   * Desktop builds and for OAuth MCP `get_chat_realtime_token`; remove once client
   * compatibility floors exclude legacy callers and MCP no longer depends on this
   * TokenRequest endpoint.
   */
  create: {
    method: "POST",
    path: "/api/realtime/token",
    headers: authHeadersSchema,
    body: object({}),
    responses: {
      // The client SDK exchanges this signed, single-use request with Ably.
      200: ablyTokenRequestSchema,
      401: apiErrorSchema,
      500: apiErrorSchema,
    },
    summary: "Get Ably token for platform push notifications",
  },
});

export type PlatformRealtimeTokenContract =
  typeof platformRealtimeTokenContract;
