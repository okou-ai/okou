import {
  buildGenerationTemplatePrompt,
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
  readonly explicit: LiveGenerationTemplate | null | undefined;
  readonly explicitTemplates?: readonly LiveGenerationTemplate[];
  readonly includeManagedImageInstructions: boolean;
  readonly hasCustomPresentation: boolean;
  readonly workflowAsSkills: boolean;
}): string {
  const options = {
    includeManagedImageInstructions: args.includeManagedImageInstructions,
    hasCustomPresentation: args.hasCustomPresentation,
    workflowAsSkills: args.workflowAsSkills,
  };
  const explicitTemplates = args.explicitTemplates ?? [];
  const built =
    explicitTemplates.length > 0
      ? buildGenerationTemplatesPrompt(explicitTemplates, options)
      : buildGenerationTemplatePrompt(args.explicit, options);
  return built.status === "resolved" ? built.prompt : "";
}
