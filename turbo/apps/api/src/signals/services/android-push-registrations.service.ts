import { command } from "ccstate";
import { eq, sql } from "drizzle-orm";
import { androidPushRegistrations } from "@okouai/db/schema/android-push-registration";
import { writeDb$ } from "../external/db";
import { nativePushRegistrationConflictWhere } from "./ios-push-registrations.service";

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
        setWhere: nativePushRegistrationConflictWhere({
          columns: androidPushRegistrations,
          binding,
          enabledMatch: [
            eq(androidPushRegistrations.fcmToken, binding.fcmToken),
            eq(androidPushRegistrations.applicationId, binding.applicationId),
          ],
        }),
      })
      .returning({ id: androidPushRegistrations.installationId });
    signal.throwIfAborted();
    return registrations.length > 0;
  },
);
