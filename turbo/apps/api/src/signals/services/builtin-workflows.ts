import {
  officialWorkflowArchivedSnapshotSchema,
  type OfficialWorkflowArchivedSnapshot,
} from "@okouai/api-contracts/contracts/official-workflow-catalog";
import {
  MORNING_BRIEF_OFFICIAL_DEFINITION_NAME,
  INTERNAL_TEST_MORNING_BRIEF_DEFINITION_NAME,
} from "@okouai/api-contracts/contracts/morning-brief-preference";
import {
  MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY,
  PROACTIVE_LEARNING_BLUEPRINT_KEY,
  PROACTIVE_LEARNING_DEFINITION_NAME,
  PROACTIVE_SUGGESTIONS_BLUEPRINT_KEY,
  PROACTIVE_SUGGESTIONS_DEFINITION_NAME,
} from "../../lib/proactive-constants";
import {
  MORNING_BRIEF_INSTRUCTION,
  PROACTIVE_SUGGESTIONS_INSTRUCTION,
} from "./proactive-task-instructions";
import { PROACTIVE_LEARNING_INSTRUCTION } from "./proactive-nightly-instructions";

const LEGACY_BUILTIN_WORKFLOWS = Object.freeze([
  {
    name: PROACTIVE_LEARNING_DEFINITION_NAME,
    displayName: "Proactive Learning",
    description:
      "Update your user profile overnight with your role, responsibilities, goals and working preferences.",
    blueprintKey: PROACTIVE_LEARNING_BLUEPRINT_KEY,
    prompt: PROACTIVE_LEARNING_INSTRUCTION,
  },
  {
    name: PROACTIVE_SUGGESTIONS_DEFINITION_NAME,
    displayName: "Proactive Suggestions",
    description:
      "Check connected sources hourly and maintain useful next steps on your home page.",
    blueprintKey: PROACTIVE_SUGGESTIONS_BLUEPRINT_KEY,
    prompt: PROACTIVE_SUGGESTIONS_INSTRUCTION,
  },
  {
    name: MORNING_BRIEF_OFFICIAL_DEFINITION_NAME,
    displayName: "Morning Brief",
    description:
      "Summarize today's email, GitHub, calendar, connected Slack activity from the past 24 hours, and recent Chat priorities.",
    blueprintKey: MORNING_BRIEF_OFFICIAL_BLUEPRINT_KEY,
    prompt: MORNING_BRIEF_INSTRUCTION,
  },
]);

export function builtInWorkflow(name: string | null) {
  // An existing legacy installation or queued event may still carry this name.
  const canonicalName =
    name === INTERNAL_TEST_MORNING_BRIEF_DEFINITION_NAME
      ? MORNING_BRIEF_OFFICIAL_DEFINITION_NAME
      : name;
  return LEGACY_BUILTIN_WORKFLOWS.find((workflow) => {
    return workflow.name === canonicalName;
  });
}

/** Compatibility representation of the single built-in cron in API responses and installation records. */
export function builtinCronBindings(cronExpression: string) {
  return [{ key: "cron", value: cronExpression }];
}

/** Built-ins use deployed code. Historical installations own their last readable snapshot. */
export function installedOfficialWorkflow(source: {
  readonly officialDefinitionName: string | null;
  readonly archivedOfficialSnapshot: OfficialWorkflowArchivedSnapshot | null;
}) {
  const builtin =
    source.archivedOfficialSnapshot === null
      ? builtInWorkflow(source.officialDefinitionName)
      : undefined;
  if (builtin) {
    return {
      lifecycle: "retired" as const,
      workflow: {
        displayName: builtin.displayName,
        description: builtin.description,
        instruction: "",
        files: [],
      },
      exportInstruction: builtin.prompt,
    };
  }
  if (source.archivedOfficialSnapshot === null) {
    return null;
  }
  const snapshot = officialWorkflowArchivedSnapshotSchema.parse(
    source.archivedOfficialSnapshot,
  );
  if (snapshot.revision.definition.name !== source.officialDefinitionName) {
    throw new Error(
      "Archived Official Workflow does not match its installation",
    );
  }
  const { workflow } = snapshot.revision.definition;
  return {
    lifecycle: snapshot.lifecycle,
    workflow,
    exportInstruction: workflow.instruction,
  };
}
