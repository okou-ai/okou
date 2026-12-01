import type { internalRunCallbackKindForRecord } from "../services/internal-run-callback";

export interface TelegramTypingTarget {
  readonly installationId: string;
  readonly chatId: string;
}

function parseTelegramTypingTarget(
  payload: unknown,
): TelegramTypingTarget | undefined {
  if (!payload || typeof payload !== "object") {
    return undefined;
  }
  const data = payload as Record<string, unknown>;
  if (
    typeof data.installationId !== "string" ||
    typeof data.chatId !== "string"
  ) {
    return undefined;
  }
  return { installationId: data.installationId, chatId: data.chatId };
}

export function telegramTypingTargetForCallback(args: {
  readonly internalKind: ReturnType<typeof internalRunCallbackKindForRecord>;
  readonly payload: unknown;
}): TelegramTypingTarget | undefined {
  if (args.internalKind === "chat") {
    if (!args.payload || typeof args.payload !== "object") {
      return undefined;
    }
    return parseTelegramTypingTarget(
      (args.payload as Record<string, unknown>).telegramDelivery,
    );
  }
  if (args.internalKind !== "telegram:chat") {
    return undefined;
  }
  return parseTelegramTypingTarget(args.payload);
}
