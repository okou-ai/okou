import { Button, IconButton } from "@okouai/ui";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { AtSign, FolderPlus, X } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  developerGuideVisible$,
  dismissDeveloperGuide$,
  onboardingComputer$,
  startLocalProject$,
} from "../../signals/onboarding/onboarding-computer.ts";
import { mountRemoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";

function LocalActions({ signals }: { readonly signals: ComposerSignals }) {
  const { t } = useTranslation();
  const mount = useSet(mountRemoteDeviceDirectory$);
  const device = useLastResolved(onboardingComputer$);
  const openProject = useSet(startLocalProject$);
  const insert = useSet(signals.editor.insertText$);
  const dismiss = useSet(dismissDeveloperGuide$);
  return (
    <div
      ref={mount}
      className="mb-3 flex items-start gap-2 rounded-xl bg-muted px-3 py-2"
    >
      <div className="flex min-w-0 flex-1 flex-wrap items-center gap-2">
        {device ? (
          <>
            <Button size="sm" variant="neutral" onClick={openProject}>
              <FolderPlus aria-hidden />
              {t(($) => {
                return $.onboarding.sourcesFirst.computer.project;
              })}
            </Button>
            <Button
              size="sm"
              variant="quiet"
              onClick={() => {
                insert("@");
              }}
            >
              <AtSign aria-hidden />
              {t(($) => {
                return $.onboarding.sourcesFirst.computer.mention;
              })}
            </Button>
          </>
        ) : (
          <>
            <p className="min-w-36 flex-1 text-sm text-muted-foreground">
              {t(($) => {
                return $.onboarding.sourcesFirst.computer.hint;
              })}
            </p>
            <AddNodeDialog />
          </>
        )}
      </div>
      <IconButton
        aria-label={t(($) => {
          return $.actions.close;
        })}
        onClick={dismiss}
      >
        <X size={16} aria-hidden />
      </IconButton>
    </div>
  );
}

export function DeveloperComposerGuide({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const visible = useGet(developerGuideVisible$);
  const editing = useGet(signals.editor.hasInput$);
  return visible && !editing ? <LocalActions signals={signals} /> : null;
}
