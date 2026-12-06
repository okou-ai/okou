import { command } from "ccstate";
import { and, eq, lt, or, sql } from "drizzle-orm";
import { androidPushRegistrations } from "@okouai/db/schema/android-push-registration";
import { writeDb$ } from "../external/db";

export const updateAndroidPushRegistration$ = command(
  async (
    { set },
    binding: {
      readonly installationId: string;
      readonly revision: number;
      readonly userId: string;
      readonly sessionId: string;
      readonly fcmToken: string;
      readonly applicationId: "ai.okou.android" | "ai.okou.android.debug";
      readonly enabled: boolean;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const registrations = await set(writeDb$)
      .insert(androidPushRegistrations)
      .values(binding)
      .onConflictDoUpdate({
        target: androidPushRegistrations.installationId,
        set: binding.enabled
          ? {
              ...binding,
              updatedAt: sql`now()`,
            }
          : {
              enabled: false,
              revision: binding.revision,
              updatedAt: sql`now()`,
            },
        // A disable from a previous account or session must never disable a rebound installation.
        setWhere: and(
          binding.enabled
            ? undefined
            : and(
                eq(androidPushRegistrations.userId, binding.userId),
                eq(androidPushRegistrations.sessionId, binding.sessionId),
              ),
          or(
            lt(androidPushRegistrations.revision, binding.revision),
            and(
              eq(androidPushRegistrations.revision, binding.revision),
              eq(androidPushRegistrations.userId, binding.userId),
              eq(androidPushRegistrations.sessionId, binding.sessionId),
              binding.enabled
                ? eq(androidPushRegistrations.fcmToken, binding.fcmToken)
                : undefined,
              binding.enabled
                ? eq(
                    androidPushRegistrations.applicationId,
                    binding.applicationId,
                  )
                : undefined,
              eq(androidPushRegistrations.enabled, binding.enabled),
            ),
          ),
        ),
      })
      .returning({ id: androidPushRegistrations.installationId });
    signal.throwIfAborted();
    return registrations.length > 0;
  },
);
