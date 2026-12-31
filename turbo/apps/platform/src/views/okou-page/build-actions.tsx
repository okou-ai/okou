import { Button } from "@okouai/ui";
import { useLastResolved, useSet } from "ccstate-react";
import { AtSign, Folder } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { activateBuildAction$ } from "../../signals/onboarding/onboarding-computer.ts";
import { hasPersonalComputer$ } from "../../signals/remote-device-directory.ts";
import { AddNodeDialog } from "./computer-use-download-dialog.tsx";
import { MacSetupButton } from "./mac-setup-button.tsx";

// Stretch the primary button over the card so the install dialog has one
// native trigger for both pointer and keyboard users.
const BUILD_ACTION = "after:absolute after:inset-0 after:z-[3]";

export function BuildActions({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const hasComputer = useLastResolved(hasPersonalComputer$);
  const activate = useSet(activateBuildAction$);
  return (
    <div className="mt-auto flex max-w-full flex-wrap gap-1.5 pt-4 @2xl:[&>button]:px-2.5">
      {hasComputer ? (
        <>
          <Button
            size="sm"
            variant="neutral"
            className={BUILD_ACTION}
            onClick={() => {
              activate(signals, "local_project");
            }}
          >
            <Folder aria-hidden />
            {t(($) => {
              return $.onboarding.sourcesFirst.computer.project;
            })}
          </Button>
          <Button
            size="sm"
            variant="neutral"
            className="relative z-[4]"
            onClick={() => {
              activate(signals, "mention_computer");
            }}
          >
            <AtSign aria-hidden />
            {t(($) => {
              return $.onboarding.sourcesFirst.computer.mention;
            })}
          </Button>
        </>
      ) : window.okouDesktop ? (
        <MacSetupButton
          className={BUILD_ACTION}
          onOpen={() => {
            activate(signals, "connect_device");
          }}
        />
      ) : (
        <AddNodeDialog
          trigger={
            <Button
              size="sm"
              variant="neutral"
              className={BUILD_ACTION}
              onClick={() => {
                activate(signals, "connect_device");
              }}
            />
          }
        />
      )}
    </div>
  );
}
