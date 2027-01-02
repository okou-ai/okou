import { DialogClose, IconButton, cn } from "@okouai/ui";
import { X } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ProductIllustrationName } from "../../lib/product-illustrations.ts";
import { ProductIllustration } from "./product-illustration.tsx";

/**
 * The illustrated band a dialog can open with, full bleed to its top edge. The
 * margins cancel the dialog body's own `p-6`.
 */
export function DialogIllustrationBand({
  name,
  className,
}: {
  readonly name: ProductIllustrationName;
  readonly className?: string;
}) {
  return (
    <div
      aria-hidden="true"
      className={cn(
        "-mx-6 -mt-6 flex h-44 items-center justify-center bg-illustration-canvas",
        className,
      )}
    >
      <ProductIllustration
        name={name}
        decoding="async"
        className="h-36 w-auto max-w-full object-contain"
      />
    </div>
  );
}

/**
 * The close control for a dialog that opens with a band. The band keeps its
 * paper in both themes, so the control keeps its ink.
 */
export function DialogIllustrationClose() {
  const { t } = useTranslation();
  return (
    <DialogClose
      render={
        <IconButton
          type="button"
          aria-label={t(($) => {
            return $.actions.close;
          })}
          className="absolute top-4 right-4 text-brand-dark-gray hover:bg-brand-charcoal/5 hover:text-brand-charcoal"
        />
      }
    >
      <X aria-hidden="true" size={18} />
    </DialogClose>
  );
}
