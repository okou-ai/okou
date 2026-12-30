import { workflowAsSkills } from "./okou-env";

// One CLI process serves one Run. Only use these words in Okou-authored prose.
export const workflowTerms = workflowAsSkills()
  ? {
      label: "Skill",
      noun: "Skill",
      automationLabel: "Automation",
      automation: "Automation",
      anAutomation: "an Automation",
    }
  : {
      label: "Workflow",
      noun: "workflow",
      automationLabel: "Workflow automation",
      automation: "workflow automation",
      anAutomation: "a workflow automation",
    };
