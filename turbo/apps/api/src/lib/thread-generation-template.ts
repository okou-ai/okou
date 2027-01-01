import {
  buildGenerationTemplatesPrompt,
  type LiveGenerationTemplate,
} from "./generation-template-prompt";

/**
 * Resolve generation-template guidance for one message.
 *
 * One-shot only: the prompt is built from the selection attached to *this*
 * message and nothing else. There is no thread-level default: a follow-up
 * message that doesn't reattach a template has no guidance.
 */
export function resolveThreadGenerationTemplates(args: {
  readonly explicitTemplates: readonly LiveGenerationTemplate[];
  readonly includeManagedImageInstructions: boolean;
  readonly workflowAsSkills: boolean;
}): string {
  const built = buildGenerationTemplatesPrompt(args.explicitTemplates, {
    includeManagedImageInstructions: args.includeManagedImageInstructions,
    workflowAsSkills: args.workflowAsSkills,
  });
  return built.status === "resolved" ? built.prompt : "";
}
