import {
  connectorCatalog as pointer,
  connectorCatalogEntries as entries,
  connectorCatalogVersions as versions,
} from "@okouai/db/runtime/connector-catalog";
import { command } from "ccstate";
import {
  and,
  asc,
  count,
  eq,
  exists,
  inArray,
  isNotNull,
  isNull,
  lte,
  notExists,
  or,
  sql,
} from "drizzle-orm";

import { logger } from "../../lib/log";
import { nowDate, timestampWithoutTimeZone } from "../../lib/time";
import { writeDb$ } from "../external/db";

const log = logger("connector-catalog:retention");
const HOUR = 60 * 60 * 1000;
const MAX_VERSIONS = 5;

export const pruneConnectorCatalog$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const at = nowDate();
    // Publication registers its version before moving the pointer. A rollback
    // to a deployment without version rows can move it to an unregistered hash,
    // which the pin repair below must reference.
    const published = await db.select({ hash: pointer.hash }).from(pointer);
    signal.throwIfAborted();
    if (published.length > 0) {
      await db
        .insert(versions)
        .values(
          published.map(({ hash }) => {
            return { hash, createdAt: at };
          }),
        )
        .onConflictDoNothing();
      signal.throwIfAborted();
    }

    // Repair legacy pointers (including a rollback that changed only hash).
    await db
      .update(pointer)
      .set({ pinnedHash: pointer.hash })
      .where(sql`${pointer.pinnedHash} IS DISTINCT FROM ${pointer.hash}`);
    signal.throwIfAborted();
    const current = db
      .select({ hash: pointer.hash })
      .from(pointer)
      .where(eq(pointer.hash, versions.hash));
    await db
      .update(versions)
      .set({
        retiredAt: null,
        createdAt: sql`coalesce(${versions.createdAt}, ${timestampWithoutTimeZone(at)}::timestamp)`,
      })
      .where(and(isNotNull(versions.retiredAt), exists(current)));
    signal.throwIfAborted();
    // Measure from the first sweep after the switch, never from publication.
    // Unpublished preparations are picked up even if sync stopped running.
    await db
      .update(versions)
      .set({ retiredAt: at })
      .where(and(isNull(versions.retiredAt), notExists(current)));
    signal.throwIfAborted();

    // Legacy generations registered by the removed discovery sweep have no
    // creation time and get an hour to drain (API invocations last at most
    // five minutes). Remove that branch once no version row lacks created_at.
    // Reserve the final hour of normal retention for scheduling jitter and
    // backlog.
    const eligible = and(
      notExists(current),
      or(
        lte(versions.retiredAt, new Date(at.getTime() - 23 * HOUR)),
        and(
          isNull(versions.createdAt),
          lte(versions.retiredAt, new Date(at.getTime() - HOUR)),
        ),
      ),
    );
    const candidates = await db
      .select({ hash: versions.hash, retiredAt: versions.retiredAt })
      .from(versions)
      .where(eligible)
      .orderBy(asc(versions.retiredAt), asc(versions.hash))
      .limit(MAX_VERSIONS);
    signal.throwIfAborted();
    const oldest = candidates[0]?.retiredAt;
    if (oldest && at.getTime() - oldest.getTime() >= 24 * HOUR) {
      log.error("Connector catalog retention exceeded one day", {
        retiredAt: oldest,
      });
    }

    let removedVersions = 0;
    let removedEntries = 0;
    for (const candidate of candidates) {
      signal.throwIfAborted();
      // Recheck eligibility inside the delete. Only the winner can remove
      // entries, and readers see either the entire generation or none of it.
      const retired = db.$with("retired").as(
        db
          .delete(versions)
          .where(and(eq(versions.hash, candidate.hash), eligible))
          .returning({ hash: versions.hash }),
      );
      const removed = db.$with("removed").as(
        db
          .delete(entries)
          .where(inArray(entries.hash, db.select().from(retired)))
          .returning({ slug: entries.slug }),
      );
      const [result] = await db
        .with(retired, removed)
        .select({ entries: count(removed.slug) })
        .from(retired)
        .leftJoin(removed, sql`true`)
        .groupBy(retired.hash);
      signal.throwIfAborted();
      if (result) {
        removedVersions++;
        removedEntries += result.entries;
      }
    }
    return { versions: removedVersions, entries: removedEntries };
  },
);
