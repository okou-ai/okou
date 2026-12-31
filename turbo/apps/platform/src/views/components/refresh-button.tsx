import { Button } from "@okouai/ui";
import { useSet } from "ccstate-react";
import { RotateCw } from "lucide-react";
import { useTranslation } from "react-i18next";
import { retryStartup$ } from "../../signals/app-skeleton.ts";

export function RefreshButton({
  fullPage = false,
}: {
  readonly fullPage?: boolean;
}) {
  const { t } = useTranslation();
  const refresh = useSet(retryStartup$);
  return (
    <Button
      type="button"
      onClick={refresh}
      size={fullPage ? "lg" : "default"}
      className={fullPage ? "mt-6 min-w-36" : undefined}
    >
      {fullPage && <RotateCw aria-hidden="true" />}
      {t(($) => {
        return $.global.sessionChanged.refresh;
      })}
    </Button>
  );
}
