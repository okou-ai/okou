import { fetchResendAttachment } from "../external/resend-attachment";
import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { command } from "ccstate";
import {
  canonicalInputContentType,
  canonicalInputMessageFiles,
  prepareCanonicalInputFile$,
  prepareCanonicalSlackInputFile$,
  type CanonicalSlackInputAsset,
  storeCanonicalInputFile$,
  completeCanonicalInputFile$,
  canonicalInputImportSignals,
  canonicalInputImportOutcome,
  type CanonicalAssetProvenance,
  type CanonicalInputImportPlan,
  type CanonicalInputImportReady,
  type CanonicalInputAsset,
} from "./canonical-asset.service";
import { InputFileImportError } from "./input-file-upload.service";

import {
  type FeishuRequestContext,
  feishuResourceCredentials$,
  fetchFeishuResource,
} from "../external/feishu-client";
import { fetchSlackFile } from "../external/slack-file-fetcher";
import type { SlackFile } from "../../lib/slack-webhook-context";
import { mapConcurrent } from "../../lib/map-concurrent";
import { settle, safeUrlParse, settleIncludingAbort } from "../utils";
import { teamsFileDownloadKind } from "../../lib/teams-file-url";
import {
  fetchTeamsFile,
  type TeamsGraphFileAccess,
} from "../external/teams-bot-client";
import { buildFileDownloadUrl, getFile } from "../external/telegram-client";
import type { TeamsFileTokenPayload } from "./teams-file-token";
import type { WechatMessage } from "@okouai/api-contracts/contracts/wechat-protocol";
import { downloadWechatInputMedia } from "../external/wechat-input-media";

type IntegrationInputResource =
  | {
      readonly provider: "email";
      readonly emailId: string;
      readonly attachmentId: string;
    }
  | {
      readonly provider: "feishu" | "lark";
      readonly installationId: string;
      readonly messageId: string;
      readonly fileKey: string;
      readonly resourceType: "file" | "image";
    }
  | {
      readonly provider: "telegram";
      readonly botToken: string;
      readonly fileId: string;
      readonly maxBytes: number;
    }
  | {
      readonly provider: "teams";
      readonly payload: TeamsFileTokenPayload;
      readonly graphAccess: TeamsGraphFileAccess | null;
    }
  | {
      readonly provider: "wechat";
      readonly item: NonNullable<WechatMessage["item_list"]>[number];
    }
  | { readonly provider: "agentphone"; readonly url: string };

type IntegrationProvenance = Extract<
  CanonicalAssetProvenance,
  { installationId: string }
>;

export interface IntegrationInputFile {
  readonly sourceId: string;
  readonly filename: string;
  readonly contentType?: string;
  readonly size?: number;
  readonly maxBytes?: number;
  readonly provenance: IntegrationProvenance;
  readonly resource: IntegrationInputResource;
}

export interface IntegrationInputAsset {
  readonly sourceId: string;
  readonly asset: CanonicalInputAsset;
}

async function downloadTelegramInputResource(
  resource: Extract<
    IntegrationInputResource,
    { readonly provider: "telegram" }
  >,
  signal: AbortSignal,
): Promise<Response> {
  const metadata = await getFile(resource.botToken, resource.fileId, signal);
  signal.throwIfAborted();
  if (!metadata.file_path) {
    throw new Error("Telegram file has no download path");
  }
  if ((metadata.file_size ?? 0) > resource.maxBytes) {
    throw new InputFileImportError(
      "too-large",
      "Telegram file exceeds the download limit",
    );
  }
  const acceptedResponse = await settle(
    accept(
      fetch(buildFileDownloadUrl(resource.botToken, metadata.file_path), {
        signal,
      }),
      [200],
    ),
  );
  signal.throwIfAborted();
  let response: Response;
  if (acceptedResponse.ok) {
    response = acceptedResponse.value;
  } else if (
    acceptedResponse.error instanceof HttpStatusError &&
    acceptedResponse.error.status >= 300
  ) {
    response = acceptedResponse.error.response;
  } else {
    throw acceptedResponse.error;
  }
  signal.throwIfAborted();
  return response;
}

const INPUT_TRANSFER_CONCURRENCY = 4;

type FeishuResource = Extract<
  IntegrationInputResource,
  { provider: "feishu" | "lark" }
>;
type DownloadResource =
  | Exclude<IntegrationInputResource, FeishuResource>
  | (FeishuResource & { readonly access: FeishuRequestContext })
  | {
      readonly provider: "slack";
      readonly url: string;
      readonly botToken: string;
    };

async function downloadIntegrationInputResource(
  resource: DownloadResource,
  signal: AbortSignal,
): Promise<Response> {
  switch (resource.provider) {
    case "slack": {
      return await fetchSlackFile(resource.url, resource.botToken, signal);
    }
    case "email": {
      return await fetchResendAttachment(
        resource.emailId,
        resource.attachmentId,
        signal,
      );
    }
    case "wechat": {
      return await downloadWechatInputMedia(resource.item, signal);
    }
    case "feishu":
    case "lark": {
      return await fetchFeishuResource(resource.access, resource, signal);
    }
    case "telegram": {
      return await downloadTelegramInputResource(resource, signal);
    }
    case "teams": {
      if (!teamsFileDownloadKind(resource.payload)) {
        throw new InputFileImportError(
          "invalid-url",
          "Invalid Teams attachment URL",
        );
      }
      const result = await fetchTeamsFile(
        resource.payload,
        resource.graphAccess,
        signal,
      );
      signal.throwIfAborted();
      if (result.kind === "teams-error") {
        throw new InputFileImportError(
          "download-failed",
          "Teams attachment download failed",
          result.status,
        );
      }
      return result.response;
    }
    case "agentphone": {
      if (safeUrlParse(resource.url)?.protocol !== "https:") {
        throw new InputFileImportError(
          "invalid-url",
          "Phone media URL must use HTTPS",
        );
      }
      const acceptedResponse2 = await settle(
        accept(fetch(resource.url, { signal }), [200]),
      );
      signal.throwIfAborted();
      let response: Response;
      if (acceptedResponse2.ok) {
        response = acceptedResponse2.value;
      } else if (
        acceptedResponse2.error instanceof HttpStatusError &&
        acceptedResponse2.error.status >= 300
      ) {
        response = acceptedResponse2.error.response;
      } else {
        throw acceptedResponse2.error;
      }
      signal.throwIfAborted();
      return response;
    }
  }
}

const importIntegrationInputFile$ = command(
  async (
    { set },
    plan: CanonicalInputImportPlan,
    resource: DownloadResource,
    signal: AbortSignal,
  ): Promise<CanonicalInputImportReady> => {
    const response = await downloadIntegrationInputResource(resource, signal);
    signal.throwIfAborted();
    return await set(storeCanonicalInputFile$, plan, response, signal);
  },
);

interface InputOwner {
  readonly userId: string;
  readonly orgId: string;
  readonly chatThreadId: string;
}

type PreparedInput = { readonly sourceId: string } & (
  | { readonly kind: "complete"; readonly asset: CanonicalInputAsset }
  | {
      readonly kind: "import";
      readonly plan: CanonicalInputImportPlan;
      readonly resource: DownloadResource;
    }
);

// The same external file can appear more than once in one message. Keep each
// reference in order, but give its private object a single writer.
const transferInputs$ = command(
  async (
    { set },
    inputs: readonly PreparedInput[],
    signal: AbortSignal,
  ): Promise<readonly IntegrationInputAsset[]> => {
    const transfers = new Map<
      string,
      Extract<PreparedInput, { kind: "import" }>
    >();
    for (const input of inputs) {
      if (input.kind === "import" && !transfers.has(input.plan.asset.id)) {
        transfers.set(input.plan.asset.id, input);
      }
    }
    const results = await mapConcurrent(
      [...transfers.values()],
      INPUT_TRANSFER_CONCURRENCY,
      async ({ plan, resource }) => {
        signal.throwIfAborted();
        const { importController, importSignal } =
          canonicalInputImportSignals(signal);
        const imported = await settleIncludingAbort(
          set(importIntegrationInputFile$, plan, resource, importSignal),
        );
        signal.throwIfAborted();
        const outcome = canonicalInputImportOutcome(imported, importSignal);
        if (!imported.ok) {
          importController.abort();
        }
        return { plan, outcome };
      },
    );
    signal.throwIfAborted();
    const stored = new Map<string, CanonicalInputAsset>();
    for (const { plan, outcome } of results) {
      const asset = await set(
        completeCanonicalInputFile$,
        plan,
        outcome,
        signal,
      );
      stored.set(plan.asset.id, asset);
    }
    return inputs.map((input) => {
      const asset =
        input.kind === "complete"
          ? input.asset
          : stored.get(input.plan.asset.id);
      if (!asset) {
        throw new Error("Missing integration file result");
      }
      return { sourceId: input.sourceId, asset };
    });
  },
);

export const materializeCanonicalSlackInputAssets$ = command(
  async (
    { set },
    args: InputOwner & {
      readonly workspaceId: string;
      readonly channelId: string;
      readonly messageTs: string;
      readonly botToken: string;
      readonly files: readonly SlackFile[];
    },
    signal: AbortSignal,
  ): Promise<readonly CanonicalSlackInputAsset[]> => {
    const inputs: PreparedInput[] = [];
    for (const file of args.files) {
      const prepared = await set(
        prepareCanonicalSlackInputFile$,
        { ...args, file },
        signal,
      );
      if (prepared?.kind === "complete") {
        inputs.push({
          kind: "complete",
          sourceId: prepared.asset.slackFileId,
          asset: prepared.asset,
        });
      } else if (prepared) {
        inputs.push({
          kind: "import",
          sourceId: prepared.slackFileId,
          plan: prepared.plan,
          resource: { provider: "slack", ...prepared.download },
        });
      }
    }
    const assets = await set(transferInputs$, inputs, signal);
    return assets.map(({ asset, sourceId }) => {
      return { ...asset, slackFileId: sourceId };
    });
  },
);

export const materializeIntegrationInputAssets$ = command(
  async (
    { set },
    args: InputOwner & { readonly files: readonly IntegrationInputFile[] },
    signal: AbortSignal,
  ) => {
    const inputs: PreparedInput[] = [];
    const credentials = new Map<
      string,
      Awaited<ReturnType<typeof settle<FeishuRequestContext>>>
    >();
    for (const file of args.files) {
      const { provider, externalFileId, installationId } = file.provenance;
      const { sourceId, resource } = file;
      const prepared = await set(
        prepareCanonicalInputFile$,
        {
          userId: args.userId,
          orgId: args.orgId,
          chatThreadId: args.chatThreadId,
          source: provider,
          scope: `${provider}-input`,
          key: JSON.stringify([args.orgId, installationId, externalFileId]),
          externalId: externalFileId,
          provenance: file.provenance,
          filename: file.filename,
          contentType: canonicalInputContentType(
            file.filename,
            file.contentType,
          ),
          size: file.size,
          maxBytes: file.maxBytes,
        },
        signal,
      );
      if (prepared.kind === "complete") {
        inputs.push({ ...prepared, sourceId });
        continue;
      }
      // Authorization reads the installation and feature flags. Resolve once
      // per installation before the external transfers run concurrently.
      if ("installationId" in resource) {
        let access = credentials.get(resource.installationId);
        if (!access) {
          access = await settle(
            set(feishuResourceCredentials$, resource.installationId, signal),
            signal,
          );
          credentials.set(resource.installationId, access);
        }
        if (!access.ok) {
          const asset = await set(
            completeCanonicalInputFile$,
            prepared.plan,
            canonicalInputImportOutcome(access, signal),
            signal,
          );
          inputs.push({ kind: "complete", asset, sourceId });
        } else {
          inputs.push({
            ...prepared,
            sourceId,
            resource: { ...resource, access: access.value },
          });
        }
      } else {
        inputs.push({ ...prepared, sourceId, resource });
      }
    }
    return await set(transferInputs$, inputs, signal);
  },
);

export function readyIntegrationInputAsset(
  assets: readonly IntegrationInputAsset[],
  sourceId: string,
): CanonicalInputAsset | undefined {
  return assets.find((entry) => {
    return entry.sourceId === sourceId && entry.asset.status === "ready";
  })?.asset;
}

export function integrationInputMessageFiles(
  assets: readonly IntegrationInputAsset[],
) {
  return canonicalInputMessageFiles(
    assets.map(({ asset }) => {
      return asset;
    }),
  );
}

export function canonicalInputFilePrompt(asset: CanonicalInputAsset): string {
  return `[Web file] ${asset.filename} (${asset.contentType})\n   [ID] ${asset.assetId}`;
}
