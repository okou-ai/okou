import { IconButton } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function MyOkouAvatarButton({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const openSettings = useSet(openSettingsDialogAt$);
  const pageSignal = useGet(pageSignal$);
  return (
    <IconButton
      type="button"
      // The artwork carries its own corners at about 30% of its size. Match them
      // for the focus ring, and drop the hover fill that would show past them.
      className="size-fit shrink-0 rounded-[30%] hover:bg-transparent hover:opacity-80"
      aria-label={t(($) => {
        return $.myOkou.title;
      })}
      aria-haspopup="dialog"
      showTooltip
      onClick={() => {
        detach(openSettings("my-okou", pageSignal), Reason.DomCallback);
      }}
    >
      {children}
    </IconButton>
  );
}
