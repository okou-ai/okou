import type { Command } from "commander";
import { workflowAsSkills } from "./okou-env";

// One CLI process serves one Run. Only use these words in Okou-authored prose.
export const workflowTerms = workflowAsSkills()
  ? {
      command: "skill",
      label: "Skill",
      noun: "Skill",
      automationLabel: "Automation",
      automation: "Automation",
      anAutomation: "an Automation",
    }
  : {
      command: "workflow",
      label: "Workflow",
      noun: "workflow",
      automationLabel: "Workflow automation",
      automation: "workflow automation",
      anAutomation: "a workflow automation",
    };

// Machine-readable fields and the automation identity label are selected by
// the spelling the caller used, even during a workspace rollout or rollback.
export function invokedAsSkill(command: Command): boolean {
  let root = command;
  while (root.parent) {
    root = root.parent;
  }
  return root.args[0] === "skill";
}
