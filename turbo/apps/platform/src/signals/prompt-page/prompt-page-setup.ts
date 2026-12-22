import { christmasTask } from "../christmas-link.ts";
import { discardRetiredTaskLink$ } from "./retired-task-link.ts";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { command } from "ccstate";
import {
  builtinTemplateCatalog$,
  type BuiltinTemplateCatalog,
} from "../external/builtin-template-catalog.ts";
import type { GenerationTemplateRequest } from "@okouai/api-contracts/contracts/chat-threads";
import { i18n } from "../../i18n/index.ts";
import { sendNewThread$ } from "../chat-page/optimistic-chat-thread-page.ts";
import { updateDocumentTitle$ } from "../document-title.ts";

import { rootSignal$ } from "../root-signal.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";

interface ResolvedGenerationTemplate {
  readonly template: GenerationTemplateRequest;
  readonly titleSnapshot: string;
}

function templateIdFromSearchParam(
  template: string | null,
): string | undefined {
  const id = template?.trim();
  if (!id) {
    return undefined;
  }
  return id;
}

function websiteGenerationTemplateFromId(
  id: string,
  catalog: BuiltinTemplateCatalog,
): ResolvedGenerationTemplate | undefined {
  const websiteTemplate = catalog.findWebsite(id);
  if (!websiteTemplate) {
    return undefined;
  }
  return {
    titleSnapshot: websiteTemplate.title,
    template: {
      type: "website",
      selection: {
        websiteTemplateId: websiteTemplate.id,
      },
    },
  };
}

function presentationGenerationTemplateFromId(
  id: string,
  catalog: BuiltinTemplateCatalog,
): ResolvedGenerationTemplate | undefined {
  const presentationTemplateId = id.replace(/^presentation-template:/, "");
  const presentationTemplate = catalog.presentations.find((item) => {
    return (
      item.slug === presentationTemplateId ||
      item.templateId === id ||
      item.templateId === presentationTemplateId
    );
  });
  if (!presentationTemplate) {
    return undefined;
  }
  const hasThemes =
    Object.keys(presentationTemplate.cardPreviewImagesByTheme).length > 0;
  return {
    titleSnapshot: presentationTemplate.title,
    template: {
      type: "presentation",
      selection: {
        templateId: presentationTemplate.templateId,
        ...(hasThemes
          ? { colorSystemId: presentationTemplate.colorSystemId }
          : {}),
        previewUrl: presentationTemplate.embedUrl,
      },
    },
  };
}

function illustrationGenerationTemplateFromId(
  id: string,
  catalog: BuiltinTemplateCatalog,
): ResolvedGenerationTemplate | undefined {
  const illustrationTemplateId = id
    .replace(/^illustration-template:/, "")
    .replace(/^image-template:/, "");
  const illustrationTemplate = catalog.illustrations.find((item) => {
    return (
      item.slug === illustrationTemplateId ||
      item.illustrationStyleId === id ||
      item.illustrationStyleId === illustrationTemplateId
    );
  });
  if (!illustrationTemplate) {
    return undefined;
  }
  return {
    titleSnapshot: illustrationTemplate.title,
    template: {
      type: "illustration",
      selection: {
        illustrationStyleId: illustrationTemplate.illustrationStyleId,
      },
    },
  };
}

const generationTemplateParsers = [
  websiteGenerationTemplateFromId,
  presentationGenerationTemplateFromId,
  illustrationGenerationTemplateFromId,
] as const;

function generationTemplateFromSearchParam(
  template: string | null,
  catalog: BuiltinTemplateCatalog,
): ResolvedGenerationTemplate | undefined {
  const id = templateIdFromSearchParam(template);
  if (!id) {
    return undefined;
  }
  for (const parse of generationTemplateParsers) {
    const resolved = parse(id, catalog);
    if (resolved) {
      return resolved;
    }
  }
  return undefined;
}

/**
 * Lightweight prompt deep-link endpoint.
 *
 * This replaces the use-case-only `/onboarding?prompt=...` path once the
 * workspace already exists: consume the prompt exactly like the
 * onboarding "Try It" action and route into the new optimistic chat thread.
 */
export function promptModelSelectionFromParam(
  requestedModel: string | null | undefined,
): {
  selectedModel: string | null;
  modelSettings: Record<string, never>;
} | null {
  const normalized = requestedModel?.trim();
  if (!normalized) {
    return null;
  }
  return {
    selectedModel: isAutoSelectedModel(normalized) ? null : normalized,
    modelSettings: {},
  };
}

export const resolvePromptGenerationTemplate$ = command(
  async ({ get }, template: string | null, signal: AbortSignal) => {
    if (!templateIdFromSearchParam(template)) {
      return undefined;
    }
    const catalog = await get(builtinTemplateCatalog$);
    signal.throwIfAborted();
    return generationTemplateFromSearchParam(template, catalog);
  },
);

export const setupPromptPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.chat.promptDocumentTitle;
      }),
    );

    set(discardRetiredTaskLink$);
    const params = get(searchParams$);
    if (params.has("christmasTask")) {
      const task = christmasTask(params);
      set(detachedNavigateTo$, "/holiday/tree", {
        searchParams: task
          ? new URLSearchParams({ christmasTask: String(task) })
          : new URLSearchParams(),
        replace: true,
      });
      return;
    }
    const prompt = params.get("prompt")?.trim();
    const requestedModel = params.get("model")?.trim();
    const template = params.get("template")?.trim() ?? null;
    const resolvedGenerationTemplate = await set(
      resolvePromptGenerationTemplate$,
      template,
      signal,
    );
    // A link naming a template the App no longer offers (for example a retired
    // video style) keeps its brief as an editable draft instead of running it.
    const unresolvedTemplate =
      Boolean(template) && resolvedGenerationTemplate === undefined;
    if (!prompt || unresolvedTemplate) {
      set(detachedNavigateTo$, "/", {
        replace: true,
        searchParams: new URLSearchParams(prompt ? { prompt } : {}),
      });
      return;
    }

    const modelSelection = promptModelSelectionFromParam(requestedModel);

    const cleaned = new URLSearchParams(params);
    cleaned.delete("prompt");
    cleaned.delete("model");
    cleaned.delete("template");
    cleaned.delete("connector");
    const rootSignal = get(rootSignal$);
    await set(
      sendNewThread$,
      {
        prompt,
        modelSelection,
        generationTemplate: resolvedGenerationTemplate?.template,
        generationTemplateTitleSnapshot:
          resolvedGenerationTemplate?.titleSnapshot,
        routeSearchParams: cleaned,
      },
      rootSignal,
    );
  },
);
