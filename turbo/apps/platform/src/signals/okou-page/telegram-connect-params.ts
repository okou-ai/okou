import { OFFICIAL_TELEGRAM_BOT_ID } from "@okouai/api-contracts/validators/integrations-telegram";
import { i18n } from "../../i18n/index.ts";

export interface TelegramConnectParams {
  telegramBotId: string;
  connectSignature: {
    telegramUserId: string;
    telegramUsername?: string;
    telegramDisplayName?: string;
    timestamp: number;
    signature: string;
  } | null;
}

type TelegramConnectParamErrorCode =
  | "incomplete"
  | "invalid_signature"
  | "invalid_timestamp"
  | "invalid_user"
  | "invalid_username";

interface TelegramConnectParamError {
  title: string;
  message: string;
}

type ParsedTelegramConnectParams =
  | { ok: true; params: TelegramConnectParams }
  | { ok: false; error: TelegramConnectParamError };

function normalizeTelegramUsernameParam(
  value: string | null,
): string | undefined {
  const username = value?.trim().replace(/^@+/, "");
  return username || undefined;
}

function normalizeTelegramDisplayNameParam(
  value: string | null,
): string | undefined {
  const displayName = value?.trim().replace(/\s+/g, " ");
  return displayName || undefined;
}

function buildConnectSignature(params: {
  telegramUserId: string;
  telegramUsername?: string;
  telegramDisplayName?: string;
  timestamp: number;
  signature: string;
}): TelegramConnectParams["connectSignature"] {
  return {
    telegramUserId: params.telegramUserId,
    ...(params.telegramUsername
      ? { telegramUsername: params.telegramUsername }
      : {}),
    ...(params.telegramDisplayName
      ? { telegramDisplayName: params.telegramDisplayName }
      : {}),
    timestamp: params.timestamp,
    signature: params.signature,
  };
}

function telegramConnectParamError(
  code: TelegramConnectParamErrorCode,
): ParsedTelegramConnectParams {
  const title =
    code === "incomplete"
      ? i18n.t(($) => {
          return $.connectors.providerConnect.telegram.linkIncompleteTitle;
        })
      : i18n.t(($) => {
          return $.connectors.providerConnect.telegram.invalidTitle;
        });
  const message = (() => {
    switch (code) {
      case "incomplete": {
        return i18n.t(($) => {
          return $.connectors.providerConnect.telegram.linkIncomplete;
        });
      }
      case "invalid_signature": {
        return i18n.t(($) => {
          return $.connectors.providerConnect.telegram.invalidSignature;
        });
      }
      case "invalid_timestamp": {
        return i18n.t(($) => {
          return $.connectors.providerConnect.telegram.invalidTimestamp;
        });
      }
      case "invalid_user": {
        return i18n.t(($) => {
          return $.connectors.providerConnect.telegram.invalidUser;
        });
      }
      case "invalid_username": {
        return i18n.t(($) => {
          return $.connectors.providerConnect.telegram.invalidUsername;
        });
      }
    }
  })();
  return {
    ok: false,
    error: { title, message },
  };
}

function hasDuplicateProofParams(searchParams: URLSearchParams): boolean {
  return ["bot", "tgUser", "ts", "sig"].some((key) => {
    return searchParams.getAll(key).length > 1;
  });
}

export function parseTelegramConnectParams(
  searchParams: URLSearchParams,
): ParsedTelegramConnectParams {
  const proof = (key: string) => {
    return searchParams.get(key)?.trim();
  };
  const bot = proof("bot") ?? OFFICIAL_TELEGRAM_BOT_ID;
  const tgUser = proof("tgUser");
  const tsRaw = proof("ts");
  const sig = proof("sig");

  if (
    hasDuplicateProofParams(searchParams) ||
    bot !== OFFICIAL_TELEGRAM_BOT_ID
  ) {
    return telegramConnectParamError("incomplete");
  }

  if (!tgUser && !tsRaw && !sig) {
    const params = { telegramBotId: bot, connectSignature: null };
    return {
      ok: true,
      params,
    };
  }

  if (!tgUser || !tsRaw || !sig) {
    return telegramConnectParamError("incomplete");
  }

  if (!/^\d+$/.test(tgUser)) {
    return telegramConnectParamError("invalid_user");
  }

  if (!/^\d+$/.test(tsRaw)) {
    return telegramConnectParamError("invalid_timestamp");
  }

  const timestamp = Number(tsRaw);
  if (!Number.isSafeInteger(timestamp) || timestamp <= 0) {
    return telegramConnectParamError("invalid_timestamp");
  }

  if (!/^[0-9a-f]{64}$/i.test(sig)) {
    return telegramConnectParamError("invalid_signature");
  }

  const telegramUsername = normalizeTelegramUsernameParam(
    searchParams.get("tgUserName"),
  );
  const telegramDisplayName = normalizeTelegramDisplayNameParam(
    searchParams.get("tgDisplayName"),
  );
  if (telegramUsername && telegramUsername.length > 255) {
    return telegramConnectParamError("invalid_username");
  }

  const params = {
    telegramBotId: bot,
    connectSignature: buildConnectSignature({
      telegramUserId: tgUser,
      telegramUsername,
      telegramDisplayName,
      timestamp,
      signature: sig,
    }),
  };

  return {
    ok: true,
    params,
  };
}
