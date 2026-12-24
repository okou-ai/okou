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
import { CHAT_THREAD_RESPONSE_LINE_HEIGHT_CLASS } from "./chat-message-surface.tsx";
import { ProviderIcon } from "./components/settings/provider-icons.tsx";

function ModelAvatar({
  model,
  className,
  children,
}: {
  model: string;
  className: string;
  children: ReactNode;
}) {
  const models = useLastResolved(userModels$);
  if (models === undefined) {
    return <span aria-hidden className={className} />;
  }
  const type = userModelIconType(models, model);
  return (
    <AvatarButton>
      {type && type !== "built-in" ? (
        <span
          role="img"
          aria-label={userModelDisplayName(models, model)}
          className={cn(
            "flex items-center justify-center",
            CHAT_THREAD_RESPONSE_LINE_HEIGHT_CLASS,
            className,
          )}
        >
          <ProviderIcon type={type} className="size-[1lh]" />
        </span>
      ) : (
        children
      )}
    </AvatarButton>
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

  return model ? (
    <ModelAvatar model={model} className={avatarClass}>
      {portrait}
    </ModelAvatar>
  ) : (
    <AvatarButton>{portrait}</AvatarButton>
  );
}

function AvatarButton({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const openSettings = useSet(openSettingsDialogAt$);
  const pageSignal = useGet(pageSignal$);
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
      {children}
    </IconButton>
  );
}
