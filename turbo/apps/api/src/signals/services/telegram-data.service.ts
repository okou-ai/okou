import { computed, type Computed } from "ccstate";
import type {
  TelegramBot,
  TelegramLinkStatusResponse,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";
import { and, eq } from "drizzle-orm";

import { env } from "../../lib/env";
import { db$ } from "../external/db";
import { buildTelegramBotAvatarUrl } from "../external/telegram-avatar";
import { checkTelegramDomain } from "../external/telegram-domain";
import {
  getOfficialTelegramBotConfig,
  OFFICIAL_TELEGRAM_BOT_ID,
} from "../external/telegram-official";

type TelegramConnectedUser = NonNullable<TelegramBot["connectedUser"]>;

function officialUserLink(args: {
  readonly orgId: string;
  readonly userId: string;
}): Computed<Promise<TelegramConnectedUser | null>> {
  return computed(async (get) => {
    const db = get(db$);
    const [row] = await db
      .select({
        telegramUserId: telegramOfficialUserLinks.telegramUserId,
        telegramUsername: telegramOfficialUserLinks.telegramUsername,
        telegramDisplayName: telegramOfficialUserLinks.telegramDisplayName,
      })
      .from(telegramOfficialUserLinks)
      .where(
        and(
          eq(telegramOfficialUserLinks.userId, args.userId),
          eq(telegramOfficialUserLinks.orgId, args.orgId),
        ),
      )
      .limit(1);
    return row ?? null;
  });
}

function buildOfficialTelegramBot(args: {
  readonly orgId: string;
  readonly userId: string;
}): Computed<Promise<TelegramBot>> {
  return computed(async (get): Promise<TelegramBot> => {
    const config = getOfficialTelegramBotConfig();
    const userLink = await get(officialUserLink(args));
    const hasAvatar = config.botToken !== null && config.botId !== null;
    return {
      id: OFFICIAL_TELEGRAM_BOT_ID,
      kind: "official",
      username: config.botUsername,
      avatarUrl: hasAvatar
        ? buildTelegramBotAvatarUrl(OFFICIAL_TELEGRAM_BOT_ID)
        : null,
      isOwner: false,
      isConnected: userLink !== null,
      connectedUser: userLink,
      tokenStatus: config.botToken ? "valid" : "unknown",
      official: {
        configured: config.configured,
        linkedTelegramUserId: userLink?.telegramUserId ?? null,
      },
    };
  });
}

export const telegramAccountNotLinked = Object.freeze({
  status: 404 as const,
  body: Object.freeze({
    error: Object.freeze({
      message:
        "No Telegram account linked to the current user. Link Telegram first.",
      code: "NOT_FOUND",
    }),
  }),
});

export function telegramIntegrationBots(args: {
  readonly orgId: string;
  readonly userId: string;
}): Computed<Promise<readonly TelegramBot[]>> {
  return computed(async (get): Promise<readonly TelegramBot[]> => {
    return [await get(buildOfficialTelegramBot(args))];
  });
}

interface TelegramLinkStatusResult {
  readonly status: 200;
  readonly body: TelegramLinkStatusResponse;
}

export function telegramIntegrationLinkStatus(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly botId?: string;
  readonly origin?: string;
  readonly source?: "onboarding" | "works" | "connect_page";
  readonly clientRequestId?: string;
}): Computed<Promise<TelegramLinkStatusResult>> {
  return computed(async (get): Promise<TelegramLinkStatusResult> => {
    const telegramLoginOrigin = new URL(env("APP_URL")).origin;

    if (args.botId === OFFICIAL_TELEGRAM_BOT_ID) {
      const userLink = await get(officialUserLink(args));
      const config = getOfficialTelegramBotConfig();
      if (userLink) {
        return {
          status: 200,
          body: {
            linked: true,
            telegramUserId: userLink.telegramUserId,
            ...(config.botUsername ? { botUsername: config.botUsername } : {}),
          },
        };
      }

      if (!config.botUsername) {
        return {
          status: 200,
          body: { linked: false, readinessError: "bot_not_configured" },
        };
      }

      const domainCheck = config.botId
        ? await checkTelegramDomain(config.botId, telegramLoginOrigin)
        : null;
      const readinessError = !domainCheck
        ? "bot_not_configured"
        : domainCheck.configured
          ? undefined
          : domainCheck.reason === "request_failed"
            ? "domain_check_failed"
            : "domain_not_verified";
      return {
        status: 200,
        body: {
          linked: false,
          ...(readinessError ? { readinessError } : {}),
          installation: {
            id: OFFICIAL_TELEGRAM_BOT_ID,
            botUsername: config.botUsername,
            ...(config.botId ? { loginBotId: config.botId } : {}),
            domainConfigured: domainCheck?.configured ?? false,
          },
        },
      };
    }

    return { status: 200, body: { linked: false } };
  });
}
