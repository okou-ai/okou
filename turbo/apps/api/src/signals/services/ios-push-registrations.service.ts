import { command } from "ccstate";
import { and, eq, lt, or, sql, type SQL } from "drizzle-orm";
import type { PgColumn } from "drizzle-orm/pg-core";
import { iosPushRegistrations } from "@okouai/db/schema/ios-push-registration";
import { writeDb$ } from "../external/db";

export function nativePushRegistrationConflictWhere(args: {
  readonly columns: {
    readonly userId: PgColumn;
    readonly sessionId: PgColumn;
    readonly revision: PgColumn;
    readonly enabled: PgColumn;
  };
  readonly binding: {
    readonly userId: string;
    readonly sessionId: string;
    readonly revision: number;
    readonly enabled: boolean;
  };
  readonly enabledMatch: readonly (SQL | undefined)[];
}): SQL | undefined {
  const { columns, binding, enabledMatch } = args;
  // A disable from a previous account or session must never disable a rebound installation.
  return and(
    binding.enabled
      ? undefined
      : and(
          eq(columns.userId, binding.userId),
          eq(columns.sessionId, binding.sessionId),
        ),
    or(
      lt(columns.revision, binding.revision),
      and(
        eq(columns.revision, binding.revision),
        eq(columns.userId, binding.userId),
        eq(columns.sessionId, binding.sessionId),
        ...(binding.enabled ? enabledMatch : []),
        eq(columns.enabled, binding.enabled),
      ),
    ),
  );
}

export const updateIosPushRegistration$ = command(
  async (
    { set },
    binding: {
      readonly installationId: string;
      readonly revision: number;
      readonly userId: string;
      readonly sessionId: string;
      readonly deviceToken: string;
      readonly environment: "production" | "sandbox";
      readonly enabled: boolean;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const registrations = await set(writeDb$)
      .insert(iosPushRegistrations)
      .values(binding)
      .onConflictDoUpdate({
        target: iosPushRegistrations.installationId,
        set: binding.enabled
          ? {
              ...binding,
              updatedAt: sql`now()`,
              // Re-registration after a background launch must retain this user's acknowledgement.
              badgeClearedRevision: sql`CASE
                WHEN ${iosPushRegistrations.userId} = ${binding.userId}
                  AND ${iosPushRegistrations.badgeClearedRevision} = ${iosPushRegistrations.revision}
                THEN ${binding.revision}::bigint
                ELSE NULL
              END`,
            }
          : {
              enabled: false,
              revision: binding.revision,
              updatedAt: sql`now()`,
            },
        setWhere: nativePushRegistrationConflictWhere({
          columns: iosPushRegistrations,
          binding,
          enabledMatch: [
            eq(iosPushRegistrations.deviceToken, binding.deviceToken),
            eq(iosPushRegistrations.environment, binding.environment),
          ],
        }),
      })
      .returning({ id: iosPushRegistrations.installationId });
    signal.throwIfAborted();
    return registrations.length > 0;
  },
);
