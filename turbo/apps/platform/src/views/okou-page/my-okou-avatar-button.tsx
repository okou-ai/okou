import type { ReactNode } from "react";
import { OkouMessageAvatar } from "../components/okou-message-avatar.tsx";
import { IconButton, cn } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { openSettingsDialogAt$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  userModelDisplayName,
  userModelIconType,
  userModels$,
} from "../../signals/external/user-models.ts";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";

function ModelAvatar({
  model,
  children,
}: {
  model: string;
  children: ReactNode;
}) {
  const models = useLastResolved(userModels$);
  const type = userModelIconType(models, model);
  if (!type || type === "built-in") {
    return children;
  }
  return (
    <span className="relative inline-flex shrink-0">
      {children}
      <span
        role="img"
        aria-label={userModelDisplayName(models, model)}
        className="pointer-events-none absolute -top-0.5 -right-1 flex size-3.5 items-center justify-center rounded-full border border-surface-border bg-background shadow-sm @[900px]:size-4"
      >
        <ProviderIcon type={type} className="size-2.5" />
      </span>
    </span>
  );
}

export function MyOkouAvatarButton({
  model,
  size,
  className,
  animated = true,
}: {
  model?: string;
  size: number;
  animated?: boolean;
  className?: string;
}) {
  const { t } = useTranslation();
  const openSettings = useSet(openSettingsDialogAt$);
  const pageSignal = useGet(pageSignal$);
  const avatarClass = cn(
    "transition-opacity group-hover/avatar:opacity-80",
    className,
  );
  const portrait = (
    <OkouMessageAvatar
      size={size}
      animated={animated}
      className={avatarClass}
    />
  );

  return (
    <IconButton
      type="button"
      className="group/avatar size-fit shrink-0 rounded-xl"
      aria-label={t(($) => {
        return $.myOkou.title;
      })}
      aria-haspopup="dialog"
      showTooltip
      onClick={() => {
        detach(openSettings("my-okou", pageSignal), Reason.DomCallback);
      }}
    >
      {model ? <ModelAvatar model={model}>{portrait}</ModelAvatar> : portrait}
    </IconButton>
  );
}
