import { useTranslation } from "react-i18next";
import { Lock } from "lucide-react";
import { Button } from "@okouai/ui";

export function RemoteCredentialReplacement({
  checked,
  disabled,
  onCheckedChange,
}: {
  readonly checked: boolean;
  readonly disabled: boolean;
  readonly onCheckedChange: (checked: boolean) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-2">
      <div className="flex items-center justify-between gap-3 rounded-xl border border-divider bg-gray-50 px-3.5 py-2.5">
        <div className="flex min-w-0 items-center gap-2 text-sm text-foreground">
          <Lock
            size={14}
            className="shrink-0 text-muted-foreground"
            aria-hidden
          />
          <span className="truncate">
            {t("remoteControlSetup.securelySaved")}
          </span>
        </div>
        <Button
          type="button"
          variant="quiet"
          size="xs"
          disabled={disabled}
          aria-pressed={checked}
          className="text-brand-text hover:text-brand-text"
          onClick={() => {
            onCheckedChange(!checked);
          }}
        >
          {t(($) => {
            return checked
              ? $.privateNetworkSettings.cancelReplacement
              : $.remoteCredentials.changeLogin;
          })}
        </Button>
      </div>
      {!checked && (
        <p className="text-xs leading-5 text-muted-foreground">
          {t("remoteCredentials.keepLogin")}
        </p>
      )}
    </div>
  );
}
