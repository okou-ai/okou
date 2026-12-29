import {
  discriminatedUnion,
  iso,
  literal,
  object,
  string,
  union,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

// Versioned Get Started task facts record product activity,
// never provider credentials, campaign eligibility or funding instructions.
const environment = zEnum(["production", "preview", "development"]);
// Older facts predate catalog attribution. Only the product identity travels with a completion.
const catalogProductId = string()
  .regex(/^prod_[A-Za-z0-9_]+$/)
  .optional();

export const getStartedTaskOAuthEventSchema = object({
  version: literal(1),
  id: uuid(),
  environment,
  type: literal("connector.oauth-authorized"),
  catalogProductId,
  occurredAt: iso.datetime(),
  orgId: string().min(1).max(256),
  userId: string().min(1).max(256),
  connectionId: uuid(),
  connector: discriminatedUnion("kind", [
    object({
      kind: literal("builtin"),
      connectorSlug: string()
        .min(1)
        .max(64)
        .regex(/^[a-z0-9][a-z0-9-]*$/u),
    }).strict(),
    object({ kind: literal("custom"), customConnectorId: uuid() }).strict(),
  ]),
}).strict();

export type GetStartedTaskOAuthEvent = zInfer<
  typeof getStartedTaskOAuthEventSchema
>;

const linkedSourceIdentity = Object.freeze({
  version: literal(2),
  id: uuid(),
  environment,
});
const linkedSourceOwnership = Object.freeze({
  occurredAt: iso.datetime(),
  orgId: string().min(1).max(256),
  userId: string().min(1).max(256),
});

const getStartedTaskLinkEventSchema = discriminatedUnion("type", [
  object({
    ...linkedSourceIdentity,
    type: literal("imessage.identity-linked"),
    catalogProductId,
    ...linkedSourceOwnership,
    linkId: uuid(),
  }).strict(),
  object({
    ...linkedSourceIdentity,
    type: literal("slack.oauth-authorized"),
    catalogProductId,
    ...linkedSourceOwnership,
    workspaceId: string().min(1).max(255),
  }).strict(),
]);
export type GetStartedTaskLinkEvent = zInfer<
  typeof getStartedTaskLinkEventSchema
>;

const invitationIdentity = Object.freeze({
  version: literal(3),
  id: uuid(),
  environment,
});
const invitationSource = Object.freeze({
  claimId: uuid(),
  sourceKey: string().min(1).max(256),
  invitationId: string().min(1).max(256),
});
const getStartedTaskInvitationEventSchema = discriminatedUnion("type", [
  object({
    ...invitationIdentity,
    type: literal("invitation.attributed"),
    ...linkedSourceOwnership,
    ...invitationSource,
  }).strict(),
  object({
    ...invitationIdentity,
    type: literal("invitation.revoked"),
    ...linkedSourceOwnership,
    ...invitationSource,
  }).strict(),
  object({
    ...invitationIdentity,
    type: literal("invitation.accepted"),
    catalogProductId,
    ...linkedSourceOwnership,
    ...invitationSource,
    invitationId: invitationSource.invitationId.nullable(),
    inviteeUserId: string().min(1).max(256),
  }).strict(),
]);
export type GetStartedTaskInvitationEvent = zInfer<
  typeof getStartedTaskInvitationEventSchema
>;

const workflowIdentity = Object.freeze({
  version: literal(4),
  id: uuid(),
  environment,
});
const workflowSource = Object.freeze({
  sourceEventId: uuid(),
  workflowId: uuid(),
  creatorUserId: string().min(1).max(256),
});
const getStartedTaskWorkflowEventSchema = discriminatedUnion("type", [
  object({
    ...workflowIdentity,
    type: literal("workflow.input-queued"),
    ...linkedSourceOwnership,
    ...workflowSource,
  }).strict(),
  object({
    ...workflowIdentity,
    type: literal("workflow.run-created"),
    ...linkedSourceOwnership,
    ...workflowSource,
    runId: uuid(),
  }).strict(),
  object({
    ...workflowIdentity,
    type: literal("workflow.run-completed"),
    catalogProductId,
    ...linkedSourceOwnership,
    ...workflowSource,
    runId: uuid(),
  }).strict(),
]);

export const getStartedTaskCheckinEventSchema = object({
  version: literal(5),
  id: uuid(),
  environment,
  type: literal("checkin.requested"),
  occurredAt: iso.datetime(),
  orgId: string().min(1).max(256),
  userId: string().min(1).max(256),
}).strict();

const authorityTimestamp = iso.datetime().transform((value) => {
  return new Date(value).toISOString();
});

export const getStartedTaskInvitationAuthorityEventSchema = object({
  version: literal(6),
  id: uuid(),
  environment,
  type: literal("invitation.status-observed"),
  occurredAt: authorityTimestamp,
  orgId: string().min(1).max(256),
  userId: string().min(1).max(256),
  claimId: uuid(),
  claimCreatedAt: authorityTimestamp,
  sourceKey: string().min(1).max(256),
  invitationId: string().min(1).max(256),
  observation: discriminatedUnion("kind", [
    object({ kind: literal("unavailable") }).strict(),
    object({
      kind: literal("invitation"),
      status: zEnum(["pending", "accepted", "revoked", "expired"]),
      expiresAt: authorityTimestamp,
    }).strict(),
  ]),
}).strict();

export const getStartedTaskSourceEventSchema = union([
  object({
    version: literal(8),
    id: uuid(),
    environment,
    type: literal("artifact.created"),
    catalogProductId,
    ...linkedSourceOwnership,
    kind: zEnum(["presentation", "website"]),
    artifactId: uuid(),
  }).strict(),
  getStartedTaskOAuthEventSchema,
  getStartedTaskLinkEventSchema,
  getStartedTaskInvitationEventSchema,
  getStartedTaskWorkflowEventSchema,
  getStartedTaskCheckinEventSchema,
  getStartedTaskInvitationAuthorityEventSchema,
]);
export type GetStartedTaskSourceEvent = zInfer<
  typeof getStartedTaskSourceEventSchema
>;
