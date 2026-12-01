import { Button } from "@okouai/ui";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  googleDrivePickerEnabled$,
  type GoogleDrivePickerSignals,
} from "../../signals/okou-page/google-drive-picker.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function GoogleDrivePickerDemo({
  signals,
}: {
  readonly signals: GoogleDrivePickerSignals;
}) {
  const { t } = useTranslation();
  const open = useGet(signals.open$);
  const enabled = useLastResolved(googleDrivePickerEnabled$) ?? false;
  const close = useSet(signals.close$);
  const ready = useLoadable(signals.ready$);
  const retry = useSet(signals.openDemo$);
  const files = useGet(signals.files$);
  const signal = useGet(pageSignal$);
  const [operation, choose] = useLoadableSet(signals.choose$);
  const picking = operation.state === "loading";
  const config = ready.state === "hasData" ? ready.data : null;
  return (
    <Dialog
      open={enabled && open && !picking}
      onOpenChange={(nextOpen) => {
        if (!nextOpen && !picking) {
          close();
        }
      }}
    >
      {/* Google's modal owns focus while it is open, outside the Okou portal. */}
      <DialogContent smMaxWidth="lg" finalFocus={picking ? false : undefined}>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.chat.attachments.googleDrivePicker.title;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.chat.attachments.googleDrivePicker.description;
            })}
          </DialogDescription>
        </DialogHeader>
        {ready.state === "hasError" ? (
          <div className="space-y-3">
            <p role="alert" className="text-sm text-destructive">
              {t(($) => {
                return $.chat.attachments.googleDrivePicker.setupError;
              })}
            </p>
            <Button
              type="button"
              variant="outline"
              onClick={() => {
                detach(retry(signal), Reason.DomCallback);
              }}
            >
              {t(($) => {
                return $.chat.attachments.googleDrivePicker.retry;
              })}
            </Button>
          </div>
        ) : (
          <Button
            type="button"
            disabled={!config}
            onClick={() => {
              if (config) {
                detach(choose(config, signal), Reason.DomCallback);
              }
            }}
          >
            {t(($) => {
              return $.chat.attachments.googleDrivePicker.open;
            })}
          </Button>
        )}
        {operation.state === "hasError" && (
          <p role="alert" className="text-sm text-destructive">
            {t(($) => {
              return $.chat.attachments.googleDrivePicker.authorizationError;
            })}
          </p>
        )}
        {files.length > 0 && (
          <section className="space-y-2">
            <h3 className="text-sm font-medium">
              {t(($) => {
                return $.chat.attachments.googleDrivePicker.selected;
              })}
            </h3>
            <ul className="space-y-2 text-sm">
              {files.map((file) => {
                return (
                  <li key={file.id}>
                    <a
                      href={`https://drive.google.com/file/d/${encodeURIComponent(file.id)}/view`}
                      target="_blank"
                      rel="noreferrer"
                      className="break-all text-brand-text hover:underline"
                    >
                      {file.name}
                    </a>
                    <p className="break-all text-xs text-muted-foreground">
                      {file.mimeType}
                    </p>
                  </li>
                );
              })}
            </ul>
          </section>
        )}
      </DialogContent>
    </Dialog>
  );
}
