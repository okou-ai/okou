import { command } from "ccstate";

import { joinAll } from "../utils";
import type { AdmittedExecutionFacts } from "./admitted-execution-facts";
import type { DirectRunTarget } from "./direct-run-ownership.service";
import {
  type selectExecutionContentBundles,
  signExecutionContentBundles$,
} from "./execution-content-bundle";
import {
  prepareExecutionRuntimeContext$,
  type ExecutionRuntimeResources,
} from "./execution-runtime-context";
import {
  buildExecutionContext,
  type ExecutionPublicationRun,
} from "./run-execution-publication.service";
import {
  persistStoragePresignedUrls$,
  type StoragePresignedUrlCacheWrite,
} from "./system-storage-presigned-url-cache.service";

/** Inputs captured by the picker before durable Run admission. */
export interface DirectRunInput {
  readonly run: Omit<ExecutionPublicationRun, "isFirstRun" | "threadHidden">;
  readonly facts: AdmittedExecutionFacts;
  readonly chatThreadId: string;
  readonly runnerGroup: string;
  readonly profile: string;
  readonly reuseKey: string;
  readonly predecessorRunId: string | null;
}

/** Inputs with known first-run classification ready to build an ExecutionContext. */
export interface DirectRunCompletionInput extends DirectRunInput {
  readonly run: ExecutionPublicationRun;
}

/** Receipt from durable Thread Run admission. */
export interface AdmittedRunLaunch extends DirectRunCompletionInput {
  readonly createdAt: Date;
  readonly initialOwner: DirectRunTarget | null;
}

type PreparedExecutionBundleUrls = Awaited<
  ReturnType<(typeof signExecutionContentBundles$)["write"]>
>;
export type ExecutionBundleUrlsRead =
  Promise<PreparedExecutionBundleUrls | null>;

export interface DirectRunCachePublication {
  readonly cacheWrites: readonly StoragePresignedUrlCacheWrite[];
}

export const prepareExecutionBundleUrls$ = command(
  async (
    { set },
    source: Promise<ReturnType<typeof selectExecutionContentBundles> | null>,
    signal: AbortSignal,
  ): ExecutionBundleUrlsRead => {
    const bundles = await source;
    signal.throwIfAborted();
    if (bundles === null) {
      return null;
    }
    const signed = await set(signExecutionContentBundles$, bundles, signal);
    signal.throwIfAborted();
    return signed;
  },
);

export interface PreparedDirectRunContext {
  readonly prepared: Awaited<
    ReturnType<(typeof prepareExecutionRuntimeContext$)["write"]>
  >;
  readonly publication: PreparedExecutionBundleUrls;
}

export const prepareDirectRunContext$ = command(
  async (
    { set },
    input: DirectRunInput,
    bundleUrls: ExecutionBundleUrlsRead,
    resources: ExecutionRuntimeResources,
    signal: AbortSignal,
  ): Promise<PreparedDirectRunContext> => {
    signal.throwIfAborted();
    const [prepared, publication] = await joinAll([
      set(prepareExecutionRuntimeContext$, input, resources, signal),
      bundleUrls,
    ]);
    signal.throwIfAborted();
    if (publication === null) {
      throw new Error("Run is missing its prepared Bundle URLs");
    }
    return { prepared, publication };
  },
);

export async function completeDirectRunPreparation(
  input: DirectRunCompletionInput,
  {
    prepared,
    publication,
  }: Awaited<ReturnType<(typeof prepareDirectRunContext$)["write"]>>,
) {
  const { run, facts } = input;
  const context = prepared.context;
  const executionContext = await buildExecutionContext({
    run,
    reuseKey: input.reuseKey,
    preparedContext: context,
    networkPolicyInputs: prepared.networkPolicyInputs,
    contentBundles: publication.contentBundles,
    subscriptionAccount:
      facts.modelProvider.credentialOwner === "member" &&
      facts.modelProvider.subscriptionAccountId
        ? {
            providerType: facts.modelProvider.type,
            accountId: facts.modelProvider.subscriptionAccountId,
          }
        : undefined,
  });
  return {
    cachePublication: {
      cacheWrites: prepared.storageCacheWrites,
    } satisfies DirectRunCachePublication,
    executionContext,
    contextSnapshot: context.debugRun
      ? {
          runId: run.id,
          userId: run.userId,
          orgId: run.orgId,
          chatThreadId: run.chatThreadId,
          triggerSource: run.triggerSource,
          framework: run.framework,
          modelProvider: run.modelProvider,
          selectedModel: run.selectedModel,
          prompt: run.prompt,
          appendSystemPrompt: run.appendSystemPrompt,
          vars: run.vars,
          context: {
            ...context,
            networkPolicies: executionContext.networkPolicies,
          },
        }
      : null,
  };
}

export type CompletedDirectRunPreparation = Awaited<
  ReturnType<typeof completeDirectRunPreparation>
>;

/** The pick entry owns this optional publication independently of delivery. */
export const publishDirectRunCache$ = command(
  async ({ set }, args: DirectRunCachePublication, signal: AbortSignal) => {
    await set(persistStoragePresignedUrls$, args.cacheWrites, signal);
  },
);
