import type { ReactNode } from "react";
import {
  DialogStep,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";

export function RemoteEditorFrame({
  title,
  description,
  onClose,
  children,
}: {
  readonly title: ReactNode;
  readonly description?: ReactNode;
  readonly onClose: () => void;
  readonly children: ReactNode;
}) {
  return (
    <DialogStep
      maxWidth="lg"
      scrollable={false}
      contentClassName="flex flex-col"
      onOpenChange={(open) => {
        if (!open) {
          onClose();
        }
      }}
    >
      <DialogHeader className="shrink-0 gap-2.5 text-left">
        <div className="flex items-center justify-between gap-3 pr-8">
          <DialogTitle className="min-w-0 break-words">{title}</DialogTitle>
        </div>
        {description && <DialogDescription>{description}</DialogDescription>}
      </DialogHeader>
      {children}
    </DialogStep>
  );
}
