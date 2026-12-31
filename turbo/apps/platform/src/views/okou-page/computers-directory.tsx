import { AgentPairingDialog } from "./agent-session-pairing.tsx";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { mobileChatViewport$ } from "../../signals/okou-page/pwa-navigation.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { DeviceDirectoryActions } from "./remote-device-directory.tsx";
import {
  RemoteAccessDirectory,
  ResourceControls,
} from "./remote-access-directory.tsx";

export function ComputersDirectory() {
  const { t } = useTranslation();
  const mobile = useGet(mobileChatViewport$);
  return (
    <main className="flex min-h-0 flex-1 flex-col">
      <header className="shrink-0 px-4 sm:px-6 md:pt-10 mac-window:[app-region:drag] mac-control:[app-region:no-drag]">
        <div className="mx-auto hidden max-w-[900px] md:block">
          <h1 className="text-lg font-semibold tracking-tight text-foreground">
            {t(($) => {
              return $.remoteDevices.title;
            })}
          </h1>
          <p className="mt-0.5 text-sm text-muted-foreground">
            {t(($) => {
              return $.computers.deviceDescription;
            })}
          </p>
        </div>
        <div className="mx-auto flex max-w-[900px] flex-wrap items-center justify-between gap-3 pt-3 md:pt-5">
          <ResourceControls />
          {!mobile && <DeviceDirectoryActions />}
        </div>
      </header>
      <PageScrollArea className="px-4 pt-4 pb-safe-or-16 sm:px-6 md:pt-5">
        <div className="mx-auto grid w-full max-w-[900px] min-w-0 grid-cols-1 gap-6">
          <RemoteAccessDirectory />
        </div>
      </PageScrollArea>
      <AgentPairingDialog />
    </main>
  );
}
