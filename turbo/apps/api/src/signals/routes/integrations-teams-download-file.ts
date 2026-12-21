import { command, computed } from "ccstate";
import { integrationsTeamsDownloadFileContract } from "@okouai/api-contracts/contracts/integrations";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatTeamsContext } from "@okouai/db/schema/chat-teams-context";
import { and, eq } from "drizzle-orm";

import { inferMimetype } from "../../lib/mimetype";
import { isAllowedTeamsDownloadUrl } from "../../lib/teams-file-url";
import {
  buildDownloadFileHeaders,
  filenameFromContentDisposition,
  INTEGRATION_DOWNLOAD_MAX_BYTES,
  jsonErrorResponse,
  parseContentLength,
  sanitizeDownloadFilename,
} from "../../lib/uploads-constants";
import type { AuthContext } from "../../types/auth";
import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { queryOf } from "../context/request";
import { db$ } from "../external/db";
import { fetchTeamsFile } from "../external/teams-bot-client";
import {
  teamsFileTokenPayloadSchema,
  type TeamsFileTokenPayload,
} from "../services/teams-file-token";
import type { RouteEntry } from "../route-entry";
import { safeUriComponentDecode } from "../utils";
import {
  teamsInstallation,
  resolveTeamsMessageTarget$,
} from "../services/teams-message-target.service";

const EXTENSION_BY_CONTENT_TYPE: Readonly<Record<string, string>> = {
  "application/json": "json",
  "application/pdf": "pdf",
  "application/zip": "zip",
  "image/gif": "gif",
  "image/jpeg": "jpg",
  "image/png": "png",
  "image/svg+xml": "svg",
  "image/webp": "webp",
  "text/csv": "csv",
  "text/markdown": "md",
  "text/plain": "txt",
  "video/mp4": "mp4",
  "video/quicktime": "mov",
};

function filenameFromDownloadUrl(url: string): string | null {
  const parsed = new URL(url);
  const segment = parsed.pathname.split("/").filter(Boolean).pop();
  return segment ? (safeUriComponentDecode(segment) ?? segment) : null;
}

function extensionFromContentType(contentType: string | null): string | null {
  const normalized = contentType?.split(";")[0]?.trim().toLowerCase();
  return normalized ? (EXTENSION_BY_CONTENT_TYPE[normalized] ?? null) : null;
}

function fallbackFilename(contentType: string | null): string {
  const extension = extensionFromContentType(contentType);
  return extension ? `teams-file.${extension}` : "teams-file";
}

const downloadQuery$ = queryOf(integrationsTeamsDownloadFileContract.download);
const downloadInput$ = computed((get) => {
  const query = get(downloadQuery$);
  if (!query.file_id) {
    return null;
  }
  get(db$);
  return {
    fileId: query.file_id,
    runId: runIdFromAuth(get(authContext$)),
  } as const;
});

const teamsFilePayloadForRun$ = computed(async (get) => {
  const input = get(downloadInput$);
  if (!input?.runId) {
    return null;
  }
  const [context] = await get(db$)
    .select({
      tenantId: chatTeamsContext.tenantId,
      conversationId: chatTeamsContext.conversationId,
      messageFiles: chatTeamsContext.messageFiles,
    })
    .from(chatEvents)
    .innerJoin(chatTeamsContext, eq(chatTeamsContext.id, chatEvents.contextId))
    .where(
      and(eq(chatEvents.id, input.runId), eq(chatEvents.contextType, "teams")),
    )
    .limit(1);
  if (!context?.messageFiles) {
    return null;
  }
  const file = context.messageFiles.find((candidate) => {
    return candidate.fileId === input.fileId;
  });
  return file
    ? {
        file: teamsFileTokenPayloadSchema.parse(file.payload),
        delivery: {
          tenantId: context.tenantId,
          conversationId: context.conversationId,
        },
      }
    : null;
});

const installation$ = teamsInstallation(
  computed((get) => {
    return get(organizationAuthContext$).orgId;
  }),
);

function runIdFromAuth(auth: AuthContext): string | undefined {
  return "runId" in auth ? auth.runId : undefined;
}

function resolveFilename(args: {
  readonly payload: TeamsFileTokenPayload;
  readonly response: Response;
}): string {
  const responseContentType = args.response.headers.get("content-type");
  return sanitizeDownloadFilename(
    args.payload.name ??
      filenameFromContentDisposition(
        args.response.headers.get("content-disposition"),
      ) ??
      filenameFromDownloadUrl(args.payload.url) ??
      fallbackFilename(responseContentType),
    "teams-file",
  );
}

function downloadHeaders(
  payload: TeamsFileTokenPayload,
  response: Response,
): Headers {
  const filename = resolveFilename({ payload, response });
  const redirect = response.status === 302;
  const payloadContentType =
    payload.contentType === "reference" ||
    (redirect &&
      payload.contentType ===
        "application/vnd.microsoft.teams.file.download.info")
      ? null
      : payload.contentType;
  const contentType =
    payloadContentType ??
    response.headers.get("content-type") ??
    inferMimetype(filename);
  const headers = buildDownloadFileHeaders({
    contentType,
    filename,
    contentLength: redirect ? null : response.headers.get("content-length"),
  });
  if (redirect) {
    headers.set("Location", response.headers.get("location")!);
    headers.set("Cache-Control", "private, no-store");
  } else if (payload.id) {
    headers.set("X-Teams-Attachment-ID", encodeURIComponent(payload.id));
  }
  return headers;
}

const authorizeTeamsDownload$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<TeamsFileTokenPayload | Response> => {
    const scoped = await get(teamsFilePayloadForRun$);
    signal.throwIfAborted();
    if (!scoped?.delivery) {
      return jsonErrorResponse(
        404,
        "Microsoft Teams file is unavailable to this run",
        "NOT_FOUND",
      );
    }
    const installation = await get(installation$);
    signal.throwIfAborted();
    if (
      !installation ||
      installation.teamsTenantId !== scoped.file.tenantId ||
      installation.teamsTenantId !== scoped.delivery.tenantId
    ) {
      return jsonErrorResponse(
        404,
        "Microsoft Teams file is unavailable to this run",
        "NOT_FOUND",
      );
    }
    const access = await set(
      resolveTeamsMessageTarget$,
      {
        installation,
        userId: get(organizationAuthContext$).userId,
        orgId: get(organizationAuthContext$).orgId,
        mode: "read",
        body: { conversationId: scoped.delivery.conversationId },
      },
      signal,
    );
    if ("status" in access) {
      return jsonErrorResponse(
        access.status,
        access.body.error.message,
        access.body.error.code,
      );
    }
    return scoped.file;
  },
);

const download$ = command(async ({ get, set }, signal: AbortSignal) => {
  const input = get(downloadInput$);
  if (!input) {
    return jsonErrorResponse(400, "file_id is required", "BAD_REQUEST");
  }

  const payload = await set(authorizeTeamsDownload$, signal);
  if (payload instanceof Response) {
    return payload;
  }
  if (!payload.downloadInfo && !isAllowedTeamsDownloadUrl(payload.url)) {
    return jsonErrorResponse(
      400,
      "Only Microsoft Teams file attachment URLs can be downloaded",
      "BAD_REQUEST",
    );
  }

  const downloadResult = await fetchTeamsFile(
    {
      tenantId: payload.tenantId,
      url: payload.url,
      downloadInfo: payload.downloadInfo,
      returnDownloadUrl: true,
      downloadMode:
        payload.downloadMode ??
        (payload.contentType === "reference" ? "graph" : undefined),
    },
    signal,
  );
  signal.throwIfAborted();
  if (downloadResult.kind === "teams-error") {
    return jsonErrorResponse(
      downloadResult.status === 404 ? 404 : 502,
      "Failed to download Microsoft Teams file",
      downloadResult.status === 404 ? "NOT_FOUND" : "BAD_GATEWAY",
    );
  }

  const downloadResponse = downloadResult.response;
  if (downloadResponse.status === 302) {
    return new Response(null, {
      status: 302,
      headers: downloadHeaders(payload, downloadResponse),
    });
  }
  if (!downloadResponse.ok) {
    const status = downloadResponse.status === 404 ? 404 : 502;
    return jsonErrorResponse(
      status,
      `Failed to download Microsoft Teams file: ${downloadResponse.status}`,
      status === 404 ? "NOT_FOUND" : "BAD_GATEWAY",
    );
  }
  if (!downloadResponse.body) {
    return jsonErrorResponse(
      502,
      "Microsoft Teams download response has no body",
      "EMPTY_BODY",
    );
  }

  const contentLength = downloadResponse.headers.get("content-length");
  const contentLengthBytes = parseContentLength(contentLength);
  if (
    contentLengthBytes !== undefined &&
    contentLengthBytes > INTEGRATION_DOWNLOAD_MAX_BYTES
  ) {
    return jsonErrorResponse(
      413,
      `File exceeds maximum size of ${INTEGRATION_DOWNLOAD_MAX_BYTES} bytes`,
      "PAYLOAD_TOO_LARGE",
    );
  }

  const responseContentType = downloadResponse.headers.get("content-type");
  if (responseContentType?.includes("text/html")) {
    return jsonErrorResponse(
      502,
      "Microsoft Teams returned an unexpected HTML file response",
      "BAD_GATEWAY",
    );
  }

  return new Response(downloadResponse.body, {
    status: 200,
    headers: downloadHeaders(payload, downloadResponse),
  });
});

const teamsWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "teams:write",
} as const;

export const integrationsTeamsDownloadFileRoutes: readonly RouteEntry[] = [
  {
    route: integrationsTeamsDownloadFileContract.download,
    handler: authRoute(teamsWriteAuth, download$),
  },
];
