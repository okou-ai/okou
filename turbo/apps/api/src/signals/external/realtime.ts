import { memberChannelName } from "@okouai/api-contracts/validators/realtime";
import {
  NODE_RENDEZVOUS_CAPABILITY,
  NODE_V3_PRESENCE,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { nodeRequest } from "../services/pipe-grant";
import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/contracts/get-started";
import { HTTPException } from "hono/http-exception";
import Ably, { type CapabilityOp } from "ably";
import { SignJWT } from "jose";
import type { RunnerBrowserInvalidate } from "@okouai/api-contracts/contracts/runner-browser";
import {
  foregroundChannelName,
  mailDraftChangedEvent,
  sessionOutputChannelName,
  computerUseHostChannelScope,
  computerUseHostChannelName,
  computerUseAccessChangedEvent,
  computerUseUpdateRequestedEvent,
  computerUseAccessRevokedEvent,
  computerUsePipeWakeEvent,
  computerUseWorkspacesChangedEvent,
  workspacesChangedEvent,
  type BrowserSessionChangedPayload,
  type SessionOutputDelta,
  type UserPreferenceChangedPayload,
} from "@okouai/api-contracts/contracts/realtime";
import type { RunnerCancellationMode } from "@okouai/api-contracts/contracts/runners";
import type { BuiltInGenerationRealtimeSubscription } from "@okouai/api-contracts/contracts/built-in-generation";

import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { logger } from "../../lib/log";
import { singleton } from "../../lib/singleton";
import { waitUntil } from "../context/wait-until";
import {
  awaitWithSignal,
  bestEffort,
  settle,
  settleIncludingAbort,
  tapError,
} from "../utils";

const L = logger("Realtime");

const ablyClient = singleton((): Ably.Rest => {
  const client = new Ably.Rest({ key: env("ABLY_API_KEY"), queryTime: true });
  L.debug("Ably client initialised");
  return client;
});

export async function isUserInForeground(
  userId: string,
  orgId: string,
  signal: AbortSignal,
): Promise<boolean> {
  signal.throwIfAborted();
  const channel = ablyClient().channels.get(
    foregroundChannelName(userId, orgId),
  );
  const members = await channel.presence.get({ clientId: userId, limit: 1 });
  signal.throwIfAborted();
  return members.items.length > 0;
}

export interface HostAvailability {
  readonly online: boolean;
  readonly ablyLatencyMs?: number;
}

// Ably timestamps member updates. A missed sample must not turn a live host offline.
function readLatency(data: unknown, timestamp: number): number | undefined {
  const age = now() - timestamp;
  if (
    !(age >= 0 && age < 60_000) ||
    !data ||
    typeof data !== "object" ||
    !("ablyLatencyMs" in data)
  ) {
    return undefined;
  }
  const ms = data.ablyLatencyMs;
  return typeof ms === "number" &&
    Number.isInteger(ms) &&
    ms >= 0 &&
    ms < 10_000
    ? ms
    : undefined;
}

interface ComputerUseHostTarget {
  readonly supportedCapabilities?: readonly string[];
  readonly userId: string;
  readonly orgId: string;
  readonly hostId: string;
  readonly connectionGeneration: number;
}

async function queryChannelPresenceWithTimeout(
  channelName: string,
  clientId: string,
  unavailableMessage: string,
  signal: AbortSignal,
  onUnavailable?: () => void,
) {
  signal.throwIfAborted();
  const result = await settleIncludingAbort(
    awaitWithSignal(
      ablyClient()
        .channels.get(channelName)
        .presence.get({ clientId, limit: 1 }),
      AbortSignal.any([signal, AbortSignal.timeout(3000)]),
    ),
  );
  signal.throwIfAborted();
  if (!result.ok) {
    onUnavailable?.();
    throw new HTTPException(503, {
      res: Response.json(
        {
          error: {
            code: "PROVIDER_UNAVAILABLE",
            message: unavailableMessage,
          },
        },
        { status: 503 },
      ),
      cause: result.error,
    });
  }
  return result.value.items;
}

/** Presence is scoped to one registered Desktop connection, never a user-wide socket. */
export async function computerUseHostPresence(
  target: {
    readonly userId: string;
    readonly orgId: string;
    readonly id: string;
    readonly connectionGeneration: number;
  },
  signal: AbortSignal,
): Promise<HostAvailability> {
  const started = performance.now();
  const items = await queryChannelPresenceWithTimeout(
    computerUseHostChannelName(
      target.userId,
      target.orgId,
      target.id,
      target.connectionGeneration,
    ),
    target.userId,
    "Computer-use presence is temporarily unavailable",
    signal,
    () => {
      L.warn("Computer-use presence unavailable", {
        hostId: target.id,
        connectionGeneration: target.connectionGeneration,
        outcome: "unavailable",
        durationMs: performance.now() - started,
      });
    },
  );
  const present = items.length > 0;
  L.debug("Computer-use presence queried", {
    hostId: target.id,
    connectionGeneration: target.connectionGeneration,
    outcome: "ok",
    present,
    durationMs: performance.now() - started,
  });
  const member = items[0];
  const ablyLatencyMs = member && readLatency(member.data, member.timestamp);
  return ablyLatencyMs === undefined
    ? { online: present }
    : { online: present, ablyLatencyMs };
}

function rtcHostPrefix(hostId: string, generation: number) {
  return `rtc-host:${hostId}:${generation}`;
}
function rtcClientPrefix(orgId: string, userId: string, session: string) {
  return `rtc-client:${orgId}:${userId}:${session}`;
}

export async function createComputerUseHostRealtimeToken(
  target: {
    readonly userId: string;
    readonly orgId: string;
    readonly hostId: string;
    readonly connectionGeneration: number;
  },
  signal: AbortSignal,
  presenceOnly = false,
): Promise<Ably.TokenRequest> {
  signal.throwIfAborted();
  const channelName = computerUseHostChannelName(
    target.userId,
    target.orgId,
    target.hostId,
    target.connectionGeneration,
  );
  const token = await ablyClient().auth.createTokenRequest({
    capability: presenceOnly
      ? { [channelName]: ["subscribe", "presence"] }
      : {
          [channelName]: ["subscribe", "presence"],
          [`${rtcHostPrefix(target.hostId, target.connectionGeneration)}:*`]: [
            "subscribe",
            "history",
          ],
        },
    ttl: 60 * 60 * 1000,
    clientId: target.userId,
  });
  signal.throwIfAborted();
  return token;
}

function getUserChannelName(userId: string): string {
  return `user:${userId}`;
}

function getOrgChannelName(orgId: string): string {
  return `org:${orgId}`;
}

function getUserOrgChannelName(userId: string, orgId: string): string {
  return `user-org:${userId}:${orgId}`;
}

function getBuiltInGenerationEventName(generationId: string): string {
  return `built-in-generation:${generationId}`;
}

export interface RealtimeMember {
  readonly orgId: string;
  readonly userId: string;
}

function generationChannelName(owner: RealtimeMember, generationId: string) {
  return `${getUserOrgChannelName(owner.userId, owner.orgId)}:generation:${generationId}`;
}

/** OAuth chat readers cannot subscribe to global user, organization or remote-control signals. */
export async function createOAuthChatRealtimeToken(
  userId: string,
  orgId: string,
  expiresAtMs: number,
  signal: AbortSignal,
): Promise<Ably.TokenRequest | null> {
  signal.throwIfAborted();
  const timestamp = now();
  // Ably can redeem the signed request up to two minutes after its timestamp.
  // TTL starts at redemption, so reserve that entire window before signing.
  const ttl = Math.min(60 * 60 * 1000, expiresAtMs - timestamp - 120_000);
  if (ttl <= 0) {
    return null;
  }
  const token = await ablyClient().auth.createTokenRequest({
    capability: {
      [getUserOrgChannelName(userId, orgId)]: ["subscribe"],
      [sessionOutputChannelName(userId, orgId, "*")]: ["subscribe"],
    },
    timestamp,
    ttl,
    clientId: userId,
  });
  signal.throwIfAborted();
  return now() >= expiresAtMs ? null : token;
}

const PLATFORM_REALTIME_TOKEN_TTL_SECONDS = 60 * 60;
const PLATFORM_REALTIME_TOKEN_TTL_MS =
  PLATFORM_REALTIME_TOKEN_TTL_SECONDS * 1000;

function parseAblyApiKey(apiKey: string): {
  readonly keyName: string;
  readonly keySecret: string;
} {
  const separatorIndex = apiKey.indexOf(":");
  const keyName = separatorIndex === -1 ? "" : apiKey.slice(0, separatorIndex);
  const keySecret =
    separatorIndex === -1 ? "" : apiKey.slice(separatorIndex + 1);
  if (keyName.length === 0 || keySecret.length === 0) {
    throw new Error("Invalid ABLY_API_KEY format");
  }
  return { keyName, keySecret };
}

function platformRealtimeCapability(
  userId: string,
  orgId: string | undefined,
): Record<string, CapabilityOp[]> {
  const capability: Record<string, CapabilityOp[]> = {
    [getUserChannelName(userId)]: ["subscribe"],
  };
  if (orgId !== undefined) {
    capability[foregroundChannelName(userId, orgId)] = ["presence"];
    capability[memberChannelName(userId, orgId)] = ["subscribe"];
    capability[getOrgChannelName(orgId)] = ["subscribe"];
    capability[getUserOrgChannelName(userId, orgId)] = ["subscribe"];
    capability[sessionOutputChannelName(userId, orgId, "*")] = ["subscribe"];
    capability[`${computerUseHostChannelScope(userId, orgId)}:*`] = [
      "subscribe",
    ];
  }
  return capability;
}

export async function createPlatformRealtimeJwt(
  userId: string,
  orgId: string | undefined,
  rtcSession: string | undefined,
  signal: AbortSignal,
): Promise<string> {
  signal.throwIfAborted();
  const { keyName, keySecret } = parseAblyApiKey(env("ABLY_API_KEY"));
  const issuedAt = Math.floor(now() / 1000);
  const capability = platformRealtimeCapability(userId, orgId);
  if (orgId && rtcSession) {
    capability[`${rtcClientPrefix(orgId, userId, rtcSession)}:*`] = [
      "subscribe",
      "history",
    ];
  }
  const token = await new SignJWT({
    "x-ably-capability": JSON.stringify(capability),
    "x-ably-clientId": userId,
  })
    .setProtectedHeader({
      typ: "JWT",
      alg: "HS256",
      kid: keyName,
    })
    .setIssuedAt(issuedAt)
    .setExpirationTime(issuedAt + PLATFORM_REALTIME_TOKEN_TTL_SECONDS)
    .sign(new TextEncoder().encode(keySecret));
  signal.throwIfAborted();
  const scope = `user:${userId}${orgId === undefined ? "" : `/org:${orgId}`}`;
  L.debug(`Generated platform realtime JWT for ${scope}`);
  return token;
}

export async function createPlatformRealtimeToken(
  userId: string,
  orgId: string | undefined,
  signal: AbortSignal,
): Promise<Ably.TokenRequest> {
  signal.throwIfAborted();
  const capability = platformRealtimeCapability(userId, orgId);
  const tokenParams = {
    capability,
    ttl: PLATFORM_REALTIME_TOKEN_TTL_MS,
    clientId: userId,
  };
  const scope = `user:${userId}${orgId === undefined ? "" : `/org:${orgId}`}`;
  const tokenRequest = await ablyClient().auth.createTokenRequest(tokenParams);
  signal.throwIfAborted();
  L.debug(`Generated platform realtime token request for ${scope}`);
  return tokenRequest;
}

function publishChannelEventSafely(
  channelName: string,
  event: string,
  payload: unknown,
  warningMessage: string,
): void {
  waitUntil(
    tapError(
      ablyClient().channels.get(channelName).publish(event, payload),
      (error) => {
        L.warn(warningMessage, { error, channelName });
      },
    ),
  );
}

function publishComputerUseHostEventSafely(
  target: ComputerUseHostTarget,
  event: string,
  payload: unknown,
  warningMessage: string,
): void {
  const v2 = target.supportedCapabilities?.includes(NODE_RENDEZVOUS_CAPABILITY);
  if (target.supportedCapabilities?.includes(NODE_V3_PRESENCE)) {
    // The API serves the actual policy. A narrower revoke also emits accessChanged.
    if (event !== computerUseAccessRevokedEvent || payload === null) {
      publishChannelEventSafely(
        computerUseHostChannelName(
          target.userId,
          target.orgId,
          target.hostId,
          target.connectionGeneration,
        ),
        event === computerUseAccessRevokedEvent
          ? computerUseAccessChangedEvent
          : event,
        null,
        warningMessage,
      );
    }
    if (
      !v2 ||
      event === computerUseAccessChangedEvent ||
      event === computerUseWorkspacesChangedEvent
    ) {
      return;
    }
  }
  if (v2) {
    waitUntil(
      tapError(
        nodeRequest(target, undefined, { name: event, data: payload }),
        () => {
          L.warn(warningMessage, { hostId: target.hostId });
        },
      ),
    );
    return;
  }
  publishChannelEventSafely(
    computerUseHostChannelName(
      target.userId,
      target.orgId,
      target.hostId,
      target.connectionGeneration,
    ),
    event,
    payload,
    warningMessage,
  );
}

// Only the server can publish to the current host generation. Never send
// an executable, URL or installer arguments from the browser.
export async function requestComputerUpdate(
  target: ComputerUseHostTarget,
  signal: AbortSignal,
  v3: boolean,
) {
  const event = computerUseUpdateRequestedEvent;
  if (
    !v3 &&
    target.supportedCapabilities?.includes(NODE_RENDEZVOUS_CAPABILITY)
  ) {
    return nodeRequest(target, signal, { name: event, data: null });
  }
  const channel = computerUseHostChannelName(
    target.userId,
    target.orgId,
    target.hostId,
    target.connectionGeneration,
  );
  await ablyClient().channels.get(channel).publish(event, null);
  return true;
}

/** Notify an online host immediately when its active workspaces change. */
export function publishComputerUseWorkspacesChangedSafely(
  target: ComputerUseHostTarget,
): void {
  publishComputerUseHostEventSafely(
    target,
    computerUseWorkspacesChangedEvent,
    null,
    "Unable to publish computer-use workspaces change",
  );
}

/** Notify an online host immediately when its remote device access changes. */
export function publishComputerUseAccessChangedSafely(
  target: ComputerUseHostTarget,
): void {
  publishComputerUseHostEventSafely(
    target,
    computerUseAccessChangedEvent,
    null,
    "Unable to publish computer-use access change",
  );
}

/** Notify an online host immediately when its access or credential is revoked. */
export function publishComputerUseAccessRevokedSafely(
  target: ComputerUseHostTarget & {
    readonly agentsOnly?: boolean;
    readonly service?: "control" | "network";
  },
): void {
  publishComputerUseHostEventSafely(
    target,
    computerUseAccessRevokedEvent,
    target.agentsOnly ? (target.service ?? "agents") : null,
    "Unable to publish computer-use access revocation",
  );
}

// Each peer can publish only to the other peer's realtime channel.
// No access to wake channels, other grants, or subsequent connections.
export async function createNodeWebRtcTokens(
  pipeId: string,
  exp: number,
  realtime: {
    hostId: string;
    generation: number;
    orgId: string;
    userId: string;
    session: string;
  },
) {
  const { keyName, keySecret } = parseAblyApiKey(env("ABLY_API_KEY"));
  const issuedAt = Math.floor(now() / 1000);
  const key = new TextEncoder().encode(keySecret);
  const sign = (publish: string) => {
    return new SignJWT({
      "x-ably-capability": JSON.stringify({
        [publish]: ["publish"],
      }),
    })
      .setProtectedHeader({ typ: "JWT", alg: "HS256", kid: keyName })
      .setIssuedAt(issuedAt)
      .setExpirationTime(Math.min(exp, issuedAt + 30))
      .sign(key);
  };
  const offer = `${rtcHostPrefix(realtime.hostId, realtime.generation)}:${pipeId}`;
  const answer = `${rtcClientPrefix(realtime.orgId, realtime.userId, realtime.session)}:${pipeId}`;
  const [client, host] = await Promise.all([sign(offer), sign(answer)]);
  return { client, host, rtcChannels: { offer, answer } };
}

export interface ComputerUsePipeWakePayload {
  readonly webRtcToken?: string;
  readonly rtcChannels?: { offer: string; answer: string };
  readonly pipeId: string;
  readonly sub: string;
  readonly port: number;
  readonly exp: number;
  readonly hostSig: string;
  readonly mode: "tunnel";
  /** Delivered only to this generation of the host, never to pipe-worker. */
  readonly desktop?: { readonly ticketId: string; readonly pairingKey: string };
  readonly relayUrl: string;
}

/**
 * Push a stateless direct-pipe wake event to one registered host channel.
 * Retries once on transient publish failure and never logs `hostSig`.
 */
export async function publishComputerUsePipeWake(
  target: ComputerUseHostTarget,
  payload: ComputerUsePipeWakePayload,
): Promise<boolean> {
  const channelName = computerUseHostChannelName(
    target.userId,
    target.orgId,
    target.hostId,
    target.connectionGeneration,
  );
  let lastError: unknown;
  for (let attempt = 0; attempt < 2; attempt++) {
    const result = await settle(
      ablyClient()
        .channels.get(channelName)
        .publish(computerUsePipeWakeEvent, payload),
    );
    if (result.ok) {
      return true;
    }
    lastError = result.error;
  }
  L.warn("Unable to publish computer-use direct pipe wakeup", {
    hostId: target.hostId,
    channelName,
    mode: payload.mode,
    error: lastError,
  });
  return false;
}

export async function createBuiltInGenerationRealtimeSubscription(
  owner: RealtimeMember,
  generationId: string,
): Promise<BuiltInGenerationRealtimeSubscription> {
  const channelName = generationChannelName(owner, generationId);
  return {
    channelName,
    eventName: getBuiltInGenerationEventName(generationId),
    tokenRequest: await ablyClient().auth.createTokenRequest({
      capability: { [channelName]: ["subscribe"] },
      ttl: 60 * 60 * 1000,
      clientId: owner.userId,
    }),
  };
}

export function publishGenerationChanged(
  owner: RealtimeMember,
  generationId: string,
  payload: unknown,
) {
  return scheduleSignal(
    generationChannelName(owner, generationId),
    getBuiltInGenerationEventName(generationId),
    payload,
  );
}

export async function createRunnerGroupRealtimeToken(
  group: string,
): Promise<Ably.TokenRequest> {
  const tokenRequest = await ablyClient().auth.createTokenRequest({
    capability: {
      [`runner-group:${group}`]: ["subscribe"],
    },
    ttl: 60 * 60 * 1000,
  });
  L.debug(`Generated runner group realtime token for ${group}`);
  return tokenRequest;
}

async function publishSignalNow(
  channelName: string,
  topic: string,
  payload: unknown,
) {
  await ablyClient().channels.get(channelName).publish(topic, payload);
  L.debug(`Published "${topic}" to ${channelName}`);
}

// Only register background work here. Provider latency must not delay the mutation.
function scheduleSignal(
  channelName: string,
  topic: string,
  payload: unknown,
): Promise<void> {
  waitUntil(bestEffort(publishSignalNow(channelName, topic, payload)));
  return Promise.resolve();
}

export function publishMemberSignal(
  target: RealtimeMember,
  topic: string,
  payload: unknown = null,
) {
  return scheduleSignal(
    memberChannelName(target.userId, target.orgId),
    topic,
    payload,
  );
}

export async function publishMembersSignal(
  orgId: string,
  userIds: readonly string[],
  topic: string,
  payload: unknown = null,
) {
  for (const userId of new Set(userIds)) {
    await publishMemberSignal({ orgId, userId }, topic, payload);
  }
}

export async function publishSessionOutputDelta(
  target: { readonly userId: string; readonly orgId: string },
  delta: SessionOutputDelta,
): Promise<void> {
  const channelName = sessionOutputChannelName(
    target.userId,
    target.orgId,
    delta.runId,
  );
  await ablyClient().channels.get(channelName).publish(delta.runId, delta);
}

export function publishChatDatabaseSignal(
  target: { readonly userId: string; readonly orgId: string },
  topic: string,
  payload: unknown = null,
): Promise<void> {
  return scheduleSignal(
    getUserOrgChannelName(target.userId, target.orgId),
    topic,
    payload,
  );
}

export function publishMailDraftChangedSafely(
  target: { readonly userId: string; readonly orgId: string },
  mailDraftId: string,
): Promise<void> {
  return publishChatDatabaseSignal(target, mailDraftChangedEvent(mailDraftId));
}

export function publishAgentSuggestionsChangedSafely(target: {
  readonly userId: string;
  readonly orgId: string;
}): Promise<void> {
  return publishChatDatabaseSignal(target, "agentSuggestionsChanged");
}

export function publishRemoteDevicesChangedSafely(target: {
  readonly userId: string;
  readonly orgId: string;
}): Promise<void> {
  return publishChatDatabaseSignal(target, "remoteDevicesChanged");
}

export function publishWorkspacesChangedSafely(target: {
  readonly userId: string;
  readonly orgId: string;
}): Promise<void> {
  return publishChatDatabaseSignal(target, workspacesChangedEvent);
}

/** Personal Get Started eligibility spans all of a user's workspaces. */
export function publishPersonalRewardsChanged(userId: string) {
  return scheduleSignal(
    getUserChannelName(userId),
    GET_STARTED_REWARDS_CHANGED_EVENT,
    null,
  );
}

export async function publishUserPreferenceChangedSafely(
  target: RealtimeMember,
  kinds: UserPreferenceChangedPayload["kinds"],
): Promise<void> {
  await publishMemberSignal(target, "userPreferenceChanged", {
    kinds,
  } satisfies UserPreferenceChangedPayload);
}

/** Account notices contain no account identity or credentials. */
export function publishPersonalModelProvidersChangedSafely(
  target: RealtimeMember,
): Promise<void> {
  return publishMemberSignal(target, "runModelsChanged");
}

/** The onboarding ready step re-reads its recommendation job on this notice. */
export function publishOnboardingRecommendationChangedSafely(
  target: RealtimeMember,
): Promise<void> {
  return publishMemberSignal(target, "onboardingRecommendationChanged");
}

function publishOrgSignalSafely(orgId: string, topic: string): Promise<void> {
  waitUntil(bestEffort(publishOrgSignal(orgId, topic)));
  return Promise.resolve();
}

export function publishComputerAccessLimitChangedSafely(
  orgId: string,
): Promise<void> {
  return publishOrgSignalSafely(orgId, "computerAccessLimitChanged");
}

/** Invalidate the aggregate Run capacity view after a committed state change. */
export function publishRunQueueChangedForOrgSafely(
  orgId: string,
): Promise<void> {
  return publishOrgSignalSafely(orgId, "runQueueChanged");
}

/**
 * Fire the per-user-org "thread list shape changed" signal. The App consumes
 * this topic to catch up its local thread-event view and reload derived thread
 * state. The payload is intentionally empty because the server is authoritative.
 */
export function publishThreadListChanged(target: {
  readonly userId: string;
  readonly orgId: string;
}): Promise<void> {
  return publishChatDatabaseSignal(target, "threadListChanged");
}

/**
 * Fire the per-user-org signal that an input of `GET /api/indicators` changed:
 * a Run became pending, a Run terminal marker committed, or a thread was muted,
 * unmuted, hidden or deleted. Read-cursor changes use
 * `chatThreadReadCursorUpdated`.
 * The App refreshes indicators only on these two topics, so Run output
 * does not refetch them. Publish only after the change commits; the payload is
 * empty because the server is authoritative.
 */
export function publishChatIndicatorsChangedSafely(target: {
  readonly userId: string;
  readonly orgId: string;
}): Promise<void> {
  return publishChatDatabaseSignal(target, "chatIndicatorsChanged");
}

interface ChatThreadReadCursorUpdatedPayload {
  readonly threadId: string;
  readonly lastReadAt: string | null;
}

/**
 * Notify every tab for one user-org that authoritative chat read state changed.
 * Tabs consume the payload to refresh their indicator snapshots and clear
 * matching optimistic read marks.
 */
export function publishChatThreadReadCursorUpdatedSafely(
  target: { readonly userId: string; readonly orgId: string },
  payload: ChatThreadReadCursorUpdatedPayload,
): Promise<void> {
  return publishChatDatabaseSignal(
    target,
    "chatThreadReadCursorUpdated",
    payload,
  );
}

/**
 * Notify the owner that a runner published a reusable presentation template.
 * The catalog is server-owned, so every open client re-fetches it instead of
 * trying to reconstruct the new entry from the notification payload.
 */
export function publishPresentationTemplatesChangedForMemberSafely(
  target: RealtimeMember,
): Promise<void> {
  return publishMemberSignal(target, "presentationTemplatesChanged");
}

export function publishPresentationTemplatesChangedForOrgSafely(
  orgId: string,
): Promise<void> {
  return publishOrgSignalSafely(orgId, "presentationTemplatesChanged");
}

/** Re-read authorization card eligibility after a committed thread/run change. */
export function publishDesktopShellAuthorizationChangedSafely(
  target: RealtimeMember,
): Promise<void> {
  return publishMemberSignal(target, "desktopShellAuthorizationChanged");
}

/**
 * Notify an open chat thread that server-owned detail fields changed without a
 * request from that client. The client re-fetches the authoritative detail.
 */
export function publishChatThreadDetailChangedSafely(
  target: RealtimeMember,
  threadId: string,
): Promise<void> {
  return publishMemberSignal(target, `chatThreadDetailChanged:${threadId}`);
}

/**
 * Notify the user's chat threads that their connector permission grants
 * changed (allowed or denied from any client: chat permission card,
 * permission-allow page, or settings dialog). Chat threads subscribe to this
 * topic and invalidate all rendered permission cards at once — grants are few
 * and re-fetching them is cheap, so a single member-level signal beats
 * per-permission topics. Payload is intentionally empty.
 *
 * Best-effort: a failed publish must not fail the grant mutation that
 * triggers it.
 */
export function publishConnectorPermissionUpdatedSafely(
  target: RealtimeMember,
): Promise<void> {
  return publishMemberSignal(target, "connectorPermissionUpdated");
}

/**
 * Notify the user's open surfaces that a member-wide connector account access
 * policy changed (approved or updated in any client). Payload is intentionally
 * empty so subscribers reload their authoritative policies.
 */
export function publishConnectorAccountAccessChangedSafely(
  target: RealtimeMember,
): Promise<void> {
  return publishMemberSignal(target, "connectorAccountAccessChanged");
}

/**
 * Notify a chat thread that a Browser user-action request changed. The card
 * re-fetches the persisted request state after this best-effort signal.
 */
export function publishBrowserUserActionChangedSafely(
  target: RealtimeMember,
  threadId: string,
): Promise<void> {
  return publishMemberSignal(target, `browserUserActionChanged:${threadId}`);
}

/**
 * Notify the user's open chat surfaces that one managed browser changed
 * lifecycle state. The thread-scoped payload lets each card registry reload
 * only the matching shared signals.
 *
 * Best-effort: a failed publish must not fail browser resume or reclamation.
 */
export function publishBrowserSessionChangedSafely(
  target: RealtimeMember,
  browser: {
    readonly threadId: string;
    readonly operationId?: string;
  },
): Promise<void> {
  const payload: BrowserSessionChangedPayload = browser;
  return publishMemberSignal(target, "browserSessionChanged", payload);
}

/** Bound the provider operation itself; the durable job owns retries and cancellation. */
const rewardProjectionClient = singleton(() => {
  return new Ably.Rest({
    key: env("ABLY_API_KEY"),
    queryTime: false,
    httpRequestTimeout: 5000,
    httpMaxRetryCount: 0,
  });
});

/** Await provider acceptance so the durable projection job owns retry, not waitUntil. */
export async function publishGetStartedProgressChanged(
  target: {
    readonly beneficiaryUserId: string | null;
    readonly orgId: string;
    readonly rewardTarget: "user" | "org";
  },
  signal: AbortSignal,
): Promise<void> {
  signal.throwIfAborted();
  const client = rewardProjectionClient();
  if (target.rewardTarget === "user") {
    if (!target.beneficiaryUserId) {
      throw new Error("Personal reward refresh has no beneficiary");
    }
    await client.channels
      .get(getUserChannelName(target.beneficiaryUserId))
      .publish(GET_STARTED_REWARDS_CHANGED_EVENT, null);
  } else {
    const published = await Promise.allSettled([
      client.channels
        .get(getOrgChannelName(target.orgId))
        .publish(GET_STARTED_REWARDS_CHANGED_EVENT, null),
      client.channels
        .get(getOrgChannelName(target.orgId))
        .publish("slack:changed", null),
    ]);
    for (const result of published) {
      if (result.status === "rejected") {
        throw result.reason;
      }
    }
  }
  signal.throwIfAborted();
}

/** Publish an org-scoped signal for events shared by organization members. */
export async function publishOrgSignal(
  orgId: string,
  topic: string,
): Promise<void> {
  const client = ablyClient();
  const channel = client.channels.get(getOrgChannelName(orgId));
  await channel.publish(topic, null);
  L.debug(`Published "${topic}" to org:${orgId}`);
}

/**
 * Notify a runner-group channel that a run should halt. The runner subscribes
 * to its group's channel and applies the requested cancellation mode.
 */
export async function publishCancelToRunnerGroup(
  group: string,
  runId: string,
  mode: RunnerCancellationMode,
): Promise<void> {
  const client = ablyClient();
  const channel = client.channels.get(`runner-group:${group}`);
  await channel.publish("cancel", { runId, mode });
  L.debug(`Published ${mode} cancel ${runId} to runner-group:${group}`);
}

export async function publishConnectorRuntimeSyncBatch(
  group: string,
  messages: Ably.Message[],
): Promise<void> {
  const channel = `runner-group:${group}`;
  const batch = await ablyClient().batchPublish({
    channels: [channel],
    messages,
  });
  const [result] = batch.results;
  if (result && "error" in result) {
    throw result.error;
  }
  if (
    batch.successCount !== 1 ||
    batch.failureCount !== 0 ||
    batch.results.length !== 1 ||
    result?.channel !== channel
  ) {
    throw new Error(
      "Ably did not acknowledge the connector runtime sync batch",
    );
  }
}

export async function publishBrowserInvalidationToRunnerGroup(
  group: string,
  notification: RunnerBrowserInvalidate,
): Promise<void> {
  const channel = ablyClient().channels.get(`runner-group:${group}`);
  await channel.publish("browser-authority-invalidated", notification);
}

export async function publishActiveInputToRunnerGroup(
  group: string,
  runId: string,
): Promise<void> {
  const channel = ablyClient().channels.get(`runner-group:${group}`);
  await channel.publish("active-input", { runId });
  L.debug(`Published active input ${runId} to runner-group:${group}`);
}

/** Invalidate the task read model after Stripe commits an offer, withdrawal or payment. */
export async function notifyInvoiceRewardChanged(
  orgId: string,
  userId: string | null,
): Promise<void> {
  if (userId) {
    await publishPersonalRewardsChanged(userId);
  } else {
    await publishOrgSignal(orgId, GET_STARTED_REWARDS_CHANGED_EVENT);
  }
}
