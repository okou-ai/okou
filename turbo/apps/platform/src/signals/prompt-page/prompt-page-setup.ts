import {
  loadMarketingHandoff$,
  createMarketingHandoffDraft$,
  finishMarketingHandoff$,
} from "./marketing-handoff.ts";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { command } from "ccstate";
import {
  builtinTemplateCatalog$,
  type BuiltinTemplateCatalog,
} from "../external/builtin-template-catalog.ts";
import { findUserModel, userModels$ } from "../external/user-models.ts";
import type { MarketingHandoffManifest } from "@okouai/api-contracts/contracts/marketing-handoffs";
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
  return {
    titleSnapshot: presentationTemplate.title,
    template: {
      type: "presentation",
      selection: {
        templateId: presentationTemplate.templateId,
        colorSystemId: presentationTemplate.colorSystemId,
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

function promptRequestContent(
  params: URLSearchParams,
  manifest?: MarketingHandoffManifest,
) {
  if (manifest) {
    const prompt = manifest.prompt.trim();
    return {
      prompt,
      requestedModel: manifest.options.model,
      template: manifest.options.template ?? null,
      hasContent: Boolean(prompt) || manifest.files.length > 0,
    };
  }
  const prompt = params.get("prompt")?.trim();
  return {
    prompt,
    requestedModel: params.get("model")?.trim(),
    template: params.get("template")?.trim() ?? null,
    hasContent: Boolean(prompt),
  };
}

/**
 * Lightweight prompt deep-link endpoint.
 *
 * This replaces the use-case-only `/onboarding?prompt=...` path once the
 * workspace already exists: consume the prompt exactly like the
 * onboarding "Try It" action and route into the new optimistic chat thread.
 */
function resolvePromptModelSelection(
  models: Parameters<typeof findUserModel>[0],
  requestedModel: string | null,
): {
  selectedModel: string | null;
  modelSettings: Record<string, never>;
} | null {
  if (!requestedModel) {
    return null;
  }
  const matched = findUserModel(models, requestedModel);
  if (!matched) {
    return null;
  }
  return {
    selectedModel: isAutoSelectedModel(matched.id) ? null : matched.id,
    modelSettings: {},
  };
}

export const setupPromptPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.chat.promptDocumentTitle;
      }),
    );

    const params = get(searchParams$);
    const handoff = await set(loadMarketingHandoff$, signal);
    signal.throwIfAborted();
    if (params.get("handoff") && !handoff) {
      set(detachedNavigateTo$, "/", {
        searchParams: get(searchParams$),
        replace: true,
      });
      return;
    }
    const { prompt, requestedModel, template, hasContent } =
      promptRequestContent(params, handoff?.manifest);
    let resolvedGenerationTemplate: ResolvedGenerationTemplate | undefined;
    if (templateIdFromSearchParam(template)) {
      const builtinTemplates = await get(builtinTemplateCatalog$);
      signal.throwIfAborted();
      resolvedGenerationTemplate = generationTemplateFromSearchParam(
        template,
        builtinTemplates,
      );
    }
    // A link naming a template the App no longer offers (for example a retired
    // video style) keeps its brief as an editable draft instead of running it.
    const unresolvedTemplate =
      Boolean(template) && resolvedGenerationTemplate === undefined;
    if (!hasContent || unresolvedTemplate) {
      set(detachedNavigateTo$, "/", {
        replace: true,
        searchParams: handoff
          ? new URLSearchParams({ handoff: handoff.hash })
          : new URLSearchParams(prompt ? { prompt } : {}),
      });
      return;
    }

    const models = await get(userModels$);
    signal.throwIfAborted();
    const modelSelection = resolvePromptModelSelection(
      models,
      requestedModel ?? null,
    );

    const cleaned = new URLSearchParams(params);
    cleaned.delete("prompt");
    cleaned.delete("handoff");
    cleaned.delete("model");
    cleaned.delete("template");
    cleaned.delete("connector");
    const draft = handoff
      ? await set(createMarketingHandoffDraft$, handoff.hash, signal)
      : undefined;
    signal.throwIfAborted();
    if (handoff && !draft) {
      set(detachedNavigateTo$, "/", {
        searchParams: get(searchParams$),
        replace: true,
      });
      return;
    }
    const rootSignal = get(rootSignal$);
    await set(
      sendNewThread$,
      {
        prompt: prompt ?? "",
        ...(draft ? { draft, preserveWorkspaceDraft: true } : {}),
        ...(handoff
          ? {
              onOptimisticSend: () => {
                // The durable optimistic event now owns the imported attachments.
                set(finishMarketingHandoff$, handoff);
              },
            }
          : {}),
        modelSelection,
        generationTemplate: resolvedGenerationTemplate?.template,
        generationTemplateTitleSnapshot:
          resolvedGenerationTemplate?.titleSnapshot,
        computerUseHostId: null,
        routeSearchParams: cleaned,
      },
      rootSignal,
    );
  },
);
