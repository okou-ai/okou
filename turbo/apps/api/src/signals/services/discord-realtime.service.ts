import { command } from "ccstate";
import {
  publishMemberSignal$,
  type RealtimeMember,
} from "../external/realtime";

/** A DM preference can change the active binding in more than one workspace. */
export const publishDiscordChanged$ = command(
  async ({ set }, members: readonly RealtimeMember[]): Promise<void> => {
    for (const member of members) {
      await set(publishMemberSignal$, member, "discord:changed");
    }
  },
);
