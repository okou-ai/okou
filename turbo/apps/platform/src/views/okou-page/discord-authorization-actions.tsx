import type { DiscordOrgStatus } from "@okouai/api-contracts/contracts/integrations-discord";
import { cn } from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import { ApiError } from "../../lib/api-error.ts";
import { DiscordPopupBlockedError } from "../../signals/okou-page/discord.ts";

export function discordDescription(data: DiscordOrgStatus): string {
  if (!data.isAvailable && data.isConnected) {
    return i18n.t(($) => {
      return $.works.discord.suspended;
    });
  }
  if (!data.isAvailable) {
    return i18n.t(($) => {
      return $.works.discord.unconfigured;
    });
  }
  return i18n.t(($) => {
    return $.works.discord.description;
  });
}

export function canAuthorizeDiscord(data: DiscordOrgStatus): boolean {
  return data.isAvailable && !data.isConnected;
}

export function DiscordAuthorizationError({
  error,
  className,
}: {
  readonly error: unknown;
  readonly className?: string;
}) {
  const { t } = useTranslation();
  if (error instanceof ApiError) {
    return null;
  }
  return (
    <p role="alert" className={cn("text-xs text-destructive", className)}>
      {error instanceof DiscordPopupBlockedError
        ? error.message
        : t(($) => {
            return $.works.discord.authorizationError;
          })}
    </p>
  );
}
