import { thisMac$ } from "../../signals/desktop-computer.ts";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { cn } from "@okouai/ui";
import { workspaceComputers$ } from "../../signals/external/feature-switch.ts";
import { mobileChatViewport$ } from "../../signals/okou-page/pwa-navigation.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { ComputerCapacityDialog } from "../queue-page/queue-panel.tsx";
import { CloudComputers } from "./cloud-computers.tsx";
import {
  DeviceDirectoryActions,
  LocalComputer,
} from "./remote-device-directory.tsx";
import {
  RemoteAccessDirectory,
  ResourceControls,
} from "./remote-access-directory.tsx";

export function ComputersDirectory() {
  const { t } = useTranslation();
  const separate = useGet(workspaceComputers$);
  const mobile = useGet(mobileChatViewport$);
  const mac = useGet(thisMac$);
  const cloud = !separate && (
    <CloudComputers surface="directory" action={ComputerCapacityDialog} />
  );
  return (
    <main className="flex min-h-0 flex-1 flex-col">
      <header className="shrink-0 px-4 sm:px-6 md:pt-10">
        <div className="mx-auto hidden max-w-[900px] items-center justify-between gap-4 md:flex">
          <div>
            <h1 className="text-lg font-semibold tracking-tight text-foreground">
              {t(($) => {
                return separate && !mac
                  ? $.remoteDevices.title
                  : $.computers.title;
              })}
            </h1>
            <p className="mt-0.5 text-sm text-muted-foreground">
              {t(($) => {
                return mac
                  ? $.thisMac.description
                  : separate
                    ? $.computers.deviceDescription
                    : $.computers.description;
              })}
            </p>
          </div>
          {mac && <DeviceDirectoryActions />}
        </div>
        {!mac && (
          <div
            className={cn(
              "mx-auto flex max-w-[900px]",
              separate
                ? "flex-wrap items-center justify-between gap-3 pt-3 md:pt-5"
                : "pt-6",
            )}
          >
            <ResourceControls />
            {separate && !mobile && <DeviceDirectoryActions />}
          </div>
        )}
      </header>
      <PageScrollArea
        className={cn(
          "px-4 pb-safe-or-16 sm:px-6",
          separate ? "pt-4 md:pt-5" : "pt-6",
        )}
      >
        <div className="mx-auto grid w-full max-w-[900px] min-w-0 grid-cols-1 gap-6">
          {mac ? (
            <>
              <LocalComputer mac={mac} />
              <ResourceControls />
            </>
          ) : (
            cloud
          )}
          <RemoteAccessDirectory />
          {mac && cloud}
        </div>
      </PageScrollArea>
    </main>
  );
}
