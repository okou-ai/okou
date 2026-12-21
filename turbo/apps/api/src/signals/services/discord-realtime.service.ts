import { publishMemberSignal, type RealtimeMember } from "../external/realtime";

/** A DM preference can change the active binding in more than one workspace. */
export async function publishDiscordChanged(
  members: readonly RealtimeMember[],
): Promise<void> {
  for (const member of members) {
    await publishMemberSignal(member, "discord:changed");
  }
}
