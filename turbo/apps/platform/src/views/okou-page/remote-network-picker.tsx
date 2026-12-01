import { Cloud, Network, ChevronRight } from "lucide-react";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Button, DialogBody, DialogFooter } from "@okouai/ui";
import {
  setRemoteNetworkPicker$,
  chooseRemoteNetworkProvider$,
} from "../../signals/remote-control-setup.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
export function NetworkProviderPicker() {
  const { t } = useTranslation();
  const setOpen = useSet(setRemoteNetworkPicker$);
  const [choosing, choose] = useLoadableSet(chooseRemoteNetworkProvider$);
  const signal = useGet(pageSignal$);
  const choices = (
    <div className="grid gap-3">
      <Button
        variant="outline"
        className="h-auto min-h-14 justify-start gap-3 whitespace-normal rounded-lg border-divider p-3 text-left"
        disabled={choosing.state === "loading"}
        onClick={(event) => {
          const tags =
            event.currentTarget
              .closest("main")
              ?.querySelector<HTMLInputElement>('input[name="tailscaleTags"]')
              ?.value ?? "tag:okou";
          detach(choose("tailscale", tags, signal), Reason.DomCallback);
        }}
      >
        <span className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-nested-fill">
          <Network size={20} aria-hidden />
        </span>
        <span className="grid flex-1 gap-1">
          <span>
            {t(($) => {
              return $.tailscale.title;
            })}
          </span>
          <span className="text-xs font-normal text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.networkTailscaleHelp;
            })}
          </span>
        </span>
        <ChevronRight size={16} aria-hidden />
      </Button>
      <Button
        variant="outline"
        className="h-auto min-h-14 justify-start gap-3 whitespace-normal rounded-lg border-divider p-3 text-left"
        disabled={choosing.state === "loading"}
        onClick={() => {
          detach(choose("cloudflare_access", "", signal), Reason.DomCallback);
        }}
      >
        <span className="flex size-9 shrink-0 items-center justify-center rounded-lg bg-nested-fill">
          <Cloud size={20} aria-hidden />
        </span>
        <span className="grid flex-1 gap-1">
          <span>
            {t(($) => {
              return $.cloudflareAccess.title;
            })}
          </span>
          <span className="text-xs font-normal text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.networkCloudflareHelp;
            })}
          </span>
        </span>
        <ChevronRight size={16} aria-hidden />
      </Button>
      {choosing.state === "hasError" && (
        <p role="alert">
          {t(($) => {
            return $.remoteControlSetup.failedLoad;
          })}
        </p>
      )}
    </div>
  );
  return (
    <RemoteEditorFrame
      title={t(($) => {
        return $.remoteControlSetup.addNetworkInline;
      })}
      description={t(($) => {
        return $.remoteControlSetup.networkProviderHelp;
      })}
      busy={choosing.state === "loading"}
      onClose={() => {
        setOpen(false);
      }}
    >
      <DialogBody>{choices}</DialogBody>
      <DialogFooter>
        <Button
          variant="outline"
          disabled={choosing.state === "loading"}
          onClick={() => {
            setOpen(false);
          }}
        >
          {t(($) => {
            return $.remoteDevices.cancel;
          })}
        </Button>
      </DialogFooter>
    </RemoteEditorFrame>
  );
}
