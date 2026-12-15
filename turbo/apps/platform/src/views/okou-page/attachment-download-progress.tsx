import { ProgressRing } from "@okouai/ui/components/ui/progress-ring";
import { useGet } from "ccstate-react";
import { attachmentDownloadProgress$ } from "../../signals/attachment-download.ts";

export function AttachmentDownloadProgress({
  url,
  label,
  className,
}: {
  readonly url: string;
  readonly label: string;
  readonly className?: string;
}) {
  const progress = useGet(attachmentDownloadProgress$, {
    equalityFn(previous, next) {
      return previous.get(url) === next.get(url);
    },
  });
  return (
    <ProgressRing
      label={label}
      percent={progress.get(url) ?? null}
      className={className}
    />
  );
}
