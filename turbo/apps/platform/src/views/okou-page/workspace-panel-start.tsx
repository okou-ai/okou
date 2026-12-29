import { useSet } from "ccstate-react";
import { Globe, Monitor, Package } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  getShortcutParts,
  Kbd,
  Panel,
  PanelBody,
  PanelControls,
  PanelHeader,
} from "@okouai/ui";
import {
  openThreadArtifacts$,
  openThreadBrowserSession$,
  openThreadComputers$,
} from "../../signals/chat-page/panel-coordinator.ts";
import { WorkspacePanelClose } from "./workspace-panel-toggle.tsx";

const MODIFIER_SLOT = "\u{E000}";

export function WorkspacePanelStart({
  threadId,
  onClose,
}: {
  readonly threadId: string;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.appShell.panelStart.title;
  });
  const [beforeKey, afterKey] = t(
    ($) => {
      return $.appShell.panelStart.openChat;
    },
    { modifier: MODIFIER_SLOT },
  ).split(MODIFIER_SLOT);
  const actions = [
    {
      icon: Package,
      label: t(($) => {
        return $.artifacts.sidebar.panelTitle;
      }),
      open: useSet(openThreadArtifacts$),
    },
    {
      icon: Globe,
      label: t(($) => {
        return $.browserSession.title;
      }),
      open: useSet(openThreadBrowserSession$),
    },
    {
      icon: Monitor,
      label: t(($) => {
        return $.remoteDevices.title;
      }),
      open: useSet(openThreadComputers$),
    },
  ];

  return (
    <Panel aria-label={title}>
      <PanelHeader className="justify-end border-b-0">
        <PanelControls
          close={
            <WorkspacePanelClose
              onClick={onClose}
              aria-label={t(($) => {
                return $.actions.close;
              })}
            />
          }
        />
      </PanelHeader>
      <PanelBody contentClassName="flex flex-col items-center justify-center px-5 pt-6 pb-20 text-center">
        <h2 className="text-base font-medium">{title}</h2>
        <div className="mt-4 grid w-full max-w-sm grid-cols-3 gap-1">
          {actions.map(({ icon: Icon, label, open }) => {
            return (
              <Button
                key={label}
                variant="quiet"
                iconSize="lg"
                className="h-auto flex-col justify-start gap-2 rounded-xl px-2 py-3 text-[13px] font-normal whitespace-normal text-foreground"
                onClick={() => {
                  open(threadId);
                }}
              >
                <span className="grid size-11 place-items-center rounded-2xl bg-secondary">
                  <Icon />
                </span>
                {label}
              </Button>
            );
          })}
        </div>
        <p className="mt-4 max-w-sm text-sm text-muted-foreground">
          {beforeKey}
          <Kbd className="align-bottom">{getShortcutParts("alt")}</Kbd>
          {afterKey}
        </p>
      </PanelBody>
    </Panel>
  );
}
