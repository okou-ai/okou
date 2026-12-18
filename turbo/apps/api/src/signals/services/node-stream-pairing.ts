import { createHmac } from "node:crypto";
import { command } from "ccstate";
import { and, eq, exists, gt, lte } from "drizzle-orm";
import { nodeStreamPairings as pairs } from "@okouai/db/schema/node-stream-pairing";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import {
  computerUseHostAuthorityCondition,
  type ComputerUseHostAuthority,
} from "./computer-use-host-auth.service";

interface Target {
  readonly hostId: string;
  readonly connectionGeneration: number;
}

// The random pair UUID in ticketId is unique to this user, session and operation.
function streamKey(target: Target, ticketId: string) {
  return createHmac("sha256", Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex"))
    .update(
      `node-stream-v1:${target.hostId}:${target.connectionGeneration}:${ticketId}`,
    )
    .digest("base64url");
}

export const issueStreamPairing$ = command(
  async ({ set }, target: Target, ticketId: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const now = nowDate();
    await db.delete(pairs).where(lte(pairs.expiresAt, now));
    signal.throwIfAborted();
    await db.insert(pairs).values({
      hostId: target.hostId,
      generation: target.connectionGeneration,
      ticketId,
      expiresAt: new Date(now.getTime() + 45_000),
    });
    signal.throwIfAborted();
    return streamKey(target, ticketId);
  },
);

export const redeemStreamPairing$ = command(
  async (
    { set },
    authority: ComputerUseHostAuthority,
    ticketId: string,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const [claimed] = await db
      .delete(pairs)
      .where(
        and(
          eq(pairs.hostId, authority.hostId),
          eq(pairs.generation, authority.connectionGeneration),
          eq(pairs.ticketId, ticketId),
          gt(pairs.expiresAt, nowDate()),
          exists(
            db
              .select({ id: computerUseHosts.id })
              .from(computerUseHosts)
              .where(computerUseHostAuthorityCondition(authority)),
          ),
        ),
      )
      .returning({ ticketId: pairs.ticketId });
    signal.throwIfAborted();
    return claimed ? streamKey(authority, claimed.ticketId) : null;
  },
);
