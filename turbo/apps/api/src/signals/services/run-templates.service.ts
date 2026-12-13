import {
  templateGuidanceBundleSchema,
  type StoredTemplateGuidanceBundle,
  type TemplateGuidanceBundle,
} from "@okouai/api-contracts/contracts/template-guidance-bundle";
import { USER_TEMPLATE_KINDS } from "@okouai/api-contracts/contracts/user-templates";
import { computed, type Computed } from "ccstate";
import { performance } from "node:perf_hooks";
import { enum as zEnum } from "zod";
import {
  resolveGenerationTemplatesGuidance,
  type LiveGenerationTemplate,
} from "../../lib/generation-template-prompt";
import {
  templateUsageIdentities,
  type TemplateUsageIdentity,
} from "../../lib/template-usage-identity";
import { now } from "../../lib/time";
import type { ApiDispatchTimingCollector } from "./api-dispatch-timing.service";
import { projectUserMessage } from "./chat-user-message.service";
import { selectedUserPresentationTemplateIds } from "./presentation-template-data.service";
import type { RunPrompt } from "./run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./thread-run-prompt/types";
import {
  selectedUserTemplateIds,
  type MountedUserTemplate,
} from "./user-template-data.service";
import { createRunTemplateSources } from "./run-template-sources.service";
import type { AgentRunContextSignals } from "./agent-run-context.signals";

const templateKindSchema = zEnum(USER_TEMPLATE_KINDS);

type PrefetchedTemplates = Pick<
  AgentRunContextSignals,
  | "requestTemplateInputId$"
  | "requestTemplateSources$"
  | "executionPackageSources$"
>;

export type RunTemplatesResult =
  | (RunPrompt & {
      readonly templateGuidanceBundles: StoredTemplateGuidanceBundle[];
      readonly templateUsageIdentities: readonly TemplateUsageIdentity[];
    })
  | {
      readonly error: {
        readonly code: string;
        readonly message: string;
      };
    };

type RunTemplateGuidanceResult =
  | {
      readonly templateGuidanceBundles: StoredTemplateGuidanceBundle[];
      readonly templateUsageIdentities: readonly TemplateUsageIdentity[];
      readonly renderPrompt: () => string;
    }
  | Extract<RunTemplatesResult, { readonly error: unknown }>;

export function createRunTemplates(
  event$: Parameters<typeof createRunTemplateGuidance>[0],
  orgId$: Parameters<typeof createRunTemplateGuidance>[1],
  disabledPaidTools$: Parameters<typeof createRunTemplateGuidance>[2],
  dispatchTiming$: Computed<ApiDispatchTimingCollector>,
  prefetched?: PrefetchedTemplates,
) {
  const guidance = createRunTemplateGuidance(
    event$,
    orgId$,
    disabledPaidTools$,
    dispatchTiming$,
    prefetched,
  );
  const templates$ = computed(async (get): Promise<RunTemplatesResult> => {
    const startedAt = performance.now();
    const prepared = await get(guidance.guidance$);
    if ("error" in prepared) {
      return prepared;
    }
    const templates = {
      templateUsageIdentities: prepared.templateUsageIdentities,
      templateGuidanceBundles: prepared.templateGuidanceBundles,
      systemPromptVariables: {},
      userPromptVariables: {
        generationTemplatePrompt: prepared.renderPrompt(),
      },
    };
    get(dispatchTiming$).recordDuration(
      "api_dispatch_prepare_prompt_templates",
      "nested",
      performance.now() - startedAt,
      now(),
    );
    return templates;
  });
  return { sources$: guidance.sources$, templates$ };
}

function createSelectedTemplateSources(
  event$: Computed<Promise<{ readonly id?: string } | null>>,
  currentSources$: ReturnType<typeof createRunTemplateSources>,
  dispatchTiming$: Computed<ApiDispatchTimingCollector>,
  prefetched: PrefetchedTemplates | undefined,
) {
  return computed(async (get) => {
    const event = await get(event$);
    const fromRequest =
      prefetched &&
      event?.id !== undefined &&
      event.id === (await get(prefetched.requestTemplateInputId$));
    const sources = fromRequest
      ? await get(prefetched.requestTemplateSources$)
      : await get(currentSources$);
    get(dispatchTiming$).recordDuration(
      "api_dispatch_prepare_prompt_template_query",
      "nested",
      sources.query?.durationMs ?? 0,
      sources.query?.finishedAt ?? now(),
      {
        prompt_template_source: fromRequest
          ? "request_prefetch"
          : "picked_input",
        prompt_template_query: sources.query?.kind ?? "none",
      },
    );
    return sources;
  });
}

function createRunTemplateGuidance(
  event$: Computed<
    Promise<
      | (Pick<PickedThreadInputEvent, "userId" | "userMessage"> & {
          readonly id?: string;
        })
      | null
    >
  >,
  orgId$: Computed<Promise<string>>,
  disabledPaidTools$: Computed<Promise<readonly string[]>>,
  dispatchTiming$: Computed<ApiDispatchTimingCollector>,
  prefetched?: PrefetchedTemplates,
) {
  const selection$ = computed(async (get) => {
    const event = await get(event$);
    if (!event) {
      return null;
    }
    if (!event.userMessage) {
      throw new Error("Queued input event is missing userMessage");
    }
    return {
      userId: event.userId,
      templates: projectUserMessage(event.userMessage).templates,
    };
  });
  const sourceInput$ = computed(async (get) => {
    const [selection, orgId] = await Promise.all([
      get(selection$),
      get(orgId$),
    ]);
    return selection
      ? {
          userId: selection.userId,
          orgId,
          presentationIds: selectedUserPresentationTemplateIds(
            selection.templates,
          ),
          userTemplateIds: selectedUserTemplateIds(selection.templates),
        }
      : null;
  });
  const currentSources$ = createRunTemplateSources(sourceInput$, prefetched);
  const sources$ = createSelectedTemplateSources(
    event$,
    currentSources$,
    dispatchTiming$,
    prefetched,
  );
  const presentations$ = computed(async (get) => {
    const [selection, { presentations: rows }] = await Promise.all([
      get(selection$),
      get(sources$),
    ]);
    const ids = selectedUserPresentationTemplateIds(selection?.templates ?? []);
    const accessible = new Map(
      rows.map((row) => {
        return [row.id, row];
      }),
    );
    return ids.flatMap((id) => {
      const row = accessible.get(id);
      return row
        ? [
            {
              templateId: id,
              guidanceBundle: templateGuidanceBundleSchema.parse(
                row.guidanceBundle,
              ),
            },
          ]
        : [];
    });
  });
  const mounted$ = computed(async (get) => {
    const [selection, { mounted: rows }] = await Promise.all([
      get(selection$),
      get(sources$),
    ]);
    const ids = selectedUserTemplateIds(selection?.templates ?? []);
    const kinds = new Map(
      rows.map((row) => {
        return [row.id, row];
      }),
    );
    return ids.flatMap((id) => {
      const row = kinds.get(id);
      return row === undefined
        ? []
        : [
            {
              templateId: id,
              kind: templateKindSchema.parse(row.kind),
              guidanceBundle: templateGuidanceBundleSchema.parse(
                row.guidanceBundle,
              ),
            },
          ];
    });
  });
  const guidance$ = computed(
    async (get): Promise<RunTemplateGuidanceResult> => {
      const [selection, presentations, mounted, disabledPaidTools] =
        await Promise.all([
          get(selection$),
          get(presentations$),
          get(mounted$),
          get(disabledPaidTools$),
        ]);
      return buildRunTemplateGuidance({
        templates: selection?.templates ?? [],
        presentations,
        mounted,
        disabledPaidTools,
      });
    },
  );
  return { sources$, guidance$ };
}

function buildRunTemplateGuidance(args: {
  readonly templates: readonly LiveGenerationTemplate[];
  readonly presentations: readonly {
    readonly templateId: string;
    readonly guidanceBundle: TemplateGuidanceBundle;
  }[];
  readonly mounted: readonly (MountedUserTemplate & {
    readonly guidanceBundle: TemplateGuidanceBundle;
  })[];
  readonly disabledPaidTools: readonly string[];
}): RunTemplateGuidanceResult {
  const { templates, presentations, mounted, disabledPaidTools } = args;
  const guidance = resolveGenerationTemplatesGuidance(templates, {
    mountedUserPresentationTemplateIds: presentations.map((row) => {
      return row.templateId;
    }),
    mountedUserTemplates: mounted,
    includeManagedImageInstructions:
      !disabledPaidTools.includes("image-generation"),
  });
  if (guidance.status === "invalid") {
    return { error: { code: "BAD_REQUEST", message: guidance.message } };
  }
  const templateGuidanceBundles: StoredTemplateGuidanceBundle[] = [
    ...presentations.map((row) => {
      return {
        ownerKind: "presentation-template" as const,
        templateId: row.templateId,
        ...row.guidanceBundle,
      };
    }),
    ...mounted.map((row) => {
      return {
        ownerKind: "user-template" as const,
        templateId: row.templateId,
        ...row.guidanceBundle,
      };
    }),
  ];
  return {
    templateUsageIdentities: templateUsageIdentities(templates, mounted),
    renderPrompt: guidance.render,
    templateGuidanceBundles,
  };
}
