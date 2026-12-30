export const CREATE_WORKFLOW_WITH_CHAT_PROMPT =
  "Help me create a workflow. Run okou workflow guide, then ask what I want it to do and whether to automate it. Only add an automation if I request one.";
export function createWorkflowChatPrompt(asSkills: boolean): string {
  return asSkills
    ? "Help me create a skill. Run okou workflow guide, then ask what I want it to do and whether to automate it. Only add an automation if I request one."
    : CREATE_WORKFLOW_WITH_CHAT_PROMPT;
}

export function createAutomationChatPrompt(asSkills: boolean): string {
  return asSkills
    ? "Help me create an automation. Run okou workflow guide, then ask me what the skill should do and when it should run before creating the skill and automation."
    : "Help me create a workflow automation. Run okou workflow guide, then ask me for the desired outcome, automation, and action before creating the workflow and automation.";
}

/** The automation request with how often it should run already given. */
export function scheduledAutomationChatPrompt(
  cadence: string,
  asSkills: boolean,
): string {
  if (asSkills) {
    return `Help me create an automation that runs ${cadence}. Run okou workflow guide, then ask me for the desired outcome and action before creating the skill and automation.`;
  }
  return `Help me create a workflow automation that runs ${cadence}. Run okou workflow guide, then ask me for the desired outcome and action before creating the workflow and automation.`;
}
