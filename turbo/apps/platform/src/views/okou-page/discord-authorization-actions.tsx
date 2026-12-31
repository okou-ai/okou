import type { DiscordOrgStatus } from "@okouai/api-contracts/contracts/integrations-discord";
import { Button } from "@okouai/ui";
import { Link2 } from "lucide-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { i18n } from "../../i18n/index.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { ApiError } from "../../lib/api-error.ts";
import {
  DiscordPopupBlockedError,
  startDiscordAuthorization$,
} from "../../signals/okou-page/discord.ts";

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
}: {
  readonly error: unknown;
}) {
  const { t } = useTranslation();
  if (error instanceof ApiError) {
    return null;
  }
  return (
    <p role="alert" className="text-xs text-destructive">
      {error instanceof DiscordPopupBlockedError
        ? error.message
        : t(($) => {
            return $.works.discord.authorizationError;
          })}
    </p>
  );
}

export function DiscordAuthorizationActions({
  data,
  disabled,
}: {
  data: DiscordOrgStatus | null;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  const [authorizationState, authorize] = useLoadableSet(
    startDiscordAuthorization$,
  );
  const viewSignal = useViewSignal();
  if (!data || !canAuthorizeDiscord(data)) {
    return null;
  }

  return (
    <>
      {authorizationState.state === "hasError" && (
        <DiscordAuthorizationError error={authorizationState.error} />
      )}
      <Button
        showTooltip
        data-testid="discord-connect-button"
        variant="quiet"
        size="icon-xs"
        className="shrink-0 rounded-md border border-border/60"
        aria-label={t(($) => {
          return $.works.actions.connect;
        })}
        disabled={disabled || authorizationState.state === "loading"}
        onClick={() => {
          detach(authorize({}, viewSignal), Reason.DomCallback);
        }}
      >
        <Link2 aria-hidden="true" />
      </Button>
    </>
  );
}
