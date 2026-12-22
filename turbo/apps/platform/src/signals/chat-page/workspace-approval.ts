import {
  isSingleSelectEnumField,
  mcpElicitationFieldOptions,
  type McpElicitationPayload,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { command, computed, state } from "ccstate";

// Never infer grants from the tool name or cache choices from earlier calls.
export function createWorkspaceApproval(payload: McpElicitationPayload) {
  const persistentScopes = new Set([
    "ALLOW_RESOURCE_ALWAYS",
    "ALLOW_TOOL_ALWAYS",
    "ALLOW_AUDIENCE_ALWAYS",
    "ALLOW_OWNER_ALWAYS",
  ]);

  const { properties } = payload.requestedSchema;
  const field = properties.approval_choice;
  if (
    !field ||
    Object.keys(properties).length !== 1 ||
    !isSingleSelectEnumField(field)
  ) {
    return;
  }
  const options = mcpElicitationFieldOptions(field);
  if (!options) {
    return;
  }
  const allow = options.find((option) => {
    return option.value === "ALLOW_ONCE";
  });
  const deny = options.find((option) => {
    return option.value === "DENY_ONCE";
  });
  const persistent = options.filter((option) => {
    return persistentScopes.has(option.value);
  });
  if (!allow || !deny || persistent.length + 2 !== options.length) {
    return;
  }
  // Each challenge starts with one-time access regardless of option order
  // or schema default. Picking a scope does not submit an answer.
  const selected$ = state(allow.value);
  return {
    selection$: computed((get) => {
      return get(selected$);
    }),
    select$: command(({ set }, value: string) => {
      if (
        value === allow.value ||
        persistent.some((option) => {
          return option.value === value;
        })
      ) {
        set(selected$, value);
      }
    }),
    allow,
    deny,
    persistent,
    title: field.title,
    description: field.description,
  };
}

export type WorkspaceApproval = NonNullable<
  ReturnType<typeof createWorkspaceApproval>
>;
