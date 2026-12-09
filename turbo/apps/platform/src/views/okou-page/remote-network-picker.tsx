import { Cloud, Network, ChevronRight } from "lucide-react";
import {
  RemoteCancelButton,
  RemoteDialogFooter,
} from "./remote-form-footer.tsx";
import { RemoteEditorFrame } from "./remote-editor-frame.tsx";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Button, DialogBody } from "@okouai/ui";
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
        <span className="grid size-8 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50">
          <Network size={18} aria-hidden />
        </span>
        <span className="grid min-w-0 flex-1 gap-1">
          <span className="text-sm font-medium">
            {t(($) => {
              return $.tailscale.title;
            })}
          </span>
          <span className="text-xs font-normal leading-relaxed text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.networkTailscaleHelp;
            })}
          </span>
        </span>
        <ChevronRight
          size={14}
          className="shrink-0 text-muted-foreground"
          aria-hidden
        />
      </Button>
      <Button
        variant="outline"
        className="h-auto min-h-14 justify-start gap-3 whitespace-normal rounded-lg border-divider p-3 text-left"
        disabled={choosing.state === "loading"}
        onClick={() => {
          detach(choose("cloudflare_access", "", signal), Reason.DomCallback);
        }}
      >
        <span className="grid size-8 shrink-0 place-items-center rounded-lg border border-divider/60 bg-gray-50">
          <Cloud size={18} aria-hidden />
        </span>
        <span className="grid min-w-0 flex-1 gap-1">
          <span className="text-sm font-medium">
            {t(($) => {
              return $.cloudflareAccess.title;
            })}
          </span>
          <span className="text-xs font-normal leading-relaxed text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.networkCloudflareHelp;
            })}
          </span>
        </span>
        <ChevronRight
          size={14}
          className="shrink-0 text-muted-foreground"
          aria-hidden
        />
      </Button>
      {choosing.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.remoteControlSetup.failedLoad;
          })}
        </p>
      )}
    </div>
  );
  return (
    <RemoteEditorFrame
      formLayout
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
      <RemoteDialogFooter>
        <RemoteCancelButton
          disabled={choosing.state === "loading"}
          onClick={() => {
            return setOpen(false);
          }}
        />
      </RemoteDialogFooter>
    </RemoteEditorFrame>
  );
}
