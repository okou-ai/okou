import { command } from "ccstate";
import { array, boolean, object, string, type infer as Infer } from "zod";
import type {
  DriveUploadAnswer,
  DriveUploadApproval,
} from "@okouai/api-contracts/contracts/artifact-google-drive";
import { HttpStatusError } from "@okouai/connectors/accept";
import { settle, safeSync } from "../utils";
import { DRIVE_MCP_ENDPOINT } from "./google-workspace-access";
import { callWorkspaceMcp, decodedResult } from "./google-workspace-mcp";
import {
  consumeDriveAnswer$,
  requestDriveApproval$,
  uploadFingerprint,
  type DriveStep,
} from "./google-drive-review.service";

const folderType = "application/vnd.google-apps.folder";
const file = object({
  id: string().regex(/^[a-zA-Z0-9_-]+$/u),
  title: string().min(1),
  mimeType: string().min(1),
  viewUrl: string().optional(),
  trashed: boolean().optional(),
  appProperties: array(
    object({
      name: string(),
      value: string().optional(),
      isPublic: boolean().optional(),
    }),
  ).optional(),
});
const page = object({
  files: array(file).optional(),
  nextPageToken: string().optional(),
  incompleteSearch: boolean().optional(),
});

function normalizeFile(result: Infer<typeof file>) {
  const url = result.viewUrl ? URL.parse(result.viewUrl) : null;
  const webViewLink =
    url?.protocol === "https:" &&
    (url.hostname === "drive.google.com" || url.hostname === "docs.google.com")
      ? url.href
      : null;
  // Only our private app properties can identify a previously saved copy.
  const properties = result.appProperties
    ?.filter((item) => {
      return !item.isPublic;
    })
    .map((item) => {
      return [item.name, item.value ?? ""] as const;
    });
  return {
    id: result.id,
    name: result.title,
    mimeType: result.mimeType,
    webViewLink,
    appProperties: Object.fromEntries<string>(properties ?? []),
  };
}

export function completeResult(result: Record<string, unknown>) {
  if (
    result.inputRequests !== undefined ||
    result.requestState !== undefined ||
    (result.resultType !== undefined && result.resultType !== "complete")
  ) {
    return null;
  }
  return decodedResult(result);
}

function filesInPage(value: unknown) {
  const parsed = page.parse(value);
  if (
    parsed.files === undefined &&
    Object.keys(object({}).passthrough().parse(value)).some((key) => {
      return !["nextPageToken", "incompleteSearch"].includes(key);
    })
  ) {
    throw new Error("Unexpected Drive search response");
  }
  if (
    parsed.incompleteSearch ||
    (!parsed.files?.length && parsed.nextPageToken)
  ) {
    throw new Error("Incomplete Drive search");
  }
  return (parsed.files ?? [])
    .filter((item) => {
      return !item.trashed;
    })
    .map(normalizeFile);
}

// Resolve only the requested folder. A preview must never answer a Google
// challenge or use a URL supplied by the metadata response.
export async function driveMcpFolderName(
  accessToken: string,
  folderId: string,
  signal: AbortSignal,
) {
  const result = await callWorkspaceMcp(
    { endpoint: DRIVE_MCP_ENDPOINT, accessToken },
    "get_file_metadata",
    { fileId: folderId, excludeContentSnippets: true },
    {},
    AbortSignal.any([signal, AbortSignal.timeout(3000)]),
  );
  const folder = file.safeParse(completeResult(result)).data;
  if (
    folder?.id === folderId &&
    folder.mimeType === folderType &&
    !folder.trashed
  ) {
    return folder.title.trim() || undefined;
  }
}

// Preview reads never initiate consent or switch transports.
export async function driveMcpStatus(
  accessToken: string,
  query: string,
  signal: AbortSignal,
) {
  const result = await settle(
    callWorkspaceMcp(
      { endpoint: DRIVE_MCP_ENDPOINT, accessToken },
      "search_files",
      { query, pageSize: 1000, excludeContentSnippets: true },
      {},
      signal,
    ),
    signal,
  );
  if (!result.ok) {
    if (
      result.error instanceof HttpStatusError &&
      result.error.status === 401
    ) {
      return { type: "unauthorized" } as const;
    }
    throw result.error;
  }
  return {
    type: "ok",
    files: filesInPage(completeResult(result.value)),
  } as const;
}

type SavedFile = ReturnType<typeof normalizeFile>;
interface Save {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly connectionId: string;
  readonly email: string;
  readonly accessToken: string;
  readonly answer?: DriveUploadAnswer;
  readonly bytes: Buffer | null;
  readonly metadata: {
    readonly source?: object;
    readonly authorizedConnectionId?: string;
    readonly folders: readonly string[];
    readonly destination?: { readonly id: string; readonly actionId: string };
    readonly properties: Record<string, string>;
    readonly title: string;
    readonly contentType: string;
    readonly targetType?: string;
    readonly query: string;
    readonly artifactId: string;
    readonly subject: string;
  };
}

function operation(save: Save, step: DriveStep) {
  const { metadata } = save;
  const { phase, index, parent } = step;
  const title = metadata.folders[index];
  if (phase === "previous" || phase === "find") {
    const query =
      phase === "previous"
        ? metadata.query
        : `mimeType = '${folderType}' and title = '${title}' and parentId = '${parent}' and trashed = false`;
    return {
      name: "search_files",
      input: { query, pageSize: 1, excludeContentSnippets: true },
    } as const;
  }
  if (phase === "folder") {
    return {
      name: "create_file",
      input: { title, contentMimeType: folderType, parentId: parent },
    } as const;
  }
  if (!save.bytes || metadata.authorizedConnectionId) {
    throw new Error("No inline upload");
  }
  return {
    name: "create_file",
    input: {
      title: metadata.title,
      contentMimeType: metadata.contentType,
      parentId: parent,
      disableConversionToGoogleType: !metadata.targetType,
      addAppProperties: Object.entries(metadata.properties).map(
        ([name, value]) => {
          return { name, value };
        },
      ),
      base64Content: save.bytes.toString("base64"),
    },
  } as const;
}

function advance(
  step: DriveStep,
  data: unknown,
  folders: readonly string[],
): DriveStep | SavedFile {
  const { phase, index } = step;
  if (phase === "previous" || phase === "find") {
    const [existing] = filesInPage(data);
    if (phase === "previous") {
      return existing ?? { ...step, phase: "find" };
    }
    if (!existing) {
      return { ...step, phase: "folder" };
    }
    return nextFolder(folders, index, existing);
  }
  const created = file.parse(data);
  if (created.trashed) {
    throw new Error("Drive returned a trashed file");
  }
  const saved = normalizeFile(created);
  return phase === "upload" ? saved : nextFolder(folders, index, saved);
}

function nextFolder(
  folders: readonly string[],
  index: number,
  folder: SavedFile,
): DriveStep {
  if (folder.mimeType !== folderType || folder.name !== folders[index]) {
    throw new Error("Unexpected Drive folder");
  }
  return {
    phase: index + 1 === folders.length ? "upload" : "find",
    index: index + 1,
    parent: folder.id,
  };
}

export type DriveMcpResult =
  | { kind: "resumable"; parent: string }
  | { kind: "saved"; file: SavedFile; existing: boolean }
  | { kind: "approval"; approval: DriveUploadApproval }
  | { kind: "reconnect" | "refused" | "stale" | "unavailable" | "unconfirmed" };

function initialStep(
  resumed: { step: DriveStep; replay: object } | null,
  destination: Save["metadata"]["destination"],
): {
  step: DriveStep;
  replay: object;
} {
  if (!resumed && destination) {
    return {
      step: { phase: "upload", index: 0, parent: destination.id },
      replay: {},
    };
  }
  return (
    resumed ?? {
      step: { phase: "previous", index: 0, parent: "root" },
      replay: {},
    }
  );
}

// Resume at the exact Google challenge. Previous folder creations must never
// be repeated, even when several steps of one save require confirmation.
export const saveDriveMcp$ = command(
  async ({ set }, save: Save, signal: AbortSignal): Promise<DriveMcpResult> => {
    const {
      userId,
      orgId,
      chatThreadId,
      connectionId,
      email,
      answer,
      metadata,
      bytes,
    } = save;
    const owner = {
      userId,
      orgId,
      chatThreadId,
      connectionId,
      email,
      fingerprint: uploadFingerprint(metadata, bytes),
    };
    const resumed = answer
      ? await set(consumeDriveAnswer$, owner, answer, signal)
      : null;
    if (answer && (!resumed || resumed.step.phase === "download")) {
      return { kind: "stale" };
    }
    // A member-reviewed batch targets an existing folder. Neither a prior
    // copy in another folder nor the default artifact path should redirect it.
    let { step, replay } = initialStep(resumed, metadata.destination);
    for (;;) {
      signal.throwIfAborted();
      if (step.phase === "upload" && metadata.authorizedConnectionId) {
        return { kind: "resumable", parent: step.parent };
      }
      const op = operation(save, step);
      const failed = op.name === "create_file" ? "unconfirmed" : "unavailable";
      const result = await settle(
        callWorkspaceMcp(
          { endpoint: DRIVE_MCP_ENDPOINT, accessToken: save.accessToken },
          op.name,
          op.input,
          replay,
          signal,
        ),
        signal,
      );
      if (answer?.choice === "DENY_ONCE") {
        return { kind: "refused" };
      }
      if (!result.ok) {
        if (
          result.error instanceof HttpStatusError &&
          result.error.status === 401
        ) {
          return { kind: "reconnect" };
        }
        return { kind: failed };
      }
      replay = {};
      if (result.value.resultType === "input_required") {
        const approval = await set(
          requestDriveApproval$,
          owner,
          { step, toolName: op.name, result: result.value },
          signal,
        );
        return approval
          ? { kind: "approval", approval }
          : { kind: "unavailable" };
      }
      if (result.value.isError) {
        return { kind: "refused" };
      }
      const next = safeSync(() => {
        return advance(step, completeResult(result.value), metadata.folders);
      });
      if ("error" in next) {
        return { kind: failed };
      }
      if (!("phase" in next.ok)) {
        return {
          kind: "saved",
          file: next.ok,
          existing: step.phase === "previous",
        };
      }
      step = next.ok;
    }
  },
);
