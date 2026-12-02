import { useGet, useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  googleDrivePickerEnabled$,
  type GoogleDrivePickerSignals,
} from "../../signals/okou-page/google-drive-picker.ts";

export function GoogleDrivePickerStatus({
  signals,
}: {
  readonly signals: GoogleDrivePickerSignals;
}) {
  const { t } = useTranslation();
  const enabled = useLastResolved(googleDrivePickerEnabled$) ?? false;
  const files = useGet(signals.files$);
  if (!enabled || files.length === 0) {
    return null;
  }
  return (
    <section className="space-y-2 px-4 pt-3">
      <h3 className="text-sm font-medium">
        {t(($) => {
          return $.chat.attachments.googleDrivePicker.selected;
        })}
      </h3>
      <p className="text-xs text-muted-foreground">
        {t(($) => {
          return $.chat.attachments.googleDrivePicker.description;
        })}
      </p>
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
  );
}
