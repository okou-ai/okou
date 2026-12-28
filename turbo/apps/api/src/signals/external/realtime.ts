import {
  serviceStatusChannel,
  serviceStatusChangedTopic,
} from "@okouai/api-contracts/validators/service-status";
import { memberChannelName } from "@okouai/api-contracts/validators/realtime";

import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/contracts/get-started";
import { command, computed } from "ccstate";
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
  computerUseWorkspacesChangedEvent,
  workspacesChangedEvent,
  type BrowserSessionChangedPayload,
  type UserPreferenceChangedPayload,
} from "@okouai/api-contracts/contracts/realtime";
import type { RunnerCancellationMode } from "@okouai/api-contracts/contracts/runners";
import type { BuiltInGenerationRealtimeSubscription } from "@okouai/api-contracts/contracts/built-in-generation";

import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { logger } from "../../lib/log";
import { requestIO } from "../context/request-io";
import { awaitWithSignal, settleIncludingAbort, tapError } from "../utils";

const L = logger("Realtime");

// The SDK client keeps every channel it has touched, and channel names carry
// user, organization and Run ids. Scope it to the request store, never a module.
const ablyClient$ = computed((): Ably.Rest => {
  return new Ably.Rest({ key: env("ABLY_API_KEY") });
});

/** Bound the provider call while the request waits for the progress refresh. */
const rewardProjectionClient$ = computed((): Ably.Rest => {
  return new Ably.Rest({
    key: env("ABLY_API_KEY"),
    queryTime: false,
    httpRequestTimeout: 5000,
    httpMaxRetryCount: 0,
  });
});

// Disposable invalidations have a single bounded attempt. Interactive
// presence reads and durable progress delivery keep their own budgets.
const invalidationClient$ = computed(() => {
  return new Ably.Rest({
    key: env("ABLY_API_KEY"),
    queryTime: false,
    httpRequestTimeout: 1500,
    httpMaxRetryCount: 0,
  });
});

const publishSignalNow$ = command(
  async ({ get }, channelName: string, topic: string, payload: unknown) => {
    await get(invalidationClient$)
      .channels.get(channelName)
      .publish(topic, payload);
    L.debug(`Published "${topic}" to ${channelName}`);
  },
);

// Delivery is acknowledged in the snapshot only after Ably accepts the event.
export const publishServiceStatusChanged$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    await set(
      publishSignalNow$,
      serviceStatusChannel,
      serviceStatusChangedTopic,
      null,
    );
    signal.throwIfAborted();
  },
);

export const isUserInForeground$ = command(
  async (
    { get },
    userId: string,
    orgId: string,
    signal: AbortSignal,
  ): Promise<boolean> => {
    signal.throwIfAborted();
    const channel = get(ablyClient$).channels.get(
      foregroundChannelName(userId, orgId),
    );
    const members = await awaitWithSignal(
      channel.presence.get({ clientId: userId, limit: 1 }),
      signal,
    );
    signal.throwIfAborted();
    return members.items.length > 0;
  },
);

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
  channel: Ably.Channel,
  clientId: string,
  unavailableMessage: string,
  signal: AbortSignal,
  onUnavailable?: () => void,
) {
  signal.throwIfAborted();
  const result = await settleIncludingAbort(
    awaitWithSignal(
      channel.presence.get({ clientId, limit: 1 }),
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
export const computerUseHostPresence$ = command(
  async (
    { get },
    target: {
      readonly userId: string;
      readonly orgId: string;
      readonly id: string;
      readonly connectionGeneration: number;
    },
    signal: AbortSignal,
  ): Promise<HostAvailability> => {
    const started = performance.now();
    const items = await queryChannelPresenceWithTimeout(
      get(ablyClient$).channels.get(
        computerUseHostChannelName(
          target.userId,
          target.orgId,
          target.id,
          target.connectionGeneration,
        ),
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
  },
);

export const createComputerUseHostRealtimeToken$ = command(
  (
    { set },
    target: {
      readonly userId: string;
      readonly orgId: string;
      readonly hostId: string;
      readonly connectionGeneration: number;
    },
    signal: AbortSignal,
  ): Promise<Ably.TokenRequest> => {
    const channelName = computerUseHostChannelName(
      target.userId,
      target.orgId,
      target.hostId,
      target.connectionGeneration,
    );
    return set(createNodePresenceToken$, channelName, target.userId, signal);
  },
);

export const threadNodePresenceEpoch$ = command(
  async ({ get }, channelName: string, userId: string, signal: AbortSignal) => {
    const items = await queryChannelPresenceWithTimeout(
      get(ablyClient$).channels.get(channelName),
      userId,
      "Node presence is temporarily unavailable",
      signal,
    );
    const data: unknown = items[0]?.data;
    if (!data || typeof data !== "object") {
      return null;
    }
    return "epoch" in data &&
      typeof data.epoch === "string" &&
      /^[0-9a-f]{32}$/.test(data.epoch)
      ? data.epoch
      : null;
  },
);

// Use a single bounded publish and wait for Ably to accept it before issuing a ticket.
export const requestThreadNodeRelay$ = command(
  ({ set }, channelName: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    return awaitWithSignal(
      set(publishSignalNow$, channelName, "relayRequested", null),
      signal,
    );
  },
);

export const createNodePresenceToken$ = command(
  async ({ get }, channelName: string, userId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const token = await get(ablyClient$).auth.createTokenRequest({
      capability: { [channelName]: ["subscribe", "presence"] },
      timestamp: now(),
      ttl: 60 * 60 * 1000,
      clientId: userId,
    });
    signal.throwIfAborted();
    return token;
  },
);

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
export const createOAuthChatRealtimeToken$ = command(
  async (
    { get },
    userId: string,
    orgId: string,
    expiresAtMs: number,
    signal: AbortSignal,
  ): Promise<Ably.TokenRequest | null> => {
    signal.throwIfAborted();
    const timestamp = now();
    // Ably can redeem the signed request up to two minutes after its timestamp.
    // TTL starts at redemption, so reserve that entire window before signing.
    const ttl = Math.min(60 * 60 * 1000, expiresAtMs - timestamp - 120_000);
    if (ttl <= 0) {
      return null;
    }
    const token = await get(ablyClient$).auth.createTokenRequest({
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
  },
);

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

export async function createSessionOutputPublisher(
  userId: string,
  orgId: string,
  runId: string,
  threadId: string,
) {
  const channel = sessionOutputChannelName(userId, orgId, runId);
  // Match the Run control lifetime. A preview failure must not block dispatch.
  const signed = await settleIncludingAbort(() => {
    return signRealtimeJwt({ [channel]: ["publish"] }, 3 * 60 * 60);
  });
  if (!signed.ok) {
    L.warn(`Failed to sign session output publisher for Run ${runId}`);
    return undefined;
  }
  return { channel, threadId, token: signed.value };
}

function signRealtimeJwt(
  capability: Record<string, CapabilityOp[]>,
  ttlSeconds: number,
  clientId?: string,
): Promise<string> {
  const { keyName, keySecret } = parseAblyApiKey(env("ABLY_API_KEY"));
  const issuedAt = Math.floor(now() / 1000);
  return new SignJWT({
    "x-ably-capability": JSON.stringify(capability),
    ...(clientId !== undefined ? { "x-ably-clientId": clientId } : {}),
  })
    .setProtectedHeader({ typ: "JWT", alg: "HS256", kid: keyName })
    .setIssuedAt(issuedAt)
    .setExpirationTime(issuedAt + ttlSeconds)
    .sign(new TextEncoder().encode(keySecret));
}

export async function createPlatformRealtimeJwt(
  userId: string,
  orgId: string | undefined,
  signal: AbortSignal,
): Promise<string> {
  signal.throwIfAborted();
  const capability = platformRealtimeCapability(userId, orgId);
  if (orgId && env("ENV") === "production") {
    capability[serviceStatusChannel] = ["subscribe"];
  }
  const token = await signRealtimeJwt(
    capability,
    PLATFORM_REALTIME_TOKEN_TTL_SECONDS,
    userId,
  );
  signal.throwIfAborted();
  const scope = `user:${userId}${orgId === undefined ? "" : `/org:${orgId}`}`;
  L.debug(`Generated platform realtime JWT for ${scope}`);
  return token;
}

export const createPlatformRealtimeToken$ = command(
  async (
    { get },
    userId: string,
    orgId: string | undefined,
    signal: AbortSignal,
  ): Promise<Ably.TokenRequest> => {
    signal.throwIfAborted();
    const capability = platformRealtimeCapability(userId, orgId);
    const tokenParams = {
      capability,
      timestamp: now(),
      ttl: PLATFORM_REALTIME_TOKEN_TTL_MS,
      clientId: userId,
    };
    const scope = `user:${userId}${orgId === undefined ? "" : `/org:${orgId}`}`;
    const tokenRequest =
      await get(ablyClient$).auth.createTokenRequest(tokenParams);
    signal.throwIfAborted();
    L.debug(`Generated platform realtime token request for ${scope}`);
    return tokenRequest;
  },
);

const publishChannelEventSafely$ = command(
  (
    { set },
    channelName: string,
    event: string,
    payload: unknown,
    warningMessage: string,
  ): void => {
    requestIO().hint(
      tapError(set(publishSignalNow$, channelName, event, payload), (error) => {
        L.warn(warningMessage, { error, channelName });
      }),
    );
  },
);

const publishComputerUseHostEventSafely$ = command(
  (
    { set },
    target: ComputerUseHostTarget,
    event: string,
    payload: unknown,
    warningMessage: string,
  ): void => {
    set(
      publishChannelEventSafely$,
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
  },
);

// Only the server can publish to the current host generation. Never send
// an executable, URL or installer arguments from the browser.
export const requestComputerUpdate$ = command(
  async ({ get }, target: ComputerUseHostTarget) => {
    const event = computerUseUpdateRequestedEvent;
    const channel = computerUseHostChannelName(
      target.userId,
      target.orgId,
      target.hostId,
      target.connectionGeneration,
    );
    await get(ablyClient$).channels.get(channel).publish(event, null);
    return true;
  },
);

export const publishRequiredComputerUpdateSafely$ = command(
  ({ set }, target: ComputerUseHostTarget): void => {
    set(
      publishComputerUseHostEventSafely$,
      target,
      computerUseUpdateRequestedEvent,
      null,
      "Unable to notify a computer of a required update",
    );
  },
);

/** Notify an online host immediately when its active workspaces change. */
export const publishComputerUseWorkspacesChangedSafely$ = command(
  ({ set }, target: ComputerUseHostTarget): void => {
    set(
      publishComputerUseHostEventSafely$,
      target,
      computerUseWorkspacesChangedEvent,
      null,
      "Unable to publish computer-use workspaces change",
    );
  },
);

/** Notify an online host immediately when its remote device access changes. */
export const publishComputerUseAccessChangedSafely$ = command(
  ({ set }, target: ComputerUseHostTarget): void => {
    set(
      publishComputerUseHostEventSafely$,
      target,
      computerUseAccessChangedEvent,
      null,
      "Unable to publish computer-use access change",
    );
  },
);

export const createBuiltInGenerationRealtimeSubscription$ = command(
  async (
    { get },
    owner: RealtimeMember,
    generationId: string,
  ): Promise<BuiltInGenerationRealtimeSubscription> => {
    const channelName = generationChannelName(owner, generationId);
    return {
      channelName,
      eventName: getBuiltInGenerationEventName(generationId),
      tokenRequest: await get(ablyClient$).auth.createTokenRequest({
        capability: { [channelName]: ["subscribe"] },
        timestamp: now(),
        ttl: 60 * 60 * 1000,
        clientId: owner.userId,
      }),
    };
  },
);

export const publishGenerationChanged$ = command(
  ({ set }, owner: RealtimeMember, generationId: string, payload: unknown) => {
    return set(
      scheduleSignal$,
      generationChannelName(owner, generationId),
      getBuiltInGenerationEventName(generationId),
      payload,
    );
  },
);

export const createRunnerGroupRealtimeToken$ = command(
  async ({ get }, group: string): Promise<Ably.TokenRequest> => {
    const tokenRequest = await get(ablyClient$).auth.createTokenRequest({
      capability: {
        [`runner-group:${group}`]: ["subscribe"],
      },
      timestamp: now(),
      ttl: 60 * 60 * 1000,
    });
    L.debug(`Generated runner group realtime token for ${group}`);
    return tokenRequest;
  },
);

// Start invalidations in parallel. The request joins them after the mutation.
const scheduleSignal$ = command(
  (
    { set },
    channelName: string,
    topic: string,
    payload: unknown,
  ): Promise<void> => {
    requestIO().hint(set(publishSignalNow$, channelName, topic, payload));
    return Promise.resolve();
  },
);

export const publishMemberSignal$ = command(
  ({ set }, target: RealtimeMember, topic: string, payload: unknown = null) => {
    return set(
      scheduleSignal$,
      memberChannelName(target.userId, target.orgId),
      topic,
      payload,
    );
  },
);

export const publishMembersSignal$ = command(
  async (
    { set },
    orgId: string,
    userIds: readonly string[],
    topic: string,
    payload: unknown = null,
  ) => {
    for (const userId of new Set(userIds)) {
      await set(publishMemberSignal$, { orgId, userId }, topic, payload);
    }
  },
);

export const publishChatDatabaseSignal$ = command(
  (
    { set },
    target: { readonly userId: string; readonly orgId: string },
    topic: string,
    payload: unknown = null,
  ): Promise<void> => {
    return set(
      scheduleSignal$,
      getUserOrgChannelName(target.userId, target.orgId),
      topic,
      payload,
    );
  },
);

export const publishMailDraftChangedSafely$ = command(
  (
    { set },
    target: { readonly userId: string; readonly orgId: string },
    mailDraftId: string,
  ): Promise<void> => {
    return set(
      publishChatDatabaseSignal$,
      target,
      mailDraftChangedEvent(mailDraftId),
    );
  },
);

export const publishAgentSuggestionsChangedSafely$ = command(
  (
    { set },
    target: {
      readonly userId: string;
      readonly orgId: string;
    },
  ): Promise<void> => {
    return set(publishChatDatabaseSignal$, target, "agentSuggestionsChanged");
  },
);

export const publishRemoteDevicesChangedSafely$ = command(
  (
    { set },
    target: {
      readonly userId: string;
      readonly orgId: string;
    },
  ): Promise<void> => {
    return set(publishChatDatabaseSignal$, target, "remoteDevicesChanged");
  },
);

export const publishWorkspacesChangedSafely$ = command(
  (
    { set },
    target: {
      readonly userId: string;
      readonly orgId: string;
    },
  ): Promise<void> => {
    return set(publishChatDatabaseSignal$, target, workspacesChangedEvent);
  },
);

/** Personal Get Started eligibility spans all of a user's workspaces. */
export const publishPersonalRewardsChanged$ = command(
  ({ set }, userId: string) => {
    return set(
      scheduleSignal$,
      getUserChannelName(userId),
      GET_STARTED_REWARDS_CHANGED_EVENT,
      null,
    );
  },
);

export const publishUserPreferenceChangedSafely$ = command(
  async (
    { set },
    target: RealtimeMember,
    kinds: UserPreferenceChangedPayload["kinds"],
  ): Promise<void> => {
    await set(publishMemberSignal$, target, "userPreferenceChanged", {
      kinds,
    } satisfies UserPreferenceChangedPayload);
  },
);

/** Account notices contain no account identity or credentials. */
export const publishPersonalModelProvidersChangedSafely$ = command(
  ({ set }, target: RealtimeMember): Promise<void> => {
    return set(publishMemberSignal$, target, "runModelsChanged");
  },
);

/** The onboarding ready step re-reads its recommendation job on this notice. */
export const publishOnboardingRecommendationChangedSafely$ = command(
  ({ set }, target: RealtimeMember): Promise<void> => {
    return set(publishMemberSignal$, target, "onboardingRecommendationChanged");
  },
);

const publishOrgSignalSafely$ = command(
  ({ set }, orgId: string, topic: string): Promise<void> => {
    return set(scheduleSignal$, getOrgChannelName(orgId), topic, null);
  },
);

export const publishComputerAccessLimitChangedSafely$ = command(
  ({ set }, orgId: string): Promise<void> => {
    return set(publishOrgSignalSafely$, orgId, "computerAccessLimitChanged");
  },
);

/** Invalidate the aggregate Run capacity view after a committed state change. */
export const publishRunQueueChangedForOrgSafely$ = command(
  ({ set }, orgId: string): Promise<void> => {
    return set(publishOrgSignalSafely$, orgId, "runQueueChanged");
  },
);

/**
 * Fire the per-user-org "thread list shape changed" signal. The App consumes
 * this topic to catch up its local thread-event view and reload derived thread
 * state. The payload is intentionally empty because the server is authoritative.
 */
export const publishThreadListChanged$ = command(
  (
    { set },
    target: {
      readonly userId: string;
      readonly orgId: string;
    },
  ): Promise<void> => {
    return set(publishChatDatabaseSignal$, target, "threadListChanged");
  },
);

/**
 * Fire the per-user-org signal that an input of `GET /api/indicators` changed:
 * a Run became pending, a Run terminal marker committed, or a thread was muted,
 * unmuted, hidden or deleted. Read-cursor changes use
 * `chatThreadReadCursorUpdated`.
 * The App refreshes indicators only on these two topics, so Run output
 * does not refetch them. Publish only after the change commits; the payload is
 * empty because the server is authoritative.
 */
export const publishChatIndicatorsChangedSafely$ = command(
  (
    { set },
    target: {
      readonly userId: string;
      readonly orgId: string;
    },
  ): Promise<void> => {
    return set(publishChatDatabaseSignal$, target, "chatIndicatorsChanged");
  },
);

interface ChatThreadReadCursorUpdatedPayload {
  readonly threadId: string;
  readonly lastReadAt: string | null;
}

/**
 * Notify every tab for one user-org that authoritative chat read state changed.
 * Tabs consume the payload to refresh their indicator snapshots and clear
 * matching optimistic read marks.
 */
export const publishChatThreadReadCursorUpdatedSafely$ = command(
  (
    { set },
    target: { readonly userId: string; readonly orgId: string },
    payload: ChatThreadReadCursorUpdatedPayload,
  ): Promise<void> => {
    return set(
      publishChatDatabaseSignal$,
      target,
      "chatThreadReadCursorUpdated",
      payload,
    );
  },
);

/**
 * Notify the owner that a runner published a reusable presentation template.
 * The catalog is server-owned, so every open client re-fetches it instead of
 * trying to reconstruct the new entry from the notification payload.
 */
export const publishPresentationTemplatesChangedForMemberSafely$ = command(
  ({ set }, target: RealtimeMember): Promise<void> => {
    return set(publishMemberSignal$, target, "presentationTemplatesChanged");
  },
);

export const publishPresentationTemplatesChangedForOrgSafely$ = command(
  ({ set }, orgId: string): Promise<void> => {
    return set(publishOrgSignalSafely$, orgId, "presentationTemplatesChanged");
  },
);

/** Re-read authorization card eligibility after a committed thread/run change. */
export const publishDesktopShellAuthorizationChangedSafely$ = command(
  ({ set }, target: RealtimeMember): Promise<void> => {
    return set(
      publishMemberSignal$,
      target,
      "desktopShellAuthorizationChanged",
    );
  },
);

/**
 * Notify an open chat thread that server-owned detail fields changed without a
 * request from that client. The client re-fetches the authoritative detail.
 */
export const publishChatThreadDetailChangedSafely$ = command(
  ({ set }, target: RealtimeMember, threadId: string): Promise<void> => {
    return set(
      publishMemberSignal$,
      target,
      `chatThreadDetailChanged:${threadId}`,
    );
  },
);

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
export const publishConnectorPermissionUpdatedSafely$ = command(
  ({ set }, target: RealtimeMember): Promise<void> => {
    return set(publishMemberSignal$, target, "connectorPermissionUpdated");
  },
);

/**
 * Notify the user's open surfaces that a member-wide connector account access
 * policy changed (approved or updated in any client). Payload is intentionally
 * empty so subscribers reload their authoritative policies.
 */
export const publishConnectorAccountAccessChangedSafely$ = command(
  ({ set }, target: RealtimeMember): Promise<void> => {
    return set(publishMemberSignal$, target, "connectorAccountAccessChanged");
  },
);

/**
 * Notify a chat thread that a Browser user-action request changed. The card
 * re-fetches the persisted request state after this best-effort signal.
 */
export const publishBrowserUserActionChangedSafely$ = command(
  ({ set }, target: RealtimeMember, threadId: string): Promise<void> => {
    return set(
      publishMemberSignal$,
      target,
      `browserUserActionChanged:${threadId}`,
    );
  },
);

/**
 * Notify the user's open chat surfaces that one managed browser changed
 * lifecycle state. The thread-scoped payload lets each card registry reload
 * only the matching shared signals.
 *
 * Best-effort: a failed publish must not fail browser resume or reclamation.
 */
export const publishBrowserSessionChangedSafely$ = command(
  (
    { set },
    target: RealtimeMember,
    browser: {
      readonly threadId: string;
      readonly operationId?: string;
    },
  ): Promise<void> => {
    const payload: BrowserSessionChangedPayload = browser;
    return set(publishMemberSignal$, target, "browserSessionChanged", payload);
  },
);

/** Await provider acceptance so the durable projection job owns retries. */
export const publishGetStartedProgressChanged$ = command(
  async (
    { get },
    target: {
      readonly beneficiaryUserId: string | null;
      readonly orgId: string;
      readonly rewardTarget: "user" | "org";
    },
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const client = get(rewardProjectionClient$);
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
      signal.throwIfAborted();
      for (const result of published) {
        if (result.status === "rejected") {
          throw result.reason;
        }
      }
    }
    signal.throwIfAborted();
  },
);

/** Publish an org-scoped signal for events shared by organization members. */
export const publishOrgSignal$ = command(
  async ({ get }, orgId: string, topic: string): Promise<void> => {
    const client = get(ablyClient$);
    const channel = client.channels.get(getOrgChannelName(orgId));
    await channel.publish(topic, null);
    L.debug(`Published "${topic}" to org:${orgId}`);
  },
);

/**
 * Notify a runner-group channel that a run should halt. The runner subscribes
 * to its group's channel and applies the requested cancellation mode.
 */
export const publishCancelToRunnerGroup$ = command(
  async (
    { get },
    group: string,
    runId: string,
    mode: RunnerCancellationMode,
  ): Promise<void> => {
    const client = get(ablyClient$);
    const channel = client.channels.get(`runner-group:${group}`);
    await channel.publish("cancel", { runId, mode });
    L.debug(`Published ${mode} cancel ${runId} to runner-group:${group}`);
  },
);

export const publishConnectorRuntimeSyncBatch$ = command(
  async ({ get }, group: string, messages: Ably.Message[]): Promise<void> => {
    const channel = `runner-group:${group}`;
    const batch = await get(ablyClient$).batchPublish({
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
  },
);

export const publishBrowserInvalidationToRunnerGroup$ = command(
  async (
    { get },
    group: string,
    notification: RunnerBrowserInvalidate,
  ): Promise<void> => {
    const channel = get(ablyClient$).channels.get(`runner-group:${group}`);
    await channel.publish("browser-authority-invalidated", notification);
  },
);

export const publishActiveInputToRunnerGroup$ = command(
  async ({ get }, group: string, runId: string): Promise<void> => {
    const channel = get(ablyClient$).channels.get(`runner-group:${group}`);
    await channel.publish("active-input", { runId });
    L.debug(`Published active input ${runId} to runner-group:${group}`);
  },
);

/** Invalidate the task read model after Stripe commits an offer, withdrawal or payment. */
export const notifyInvoiceRewardChanged$ = command(
  async ({ set }, orgId: string, userId: string | null): Promise<void> => {
    if (userId) {
      await set(publishPersonalRewardsChanged$, userId);
    } else {
      await set(publishOrgSignal$, orgId, GET_STARTED_REWARDS_CHANGED_EVENT);
    }
  },
);
