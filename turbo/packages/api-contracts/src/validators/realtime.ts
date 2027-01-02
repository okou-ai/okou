import { array, iso, number, object, string, uuid } from "zod";
import { connectorSlugSchema } from "../contracts/connector-identity";

/** Transient text only. Durable chat events remain the source of truth. */
export const sessionOutputDeltaSchema = object({
  threadId: uuid(),
  runId: uuid(),
  eventId: uuid(),
  runEventId: string().min(1),
  createdAt: iso.datetime(),
  chunkIndex: number().int().nonnegative(),
  delta: string(),
});

export function sessionOutputChannelName(
  userId: string,
  orgId: string,
  runId: string,
): string {
  return `run-output:${userId}:${orgId}:${runId}`;
}

// Chat OAuth grants can read the base user-org channel. Member notifications
// require a separate, exact capability for the same user and organization.
export function memberChannelName(userId: string, orgId: string): string {
  return `user-org:${userId}:${orgId}:member`;
}

export function foregroundChannelName(userId: string, orgId: string): string {
  return `user-org-foreground:${userId}:${orgId}`;
}

export function threadActivityChangedEvent(threadId: string): string {
  return `threadActivityChanged:${threadId}`;
}

export function chatThreadEstimatesChangedEvent(threadId: string): string {
  return `chatThreadEstimatesChanged:${threadId}`;
}

export function chatActionChangedEvent(actionId: string): string {
  return "chatActionChanged:" + actionId;
}

/** A member approval action was newly created and is ready for review. */
export const chatActionCreatedTopic = "chatActionCreated";

export const chatActionCreatedPayloadSchema = object({
  actionId: uuid(),
  actionType: string().min(1),
  threadId: uuid().nullable(),
  expiresAt: iso.datetime(),
}).strict();

/** A member approval action reached a terminal outcome. */
export const chatActionResolvedTopic = "chatActionResolved";

export const chatActionResolvedPayloadSchema = object({
  actionId: uuid(),
  status: string().min(1),
}).strict();

export function mailDraftChangedEvent(mailDraftId: string): string {
  return `mailDraftChanged:${mailDraftId}`;
}

export const connectorChangedPayloadSchema = object({
  connectorSlug: connectorSlugSchema,
}).or(object({ customConnectorId: uuid() }));

/** A member's artifact changed outside the request that observed it. */
export const artifactChangedTopic = "artifact:changed";

export const artifactChangedPayloadSchema = object({
  artifactId: uuid(),
}).strict();

export const walletChangedPayloadSchema = object({
  orgId: string().min(1),
});

export const browserSessionChangedPayloadSchema = object({
  threadId: uuid(),
  // Only the native shared-viewer open caller recognizes this transient echo.
  operationId: uuid().optional(),
}).strict();

/**
 * Preference keys that can flip as part of a `userPreferenceChanged` push.
 * Consumers subscribe and reload the corresponding resource when its key is
 * present in the payload's `kinds`.
 */
const userPreferenceKinds = [
  "defaultModel",
  "defaultImageModel",
  "cloudBrowserEnabledByDefault",
] as const;

type UserPreferenceKind = (typeof userPreferenceKinds)[number];

const USER_PREFERENCE_KIND_SET: ReadonlySet<string> = new Set(
  userPreferenceKinds,
);

function isUserPreferenceKind(kind: string): kind is UserPreferenceKind {
  return USER_PREFERENCE_KIND_SET.has(kind);
}

/**
 * Unknown kinds are dropped instead of failing the payload. A strict enum makes
 * `kinds` unextendable: a browser tab running a bundle from before a kind was
 * added would reject the whole push and silently stop honoring the kinds it
 * does understand. Old web clients stay open for ~2 days
 * (`docs/fallback.md` §7), so every future kind addition needs this.
 */
export const userPreferenceChangedPayloadSchema = object({
  kinds: array(string()).transform((kinds) => {
    return kinds.filter(isUserPreferenceKind);
  }),
});
