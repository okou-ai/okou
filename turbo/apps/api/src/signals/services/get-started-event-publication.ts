import { getStartedTaskFacts } from "@okouai/db/schema/get-started-task";
import { sql, type SQL } from "drizzle-orm";
import { env } from "../../lib/env";
import type {
  GetStartedTaskLinkEvent,
  GetStartedTaskInvitationEvent,
  GetStartedTaskOAuthEvent,
  GetStartedTaskSourceEvent,
} from "../../lib/get-started-task-events";

function sourceEventInsert(
  event: Pick<GetStartedTaskSourceEvent, "id" | "orgId" | "userId">,
  input: SQL,
  acceptedConnection: SQL,
): SQL {
  // The same accepted product transition commits the durable fact.
  return sql`INSERT INTO ${getStartedTaskFacts}
    (id, user_id, org_id, input)
    SELECT ${event.id}::uuid,
      ${event.userId}, ${event.orgId},
      ${input}
    FROM (${acceptedConnection}) AS source_connection
    RETURNING ${getStartedTaskFacts.id}`;
}

/** The owning OAuth statement supplies only its actually accepted account IDs. */
export function getStartedTaskOAuthEventInsert(
  event: Omit<
    GetStartedTaskOAuthEvent,
    "version" | "type" | "connectionId" | "catalogProductId"
  >,
  acceptedConnection: SQL,
): SQL {
  const input = {
    version: 1,
    type: "connector.oauth-authorized",
    ...event,
    catalogProductId: env("OKOU_REWARD_CATALOG_PRODUCT_ID"),
  };
  return sourceEventInsert(
    event,
    sql`${JSON.stringify(input)}::jsonb || jsonb_build_object('connectionId', source_connection.id::text)`,
    acceptedConnection,
  );
}

/** Record the identity or workspace accepted by the link operation. */
export function getStartedTaskLinkEventInsert(
  event: Omit<
    GetStartedTaskLinkEvent,
    "version" | "linkId" | "workspaceId" | "catalogProductId"
  >,
  acceptedSource: SQL,
): SQL {
  const input = {
    version: 2,
    catalogProductId: env("OKOU_REWARD_CATALOG_PRODUCT_ID"),
    id: event.id,
    environment: event.environment,
    type: event.type,
    occurredAt: event.occurredAt,
    orgId: event.orgId,
    userId: event.userId,
  };
  const source =
    event.type === "imessage.identity-linked"
      ? sql`jsonb_build_object('linkId', source_connection.id::text)`
      : sql`jsonb_build_object('workspaceId', source_connection.id::text)`;
  return sourceEventInsert(
    event,
    sql`${JSON.stringify(input)}::jsonb || ${source}`,
    acceptedSource,
  );
}

/** Copy attribution from the winning persisted transition, never caller fields. */
export function getStartedTaskInvitationEventInsert(
  event: Pick<
    GetStartedTaskInvitationEvent,
    "id" | "environment" | "type" | "occurredAt"
  >,
  acceptedSource: SQL,
): SQL {
  const input = {
    version: 3,
    catalogProductId:
      event.type === "invitation.accepted"
        ? env("OKOU_REWARD_CATALOG_PRODUCT_ID")
        : undefined,
    id: event.id,
    environment: event.environment,
    type: event.type,
    occurredAt: event.occurredAt,
  };
  const invitee =
    event.type === "invitation.accepted"
      ? sql`jsonb_build_object('inviteeUserId', source_invitation.invitee_user_id)`
      : sql`'{}'::jsonb`;
  return sql`INSERT INTO ${getStartedTaskFacts}
    (id, user_id, org_id, input)
    SELECT ${event.id}::uuid,
      source_invitation.actor_user_id, source_invitation.org_id,
      ${JSON.stringify(input)}::jsonb || jsonb_build_object(
        'orgId', source_invitation.org_id, 'userId', source_invitation.actor_user_id,
        'claimId', source_invitation.id::text, 'sourceKey', source_invitation.source_key,
        'invitationId', source_invitation.invitation_id
      ) || ${invitee}
    FROM (${acceptedSource}) AS source_invitation
    RETURNING ${getStartedTaskFacts.id}`;
}
