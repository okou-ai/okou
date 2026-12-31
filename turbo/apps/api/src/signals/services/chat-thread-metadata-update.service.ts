import { db$ } from "../external/db";
import { isPlatformTaskThread$ } from "./platform-task-thread.service";
import { AUTO_SELECTED_MODEL } from "@okouai/core/auto-run-model";
import { badRequestMessage } from "../../lib/error";

import {
  modelSettingsSchema,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  codexServiceTierSchema,
  type CodexServiceTier,
} from "@okouai/api-contracts/contracts/chat-run-options";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, sql } from "drizzle-orm";
import {
  commitClientThreadUpdate$,
  metadataModelSettingsPatchSql,
} from "./chat-thread-metadata-write-plan";
import { nowDate } from "../../lib/time";

import { resolveChatModelSettings } from "./chat-reasoning-effort.service";
import {
  loadModelRouting$,
  pinSupportsServiceTier,
  resolveModelSelectionPin,
} from "./model-selection.service";
import { chatThreadOrganizationPredicate } from "./chat-thread-organization.service";
import { command } from "ccstate";
import { settle } from "../utils";

interface Principal {
  readonly userId: string;
  readonly orgId: string;
}

interface TitleMetadataUpdateArgs {
  readonly principal: Principal;
  readonly threadId: string;
  readonly patch: { readonly title: string };
  readonly eventId?: string;
}

interface ModelMetadataUpdateArgs {
  readonly expectedModelState?: {
    readonly selectedModel: string;
    readonly updatedAt: string;
  };
  readonly principal: Principal;
  readonly threadId: string;
  readonly patch: {
    readonly model: string | null;
    readonly reasoningEffort?: ReasoningEffort;
  };
  readonly codexServiceTier:
    | { readonly kind: "preserve" }
    | { readonly kind: "set"; readonly value: CodexServiceTier | null };
  readonly eventIds?: {
    readonly model?: string;
    readonly serviceTier?: string;
  };
}

type ChatThreadMetadataUpdateArgs =
  TitleMetadataUpdateArgs | ModelMetadataUpdateArgs;

type ChatThreadMetadataUpdateResult =
  | { readonly kind: "ok" }
  | { readonly kind: "not_found" }
  | {
      readonly kind: "response";
      readonly response: { readonly status: number; readonly body: unknown };
    };

const currentSelection = Object.freeze({
  modelSettings: chatThreads.modelSettings,
  codexServiceTier: chatThreads.codexServiceTier,
});

function threadCondition(args: {
  readonly principal: Principal;
  readonly threadId: string;
  readonly expectedModelState?: {
    readonly selectedModel: string;
    readonly updatedAt: string;
  };
}) {
  return and(
    eq(chatThreads.id, args.threadId),
    eq(chatThreads.userId, args.principal.userId),
    chatThreadOrganizationPredicate(args.principal.orgId),
    args.expectedModelState
      ? and(
          eq(chatThreads.selectedModel, args.expectedModelState.selectedModel),
          sql`${chatThreads.updatedAt} = ${args.expectedModelState.updatedAt}::timestamp`,
        )
      : undefined,
  );
}

function clientUpdateResult(
  result: boolean | "conflict",
): ChatThreadMetadataUpdateResult {
  if (result === "conflict") {
    return {
      kind: "response",
      response: badRequestMessage("Thread event ID is already in use"),
    };
  }
  return result ? { kind: "ok" } : { kind: "not_found" };
}

const commitMetadata$ = command(
  async (
    { get, set },
    args: ModelMetadataUpdateArgs,
    signal: AbortSignal,
  ): Promise<ChatThreadMetadataUpdateResult> => {
    signal.throwIfAborted();
    const [[current], routing] = await Promise.all([
      get(db$)
        .select(currentSelection)
        .from(chatThreads)
        .where(threadCondition(args))
        .limit(1),
      settle(
        set(
          loadModelRouting$,
          { ...args.principal, model: args.patch.model },
          signal,
        ),
        signal,
      ),
    ]);
    signal.throwIfAborted();
    // Check ownership before returning any model error.
    if (!current) {
      return { kind: "not_found" };
    }
    if (!routing.ok) {
      throw routing.error;
    }
    const { catalog } = routing.value;
    const pin = resolveModelSelectionPin(
      routing.value,
      args.patch.model,
      "configure",
    );
    if ("status" in pin) {
      return { kind: "response", response: pin };
    }
    if (
      args.patch.model !== null &&
      args.patch.model !== AUTO_SELECTED_MODEL &&
      (await set(
        isPlatformTaskThread$,
        {
          threadId: args.threadId,
          orgId: args.principal.orgId,
          userId: args.principal.userId,
        },
        signal,
      ))
    ) {
      return {
        kind: "response",
        response: badRequestMessage("Platform task threads use Okou"),
      };
    }
    const columns = resolveChatModelSettings({
      catalog,
      pin,
      codexServiceTier:
        args.codexServiceTier.kind === "preserve"
          ? current.codexServiceTier
          : args.codexServiceTier.value,
      modelSettings: modelSettingsSchema.parse(current.modelSettings),
      requested: args.patch.reasoningEffort,
    });
    if ("status" in columns) {
      return { kind: "response", response: columns };
    }
    // Preserve a concurrent tier change only when the destination supports it.
    const preservedTierGuard =
      args.codexServiceTier.kind === "preserve"
        ? and(
            ...codexServiceTierSchema.options.map((tier) => {
              return pinSupportsServiceTier(catalog, pin, tier)
                ? undefined
                : sql`${chatThreads.codexServiceTier} IS DISTINCT FROM ${sql.param(tier, chatThreads.codexServiceTier)}`;
            }),
          )
        : undefined;
    const updatedAt = nowDate();
    const result = await set(
      commitClientThreadUpdate$,
      {
        ...args.principal,
        threadId: args.threadId,
        set: {
          updatedAt,
          selectedModel: columns.selectedModel,
          ...(columns.modelSettingsPatch
            ? {
                modelSettings: metadataModelSettingsPatchSql(
                  columns.modelSettingsPatch,
                ),
              }
            : {}),
          ...(args.codexServiceTier.kind === "set"
            ? { codexServiceTier: columns.codexServiceTier }
            : {}),
        },
        where: sql`${and(threadCondition(args), preservedTierGuard)}`,
        events: [
          {
            kind: "model_selection_updated",
            modelSettingsPatch: columns.modelSettingsPatch,
            eventId: args.eventIds?.model,
            createdAt: updatedAt,
          },
          {
            kind: "service_tier_updated",
            eventId: args.eventIds?.serviceTier,
            createdAt: updatedAt,
          },
        ],
      },
      signal,
    );
    return clientUpdateResult(result);
  },
);

/** One statement owns a manual rename and its ordered list event. */
const commitTitleMetadata$ = command(
  async (
    { set },
    args: TitleMetadataUpdateArgs,
    signal: AbortSignal,
  ): Promise<ChatThreadMetadataUpdateResult> => {
    signal.throwIfAborted();
    const updatedAt = nowDate();
    const result = await set(
      commitClientThreadUpdate$,
      {
        ...args.principal,
        threadId: args.threadId,
        set: { updatedAt, title: args.patch.title, renamedAt: updatedAt },
        where: sql`${threadCondition(args)}`,
        events: [
          { kind: "renamed", eventId: args.eventId, createdAt: updatedAt },
        ],
      },
      signal,
    );
    return clientUpdateResult(result);
  },
);

export const updateChatThreadMetadata$ = command(
  async (
    { set },
    args: ChatThreadMetadataUpdateArgs,
    signal: AbortSignal,
  ): Promise<ChatThreadMetadataUpdateResult> => {
    signal.throwIfAborted();
    if (!("codexServiceTier" in args)) {
      return await set(commitTitleMetadata$, args, signal);
    }
    return await set(commitMetadata$, args, signal);
  },
);
