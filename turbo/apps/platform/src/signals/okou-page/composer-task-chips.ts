import type { SocialImageChip } from "./composer-social-image.ts";
import {
  socialImageSelection,
  type SocialFormat,
} from "@okouai/core/social-image-templates";
import { createWebsiteExampleSignals } from "./composer-website-examples.ts";
import { createComposerHomeSignals } from "./composer-home.ts";
import { command, computed, state, type Command } from "ccstate";
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import type {
  ComposerTemplateAttachment,
  WorkflowComposerSignals,
} from "./tiptap-workflow-composer.ts";
import type { WorkflowRecommendationActions } from "./composer-workflow-recommendations.ts";
import type {
  ComposerCreateMode,
  ComposerCreateSignals,
} from "./composer-create.ts";
import { createComposerVisualizationSignals } from "./composer-visualization.ts";
import { customTemplateCatalog$ } from "./custom-template-library.ts";

export type ComposerTask =
  ComposerCreateMode | "workflow" | "website" | "visualization";
/** Presentation and Document build their own template rails. */
export type ComposerTemplateTask = "image" | "website";

/** General tasks do not resolve to a create mode. */
function isComposerGeneralTask(
  task: ComposerTask | null,
): task is "workflow" | "website" | "visualization" {
  return task === "workflow" || task === "website" || task === "visualization";
}

interface ComposerTemplateChoice {
  readonly template: GenerationTemplateRequest;
  readonly attachment: ComposerTemplateAttachment;
  readonly type?: GenerationTemplateRequest["type"];
}

function createTemplatePersistenceCommands(
  actions: WorkflowRecommendationActions,
  selectTemplate$: Command<
    void,
    [
      GenerationTemplateRequest,
      ComposerTemplateAttachment,
      GenerationTemplateRequest["type"]?,
    ]
  >,
) {
  const insertTemplateAndSave$ = command(
    async (
      { set },
      choice: Omit<ComposerTemplateChoice, "type">,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      set(actions.insertTemplate$, choice.template, choice.attachment);
      await set(actions.saveDraft$, signal);
    },
  );
  const selectTemplateAndSave$ = command(
    async ({ set }, choice: ComposerTemplateChoice, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(selectTemplate$, choice.template, choice.attachment, choice.type);
      await set(actions.saveDraft$, signal);
    },
  );
  return { insertTemplateAndSave$, selectTemplateAndSave$ };
}

function createSocialImageChoiceSignals(
  saveDraft$: WorkflowRecommendationActions["saveDraft$"],
) {
  const internalSocialChoices$ = state<
    ReadonlyMap<string, SocialImageChip["selection"]>
  >(new Map());
  const socialChoices$ = computed((get) => {
    return get(internalSocialChoices$);
  });
  const chooseSocialImageFormat$ = command(
    async (
      { set },
      chip: SocialImageChip,
      next: SocialFormat | null,
      signal: AbortSignal,
    ) => {
      set(chip.choose$, next);
      if (next) {
        const { design } = chip.selection;
        set(internalSocialChoices$, (previous) => {
          return new Map(previous).set(
            design.slug,
            socialImageSelection(design, next),
          );
        });
      }
      await set(saveDraft$, signal);
    },
  );
  return { socialChoices$, chooseSocialImageFormat$ };
}

export function createComposerTaskChipsSignals(
  create: ComposerCreateSignals,
  workflowActions: WorkflowRecommendationActions,
  editor: WorkflowComposerSignals["editor"],
) {
  const internalGeneralTask$ = state<
    "workflow" | "website" | "visualization" | null
  >(null);
  const visualization = createComposerVisualizationSignals();
  /** The task selected through a capability or slash panel. */
  const task$ = computed((get): ComposerTask | null => {
    return get(create.mode$) ?? get(internalGeneralTask$);
  });
  // Only a shelf that can display custom templates subscribes to the catalog.
  const customTemplates$ = computed(async (get) => {
    const task = get(task$);
    if (task !== "presentation" && task !== "image" && task !== "document") {
      return [];
    }
    return await get(customTemplateCatalog$);
  });
  const applyTask$ = command(({ set }, task: ComposerTask | null) => {
    set(home.show$);
    if (task === null || isComposerGeneralTask(task)) {
      set(internalGeneralTask$, task);
      set(create.setMode$, null, true);
      return;
    }
    set(internalGeneralTask$, null);
    set(create.selectCommand$, task);
  });
  const clearTask$ = command(({ set }) => {
    const clearedPrompt = set(workflowActions.clearPrompt$);
    set(applyTask$, null);
    return clearedPrompt;
  });
  /** Choosing the active task or clearing it removes the current intent. */
  const selectTask$ = command(({ get, set }, task: ComposerTask | null) => {
    const nextTask = get(task$) === task ? null : task;
    if (nextTask === null) {
      set(clearTask$);
      return;
    }
    set(applyTask$, nextTask);
  });
  /** Opens a task without toggling an already active intent off. */
  const openTask$ = command(({ get, set }, task: ComposerTask) => {
    set(home.show$);
    if (get(task$) === task) {
      return;
    }
    set(applyTask$, task);
  });
  const home = createComposerHomeSignals(
    task$,
    openTask$,
    clearTask$,
    workflowActions,
  );
  const selectTemplate$ = command(
    (
      { set },
      template: GenerationTemplateRequest,
      attachment: ComposerTemplateAttachment,
      type: GenerationTemplateRequest["type"] = template.type,
    ) => {
      // Insert before changing tasks, which moves the selection to the end.
      set(workflowActions.insertTemplate$, template, attachment);
      if (
        type === "presentation" ||
        type === "document" ||
        type === "illustration" ||
        type === "website" ||
        type === "workflow"
      ) {
        set(openTask$, type === "illustration" ? "image" : type);
      } else {
        set(applyTask$, null);
      }
    },
  );
  const selection$ = computed((get) => {
    return {
      task: get(task$),
      home: get(home.task$),
      menuRevision: get(home.menuRevision$),
      slides: get(create.presentationSlideCount$),
      format: get(create.presentationFormat$),
      visualizationRevision: get(visualization.revision$),
    };
  });
  const clearSubmittedTask$ = command(
    ({ get, set }, selection: ReturnType<typeof selection$.read>) => {
      if (
        get(selection$) !== selection ||
        (!selection.task && !selection.home)
      ) {
        return;
      }
      if (selection.task === "visualization") {
        set(visualization.clearIfUnchanged$, selection.visualizationRevision);
      }
      set(internalGeneralTask$, null);
      set(create.setMode$, null, false);
      set(home.show$);
    },
  );
  return {
    selection$,
    clearSubmittedTask$,
    home,
    task$,
    ...createSocialImageChoiceSignals(workflowActions.saveDraft$),
    customTemplates$,
    selectTask$,
    selectTemplate$,
    ...createTemplatePersistenceCommands(workflowActions, selectTemplate$),
    visualization,
    websiteExamples: createWebsiteExampleSignals(
      editor,
      workflowActions.insertTemplate$,
      home.useWebsiteExample$,
    ),
  };
}

export type ComposerTaskChipsSignals = ReturnType<
  typeof createComposerTaskChipsSignals
>;
