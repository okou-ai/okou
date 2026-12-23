import { createHash, createHmac } from "node:crypto";
import { command } from "ccstate";
import { and, eq, or } from "drizzle-orm";
import { telegramOfficialUserLinks } from "@okouai/db/schema/telegram-official-user-link";

import { timingSafeBufferEqual } from "../../lib/signed-token";
import { now, nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { publishMemberSignal$ } from "../external/realtime";

const MAX_AUTH_AGE_SECONDS = 300;
const MAX_CONNECT_AGE_SECONDS = 600;

type OfficialTelegramUserLink = typeof telegramOfficialUserLinks.$inferSelect;

interface TelegramAuthData {
  readonly id: number;
  readonly first_name?: string;
  readonly last_name?: string;
  readonly username?: string;
  readonly photo_url?: string;
  readonly auth_date: number;
  readonly hash: string;
}

export type LinkOfficialTelegramUserResult =
  | { readonly ok: true; readonly userLink: OfficialTelegramUserLink }
  | {
      readonly ok: false;
      readonly reason: "telegram-user-linked" | "org-linked" | "conflict";
      readonly userLink?: OfficialTelegramUserLink;
    };

export function normalizeTelegramUsername(
  telegramUsername: string | null | undefined,
): string | null {
  const value = telegramUsername?.trim().replace(/^@+/, "");
  return value || null;
}

export function normalizeTelegramDisplayName(
  telegramDisplayName: string | null | undefined,
): string | null {
  const value = telegramDisplayName?.trim().replace(/\s+/g, " ");
  return value ? value.slice(0, 255) : null;
}

export function formatTelegramUserDisplayName(user: {
  readonly first_name?: string;
  readonly last_name?: string;
}): string | null {
  return normalizeTelegramDisplayName(
    [user.first_name, user.last_name]
      .map((part) => {
        return part?.trim();
      })
      .filter(Boolean)
      .join(" "),
  );
}

export function verifyTelegramLogin(
  auth: TelegramAuthData,
  botToken: string,
): boolean {
  const nowSeconds = Math.floor(now() / 1000);
  if (nowSeconds - auth.auth_date > MAX_AUTH_AGE_SECONDS) {
    return false;
  }

  const checkString = Object.entries(auth)
    .filter(([key, value]) => {
      return key !== "hash" && value !== undefined;
    })
    .sort(([a], [b]) => {
      return a.localeCompare(b);
    })
    .map(([key, value]) => {
      return `${key}=${value}`;
    })
    .join("\n");

  const secretKey = createHash("sha256").update(botToken).digest();
  const hmac = createHmac("sha256", secretKey).update(checkString).digest();

  return timingSafeBufferEqual(hmac, Buffer.from(auth.hash, "hex"));
}

export function signTelegramConnectParams(args: {
  readonly installationId: string;
  readonly telegramUserId: string;
  readonly timestamp: number;
  readonly botToken: string;
  readonly telegramUsername?: string | null;
  readonly telegramDisplayName?: string | null;
}): string {
  const normalizedTelegramUsername = normalizeTelegramUsername(
    args.telegramUsername,
  );
  const normalizedTelegramDisplayName = normalizeTelegramDisplayName(
    args.telegramDisplayName,
  );
  let data = `${args.installationId}:${args.telegramUserId}:${args.timestamp}`;
  if (normalizedTelegramUsername || normalizedTelegramDisplayName) {
    data += `:${normalizedTelegramUsername ?? ""}`;
  }
  if (normalizedTelegramDisplayName) {
    data += `:${normalizedTelegramDisplayName}`;
  }
  return createHmac("sha256", args.botToken).update(data).digest("hex");
}

export function verifyConnectSignature(args: {
  readonly installationId: string;
  readonly telegramUserId: string;
  readonly timestamp: number;
  readonly signature: string;
  readonly botToken: string;
  readonly telegramUsername?: string | null;
  readonly telegramDisplayName?: string | null;
}): boolean {
  const nowSeconds = Math.floor(now() / 1000);
  if (nowSeconds - args.timestamp > MAX_CONNECT_AGE_SECONDS) {
    return false;
  }

  return timingSafeBufferEqual(
    Buffer.from(signTelegramConnectParams(args), "hex"),
    Buffer.from(args.signature, "hex"),
  );
}

const publishTelegramUserChanged$ = command(
  async (
    { set },
    owner: {
      readonly userId: string;
      readonly orgId: string;
    },
  ): Promise<void> => {
    await set(publishMemberSignal$, owner, "telegram:changed");
  },
);

export const linkOfficialTelegramUser$ = command(
  async (
    { set },
    params: {
      readonly telegramUserId: string;
      readonly telegramUsername?: string | null;
      readonly telegramDisplayName?: string | null;
      readonly userId: string;
      readonly orgId: string;
    },
    signal: AbortSignal,
  ): Promise<LinkOfficialTelegramUserResult> => {
    const writeDb = set(writeDb$);
    const existing = await writeDb
      .select()
      .from(telegramOfficialUserLinks)
      .where(
        or(
          eq(telegramOfficialUserLinks.telegramUserId, params.telegramUserId),
          and(
            eq(telegramOfficialUserLinks.userId, params.userId),
            eq(telegramOfficialUserLinks.orgId, params.orgId),
          ),
        ),
      )
      .limit(2);
    signal.throwIfAborted();

    const existingTelegramLink = existing.find((row) => {
      return row.telegramUserId === params.telegramUserId;
    });
    if (existingTelegramLink) {
      if (
        existingTelegramLink.userId !== params.userId ||
        existingTelegramLink.orgId !== params.orgId
      ) {
        return {
          ok: false,
          reason: "telegram-user-linked",
          userLink: existingTelegramLink,
        };
      }

      const [updated] = await writeDb
        .update(telegramOfficialUserLinks)
        .set({
          telegramUsername:
            params.telegramUsername === undefined
              ? existingTelegramLink.telegramUsername
              : normalizeTelegramUsername(params.telegramUsername),
          telegramDisplayName:
            params.telegramDisplayName === undefined
              ? existingTelegramLink.telegramDisplayName
              : normalizeTelegramDisplayName(params.telegramDisplayName),
          updatedAt: nowDate(),
        })
        .where(eq(telegramOfficialUserLinks.id, existingTelegramLink.id))
        .returning();
      signal.throwIfAborted();

      await set(publishTelegramUserChanged$, params);
      signal.throwIfAborted();
      return { ok: true, userLink: updated ?? existingTelegramLink };
    }

    const existingUserOrgLink = existing.find((row) => {
      return row.userId === params.userId && row.orgId === params.orgId;
    });
    if (existingUserOrgLink) {
      return {
        ok: false,
        reason: "org-linked",
        userLink: existingUserOrgLink,
      };
    }

    const [inserted] = await writeDb
      .insert(telegramOfficialUserLinks)
      .values({
        telegramUserId: params.telegramUserId,
        telegramUsername: normalizeTelegramUsername(params.telegramUsername),
        telegramDisplayName: normalizeTelegramDisplayName(
          params.telegramDisplayName,
        ),
        userId: params.userId,
        orgId: params.orgId,
      })
      .onConflictDoNothing()
      .returning();
    signal.throwIfAborted();

    if (inserted) {
      await set(publishTelegramUserChanged$, params);
      signal.throwIfAborted();
      return { ok: true, userLink: inserted };
    }

    return { ok: false, reason: "conflict" };
  },
);
