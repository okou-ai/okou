import { connectorMutation } from "./connector-mutation";
import { connectorAccountAuditSql } from "./audit-event-sql";
import { connectors } from "@okouai/db/runtime/connector";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import {
  boolean,
  literal,
  number,
  object,
  string,
  unknown as zUnknown,
} from "zod";

import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";

const eventTypeSchema = object({ type: string().trim().min(1).max(255) });
const deauthorizationSchema = object({
  id: string().trim().min(1).max(255),
  type: literal("account.application.deauthorized"),
  account: string().trim().min(1).max(255).optional(),
  livemode: boolean(),
  created: number().int().nonnegative().max(8_640_000_000_000),
  data: object({ object: zUnknown() }),
});
const liveDeauthorizationSchema = deauthorizationSchema.extend({
  account: string().trim().min(1).max(255),
  livemode: literal(true),
});

export const dispatchStripeConnectorEvent$ = command(
  async (
    { set },
    event: unknown,
    signal: AbortSignal,
  ): Promise<"ok" | "bad_request"> => {
    const type = eventTypeSchema.safeParse(event);
    if (!type.success) {
      return "bad_request";
    }
    if (type.data.type !== "account.application.deauthorized") {
      return "ok";
    }
    const supported = deauthorizationSchema.safeParse(event);
    if (!supported.success) {
      return "bad_request";
    }
    if (!supported.data.livemode) {
      return "ok";
    }
    const parsed = liveDeauthorizationSchema.safeParse(event);
    if (!parsed.success) {
      return "bad_request";
    }
    signal.throwIfAborted();
    await set(writeDb$)
      .update(connectors)
      .set({
        needsReconnect: true,
        reconnectReason: "authorization_expired_or_revoked",
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(connectors.connectorSlug, "stripe"),
          eq(connectors.authMethod, "oauth"),
          eq(connectors.externalId, parsed.data.account),
        ),
      )
      .returning({
        streamSeq: connectorMutation().as("stream_seq"),
        auditEventId: connectorAccountAuditSql("account.reconnect_required", {
          sourceEventId: `stripe:${parsed.data.id}`,
        }).as("audit_event_id"),
      });
    signal.throwIfAborted();
    return "ok";
  },
);
