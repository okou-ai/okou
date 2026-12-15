import { accept } from "@okouai/connectors/accept";
import { command } from "ccstate";
import { integrationsPhoneDownloadFileContract } from "@okouai/api-contracts/contracts/integrations";
import { agentphoneMessages } from "@okouai/db/schema/agentphone-message";
import { whatsappUserLinks } from "@okouai/db/schema/whatsapp";
import { agentphoneUserLinks } from "@okouai/db/schema/agentphone-user-link";
import { and, eq, isNotNull, isNull, or } from "drizzle-orm";
import { agentPhoneMessageVisibleTo } from "../services/agentphone-message-access";

import { inferMimetype } from "../../lib/mimetype";
import { logger } from "../../lib/log";
import {
  buildDownloadFileHeaders,
  INTEGRATION_DOWNLOAD_MAX_BYTES,
  jsonErrorResponse,
  parseContentLength,
} from "../../lib/uploads-constants";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { queryOf } from "../context/request";
import { db$ } from "../external/db";
import { phoneFileDownloadUrl } from "../external/phone-file-download-url";
import { agentPhoneFilenameFromMediaUrl } from "../services/agentphone.service";
import { resolveArtifactFileReference$ } from "../services/private-artifact-storage.service";
import {
  uploadedArtifactObject$,
  uploadedArtifactFetchUrl$,
} from "../services/uploaded-artifact.service";
import type { RouteEntry } from "../route-entry";
import { tapError } from "../utils";

const log = logger("api:integrations:phone:download-file");

function phoneFileRedirect(
  downloadUrl: string,
  filename: string,
  artifact: { readonly size: number; readonly contentType: string } | null,
): Response {
  if (artifact && artifact.size > INTEGRATION_DOWNLOAD_MAX_BYTES) {
    return jsonErrorResponse(
      413,
      "Phone file exceeds maximum size",
      "PAYLOAD_TOO_LARGE",
    );
  }
  const contentType = artifact?.contentType ?? inferMimetype(filename);
  return new Response(null, {
    status: 302,
    headers: {
      Location: downloadUrl,
      "Cache-Control": "private, no-store",
      "Content-Type": contentType,
      "X-File-Name": encodeURIComponent(filename),
      "X-File-Mimetype": contentType,
      ...(artifact ? { "X-File-Size": String(artifact.size) } : {}),
    },
  });
}

const download$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(integrationsPhoneDownloadFileContract.download));
  const db = get(db$);
  const [message] = await db
    .select({
      mediaUrl: agentphoneMessages.mediaUrl,
      direction: agentphoneMessages.direction,
    })
    .from(agentphoneMessages)
    .leftJoin(
      agentphoneUserLinks,
      eq(agentphoneMessages.agentphoneUserLinkId, agentphoneUserLinks.id),
    )
    .leftJoin(
      whatsappUserLinks,
      eq(agentphoneMessages.whatsappUserLinkId, whatsappUserLinks.id),
    )
    .where(
      and(
        eq(agentphoneMessages.agentphoneMessageId, query.file_id),
        isNotNull(agentphoneMessages.mediaUrl),
        or(
          and(
            isNull(agentphoneMessages.groupId),
            eq(agentphoneUserLinks.userId, auth.userId),
            eq(agentphoneUserLinks.orgId, auth.orgId),
          ),
          and(
            isNull(agentphoneMessages.groupId),
            eq(agentphoneMessages.channel, "whatsapp"),
            eq(whatsappUserLinks.userId, auth.userId),
            eq(whatsappUserLinks.orgId, auth.orgId),
          ),
          and(
            isNotNull(agentphoneMessages.groupId),
            agentPhoneMessageVisibleTo(auth),
          ),
        ),
      ),
    )
    .limit(1);
  signal.throwIfAborted();

  if (!message?.mediaUrl) {
    return jsonErrorResponse(404, "Phone file not found", "NOT_FOUND");
  }
  const mediaUrl = message.mediaUrl;
  const reference = await set(resolveArtifactFileReference$, mediaUrl, signal);
  signal.throwIfAborted();
  if (reference && !reference.id) {
    return jsonErrorResponse(404, "Phone file not found", "NOT_FOUND");
  }
  const artifact = reference
    ? await set(
        uploadedArtifactObject$,
        {
          userId: auth.userId,
          orgId: auth.orgId,
          id: reference.id,
          resolvePrivateUrl: false,
        },
        signal,
      )
    : null;
  signal.throwIfAborted();
  if (reference && !artifact) {
    return jsonErrorResponse(404, "Phone file not found", "NOT_FOUND");
  }
  const downloadUrl = artifact
    ? await set(uploadedArtifactFetchUrl$, artifact, signal)
    : mediaUrl;
  signal.throwIfAborted();
  const fileName = artifact
    ? artifact.filename
    : agentPhoneFilenameFromMediaUrl(mediaUrl, query.file_id);
  const fallbackMimetype = inferMimetype(fileName);

  if (
    artifact ||
    (message.direction === "outbound" && phoneFileDownloadUrl(mediaUrl))
  ) {
    return phoneFileRedirect(downloadUrl, fileName, artifact);
  }

  const downloadResponse = await tapError(
    accept(fetch(downloadUrl, { signal }), [200]),
    (error) => {
      log.warn("AgentPhone file download failed", {
        fileId: query.file_id,
        error,
      });
    },
  );
  signal.throwIfAborted();
  if (!downloadResponse) {
    return jsonErrorResponse(
      502,
      "Failed to download phone file",
      "BAD_GATEWAY",
    );
  }
  signal.throwIfAborted();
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
  const contentType =
    downloadResponse.headers.get("content-type") ?? fallbackMimetype;
  return new Response(downloadResponse.body, {
    status: 200,
    headers: buildDownloadFileHeaders({
      contentType,
      filename: fileName,
      contentLength,
    }),
  });
});

const phoneReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "phone:read",
} as const;

export const integrationsPhoneDownloadFileRoutes: readonly RouteEntry[] = [
  {
    route: integrationsPhoneDownloadFileContract.download,
    handler: authRoute(phoneReadAuth, download$),
  },
];
