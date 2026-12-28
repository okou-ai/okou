export const CREATE_WORKFLOW_WITH_CHAT_PROMPT =
  "Help me create a skill. Run okou workflow guide, then ask what I want it to do and whether to automate it. Only add an automation if I request one.";

export const CREATE_AUTOMATION_CHAT_PROMPT =
  "Help me create an automation. Run okou workflow guide, then ask me what the skill should do and when it should run before creating the skill and automation.";

/** The automation request with how often it should run already given. */
export function scheduledAutomationChatPrompt(cadence: string): string {
  return `Help me create an automation that runs ${cadence}. Run okou workflow guide, then ask me for the desired outcome and action before creating the skill and automation.`;
}
