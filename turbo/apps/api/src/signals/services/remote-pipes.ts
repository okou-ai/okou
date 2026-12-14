import { command } from "ccstate";
import { and, eq, gt, inArray, lte, or, sql, type SQL } from "drizzle-orm";
import { remotePipes as pipes } from "@okouai/db/schema/remote-sharing";
import { nowDate } from "../../lib/time";
import { pipeRevocation } from "./pipe-grant";
import { writeDb$ } from "../external/db";
import { settle } from "../utils";

export function revocationPending<Status extends 403 | 409 | 503>(
  status: Status,
) {
  return {
    status,
    body: {
      error: {
        code: "REVOCATION_PENDING",
        message:
          "Waiting for the Pipe Worker to confirm revocation. Retry to confirm.",
      },
    },
  };
}

// Record the pipe before the final access check. Either a concurrent removal
// sees this row or the final check observes the committed loss of access.
export const registerRemotePipe$ = command(
  async ({ set }, input: typeof pipes.$inferInsert, signal: AbortSignal) => {
    const db = set(writeDb$);
    const expired = db
      .$with("expired")
      .as(
        db
          .delete(pipes)
          .where(lte(pipes.expiresAt, nowDate()))
          .returning({ pipeId: pipes.pipeId }),
      );
    await db.with(expired).insert(pipes).values(input);
    signal.throwIfAborted();
  },
);

export const revokeRemotePipes$ = command(
  async ({ set }, condition: SQL | undefined, signal: AbortSignal) => {
    if (!condition) {
      throw new Error("Missing pipe revocation scope");
    }
    const db = set(writeDb$);
    const rows = await db
      .select({ id: pipes.pipeId })
      .from(pipes)
      .where(and(condition, gt(pipes.expiresAt, nowDate())));
    signal.throwIfAborted();
    if (!rows.length) {
      return true;
    }
    const closed: string[] = [];
    for (let pos = 0; pos < rows.length; pos += 12) {
      await Promise.all(
        rows.slice(pos, pos + 12).map(async ({ id }) => {
          const { url, signature } = pipeRevocation(id);
          const response = await settle(
            fetch(url, {
              method: "DELETE",
              headers: { "X-Pipe-Revocation": signature },
              redirect: "error",
              signal: AbortSignal.any([signal, AbortSignal.timeout(5000)]),
            }),
            signal,
          );
          if (response.ok && response.value.status === 204) {
            closed.push(id);
          }
        }),
      );
      signal.throwIfAborted();
    }
    if (closed.length) {
      await db.delete(pipes).where(inArray(pipes.pipeId, closed));
    }
    signal.throwIfAborted();
    return closed.length === rows.length;
  },
);

export function departedPipes(orgId: string, userId: string) {
  return and(
    eq(pipes.orgId, orgId),
    or(eq(pipes.userId, userId), eq(pipes.ownerId, userId)),
  );
}

export function servicePipes(
  orgId: string,
  connectionId: string,
  userId: string,
  service: string,
) {
  return and(
    eq(pipes.orgId, orgId),
    eq(pipes.connectionId, connectionId),
    eq(pipes.userId, userId),
    service === "all" || service === "mac"
      ? sql`cardinality(${pipes.services}) > 0`
      : sql`${service} = ANY(${pipes.services})`,
  );
}
