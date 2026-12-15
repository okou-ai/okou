import { computed, type Computed } from "ccstate";
import type { ExecutionMemberMetadata } from "../execution-member-metadata.service";
import type { RunPrompt } from "../run-prompt-and-skills";

export function createUserPrompt(
  memberMetadata$: Computed<Promise<ExecutionMemberMetadata>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const member = await get(memberMetadata$);
    return {
      systemPromptVariables: {
        userIdentity: userIdentity(
          member.profile?.name,
          member.profile?.email,
          member.preferences?.timezone,
        ),
      },
      userPromptVariables: {},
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
