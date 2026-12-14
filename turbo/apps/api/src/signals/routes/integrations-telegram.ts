import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { command, computed } from "ccstate";
import { integrationsTelegramDownloadFileContract } from "@okouai/api-contracts/contracts/integrations";
import { integrationsTelegramContract } from "@okouai/api-contracts/contracts/integrations-telegram";
import { CLIENT_REQUEST_ID_HEADER } from "@okouai/api-contracts/contracts/client-headers";

import { telegramAuthCallbackV2Response } from "../../lib/telegram-auth-callback";
import { inferMimetype } from "../../lib/mimetype";
import {
  buildDownloadFileHeaders,
  INTEGRATION_DOWNLOAD_MAX_BYTES,
  jsonErrorResponse,
  parseContentLength,
} from "../../lib/uploads-constants";
import {
  organizationAuthContext$,
  requiredAuthContext$,
} from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import { request$ } from "../context/hono";
import { integrationsTelegramLinkRoutes } from "./integrations-telegram-link";
import {
  buildFileDownloadUrl,
  getFile,
  getUserProfilePhotos,
  type TelegramUserProfilePhoto,
} from "../external/telegram-client";
import { verifyTelegramBotAvatarUrlSignature } from "../external/telegram-avatar";
import {
  getOfficialTelegramBotConfig,
  isOfficialTelegramBotId,
} from "../external/telegram-official";
import {
  telegramIntegrationBots,
  telegramIntegrationLinkStatus,
} from "../services/telegram-data.service";
import { telegramWebhook$ } from "../services/telegram-post.service";
import { settle, tapError } from "../utils";
import type { RouteEntry } from "../route-entry";
import { requireTelegramFileAccess$ } from "../services/telegram-access.service";

const MAX_AVATAR_SIZE_BYTES = 10 * 1024 * 1024;
const FALLBACK_AVATAR_SVG = [
  `<svg width="40" height="40" viewBox="0 0 40 40" fill="none" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="Telegram bot avatar fallback">`,
  `<circle cx="20" cy="20" r="20" fill="#2AABEE" fill-opacity="0.1"/>`,
  `<svg x="10" y="10" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="#2AABEE" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">`,
  `<path d="M6 6a2 2 0 0 1 2 -2h8a2 2 0 0 1 2 2v4a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2l0 -4"/>`,
  `<path d="M12 2v2"/>`,
  `<path d="M9 12v9"/>`,
  `<path d="M15 12v9"/>`,
  `<path d="M5 16l4 -2"/>`,
  `<path d="M15 14l4 2"/>`,
  `<path d="M9 18h6"/>`,
  `<path d="M10 8v.01"/>`,
  `<path d="M14 8v.01"/>`,
  `</svg>`,
  `</svg>`,
].join("");

function tooLargeResponse(
  label: "File" | "Avatar",
  maxBytes: number,
): Response {
  return jsonErrorResponse(
    413,
    `${label} exceeds maximum size of ${maxBytes} bytes`,
    "PAYLOAD_TOO_LARGE",
  );
}

function fallbackAvatarResponse(): Response {
  const headers = new Headers();
  headers.set("Content-Type", "image/svg+xml; charset=utf-8");
  headers.set("Cache-Control", "private, max-age=300");
  return new Response(FALLBACK_AVATAR_SVG, { status: 200, headers });
}

function selectLargestProfilePhoto(
  photos: readonly TelegramUserProfilePhoto[],
): TelegramUserProfilePhoto | null {
  if (photos.length === 0) {
    return null;
  }

  return photos.reduce((largest, photo) => {
    return photo.width * photo.height > largest.width * largest.height
      ? photo
      : largest;
  }, photos[0]!);
}

function telegramProfileUserId(botId: string): string | number {
  const numericBotId = Number(botId);
  if (Number.isSafeInteger(numericBotId) && String(numericBotId) === botId) {
    return numericBotId;
  }
  return botId;
}

const telegramReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "telegram:read",
} as const;

const getIntegrationTelegramListInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const bots = await get(
    telegramIntegrationBots({ orgId: auth.orgId, userId: auth.userId }),
  );

  return {
    status: 200 as const,
    body: { bots: [...bots] },
  };
});

const getIntegrationTelegramLinkStatusInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(integrationsTelegramContract.getLinkStatus));
  return await get(
    telegramIntegrationLinkStatus({
      orgId: auth.orgId,
      userId: auth.userId,
      botId: query.botId,
      origin: query.origin,
      source: query.source,
      clientRequestId: get(request$).header(CLIENT_REQUEST_ID_HEADER),
    }),
  );
});

const getTelegramDownloadFileInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const query = get(
      queryOf(integrationsTelegramDownloadFileContract.download),
    );

    const botToken = isOfficialTelegramBotId(query.bot_id)
      ? getOfficialTelegramBotConfig().botToken
      : null;

    if (!botToken) {
      return jsonErrorResponse(404, "Telegram bot not found", "NOT_FOUND");
    }

    const auth = get(organizationAuthContext$);
    const access = await set(
      requireTelegramFileAccess$,
      { orgId: auth.orgId, userId: auth.userId, fileId: query.file_id },
      signal,
    );
    if (access.kind === "denied") {
      return jsonErrorResponse(
        access.response.status,
        access.response.body.error.message,
        access.response.body.error.code,
      );
    }

    const response = await tapError(
      fetchTelegramMediaResponse(
        {
          botToken,
          fileId: query.file_id,
          maxBytes: INTEGRATION_DOWNLOAD_MAX_BYTES,
          sizeLabel: "File",
          downloadErrorKind: "file",
          missingPathResponse: () => {
            return jsonErrorResponse(
              404,
              "Telegram file does not have a downloadable path",
              "NOT_FOUND",
            );
          },
          buildHeaders: ({ mimetype, fileName, contentLength }) => {
            return buildDownloadFileHeaders({
              contentType: mimetype,
              filename: fileName,
              contentLength,
            });
          },
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    if (!response) {
      return jsonErrorResponse(
        502,
        "Failed to download file from Telegram",
        "BAD_GATEWAY",
      );
    }
    return response;
  },
);

async function fetchTelegramMediaResponse(
  args: {
    readonly botToken: string;
    readonly fileId: string;
    readonly maxBytes: number;
    readonly sizeLabel: "File" | "Avatar";
    readonly downloadErrorKind: "file" | "avatar";
    readonly missingPathResponse: () => Response;
    readonly buildHeaders: (meta: {
      readonly mimetype: string;
      readonly fileName: string;
      readonly contentLength: string | null;
    }) => Headers;
  },
  signal: AbortSignal,
): Promise<Response> {
  const file = await getFile(args.botToken, args.fileId);
  signal.throwIfAborted();
  if (!file.file_path) {
    return args.missingPathResponse();
  }
  if (file.file_size && file.file_size > args.maxBytes) {
    return tooLargeResponse(args.sizeLabel, args.maxBytes);
  }

  const downloaded = await settle(
    accept(fetch(buildFileDownloadUrl(args.botToken, file.file_path)), [200]),
    signal,
  );
  signal.throwIfAborted();
  if (!downloaded.ok) {
    if (!(downloaded.error instanceof HttpStatusError)) {
      throw downloaded.error;
    }
    return jsonErrorResponse(
      502,
      `Failed to download ${args.downloadErrorKind} from Telegram: ${downloaded.error.status}`,
      "BAD_GATEWAY",
    );
  }

  const fileResponse = downloaded.value;
  const responseContentType = fileResponse.headers.get("content-type") ?? "";
  if (responseContentType.includes("text/html")) {
    return jsonErrorResponse(
      502,
      "Telegram returned an unexpected response",
      "BAD_GATEWAY",
    );
  }

  const contentLength = fileResponse.headers.get("content-length");
  const contentLengthBytes = parseContentLength(contentLength);
  if (contentLengthBytes !== undefined && contentLengthBytes > args.maxBytes) {
    return tooLargeResponse(args.sizeLabel, args.maxBytes);
  }

  const fileName = file.file_path.split("/").pop() ?? args.fileId;
  const mimetype = responseContentType || inferMimetype(fileName);
  return new Response(fileResponse.body, {
    status: 200,
    headers: args.buildHeaders({ mimetype, fileName, contentLength }),
  });
}

const getIntegrationTelegramAvatar$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const pathParams = get(pathParamsOf(integrationsTelegramContract.avatar));
    const query = get(queryOf(integrationsTelegramContract.avatar));

    const hasValidSignature = verifyTelegramBotAvatarUrlSignature({
      botId: pathParams.botId,
      expiresAt: query.exp,
      signature: query.sig,
    });
    if (!hasValidSignature) {
      const auth = await set(requiredAuthContext$, telegramReadAuth, signal);
      signal.throwIfAborted();
      if ("status" in auth) {
        return new Response(JSON.stringify(auth.body), {
          status: auth.status,
          headers: { "Content-Type": "application/json" },
        });
      }
    }

    const config = isOfficialTelegramBotId(pathParams.botId)
      ? getOfficialTelegramBotConfig()
      : null;
    if (!config?.botToken || !config.botId) {
      return jsonErrorResponse(404, "Telegram bot not found", "NOT_FOUND");
    }

    const response = await tapError(
      loadTelegramAvatar(
        {
          botToken: config.botToken,
          profileUserId: telegramProfileUserId(config.botId),
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    if (!response) {
      return jsonErrorResponse(
        502,
        "Failed to load Telegram bot avatar",
        "BAD_GATEWAY",
      );
    }
    return response;
  },
);

async function loadTelegramAvatar(
  args: {
    readonly botToken: string;
    readonly profileUserId: string | number;
  },
  signal: AbortSignal,
): Promise<Response> {
  const photos = await getUserProfilePhotos(
    args.botToken,
    args.profileUserId,
    1,
  );
  const photo = selectLargestProfilePhoto(photos[0] ?? []);
  if (!photo) {
    return fallbackAvatarResponse();
  }
  if (photo.file_size && photo.file_size > MAX_AVATAR_SIZE_BYTES) {
    return tooLargeResponse("Avatar", MAX_AVATAR_SIZE_BYTES);
  }
  return await fetchTelegramMediaResponse(
    {
      botToken: args.botToken,
      fileId: photo.file_id,
      maxBytes: MAX_AVATAR_SIZE_BYTES,
      sizeLabel: "Avatar",
      downloadErrorKind: "avatar",
      missingPathResponse: fallbackAvatarResponse,
      buildHeaders: ({ mimetype, contentLength }) => {
        const headers = new Headers({
          "Content-Type": mimetype,
          "Cache-Control": "private, max-age=300",
        });
        if (contentLength) {
          headers.set("Content-Length", contentLength);
        }
        return headers;
      },
    },
    signal,
  );
}

const getIntegrationTelegramAuthCallback$ = computed((get): Response => {
  // Every supported App opts into the v2 bridge. Requests without its explicit
  // context fail closed instead of posting provider identity to the opener.
  return telegramAuthCallbackV2Response(new URL(get(request$).url));
});

export const integrationsTelegramRoutes: readonly RouteEntry[] = [
  ...integrationsTelegramLinkRoutes,
  {
    route: integrationsTelegramContract.list,
    handler: authRoute(telegramReadAuth, getIntegrationTelegramListInner$),
  },
  {
    route: integrationsTelegramContract.getLinkStatus,
    handler: authRoute(
      telegramReadAuth,
      getIntegrationTelegramLinkStatusInner$,
    ),
  },
  {
    route: integrationsTelegramContract.authCallback,
    handler: getIntegrationTelegramAuthCallback$,
  },
  {
    route: integrationsTelegramContract.webhook,
    handler: telegramWebhook$,
  },
  {
    route: integrationsTelegramContract.avatar,
    handler: getIntegrationTelegramAvatar$,
  },
  {
    route: integrationsTelegramDownloadFileContract.download,
    handler: authRoute(telegramReadAuth, getTelegramDownloadFileInner$),
  },
];
