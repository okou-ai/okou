import { computed, type Computed } from "ccstate";
import type { ExecutionMemberMetadata } from "../execution-member-metadata.service";
import type { RunPrompt } from "../run-prompt-and-skills";
import { buyerPersonaGuidance } from "./buyer-persona";
import type { PickedThreadInputEvent } from "./types";

export function createUserPrompt(
  memberMetadata$: Computed<Promise<ExecutionMemberMetadata>>,
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const [member, event] = await Promise.all([
      get(memberMetadata$),
      get(pickedEvent$),
    ]);
    return {
      systemPromptVariables: {
        userIdentity: userIdentity(
          member.profile?.name,
          member.profile?.email,
          member.preferences?.timezone,
        ),
      },
      userPromptVariables: { buyerPersona: buyerPersonaGuidance(event) },
    };
  });
}

export function userIdentity(
  name: string | null | undefined,
  email: string | null | undefined,
  timezone: string | null | undefined,
) {
  const lines = ["# Current User Info"];
  if (name) {
    lines.push(`Name: ${name}`);
  }
  if (email) {
    lines.push(`Email: ${email}`);
  }
  lines.push(`Timezone: ${timezone ?? "UTC"}`);
  return lines.join("\n");
}
