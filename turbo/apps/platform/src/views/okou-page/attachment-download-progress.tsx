import { ProgressRing } from "@okouai/ui/components/ui/progress-ring";
import { useGet } from "ccstate-react";
import {
  attachmentDownloadProgress$,
  idleAttachmentProgress$,
} from "../../signals/attachment-download.ts";

export function AttachmentDownloadProgress({
  url,
  label,
  className,
}: {
  readonly url: string;
  readonly label: string;
  readonly className?: string;
}) {
  const percent$ =
    useGet(attachmentDownloadProgress$).get(url) ?? idleAttachmentProgress$;
  const percent = useGet(percent$);
  return <ProgressRing label={label} percent={percent} className={className} />;
}
