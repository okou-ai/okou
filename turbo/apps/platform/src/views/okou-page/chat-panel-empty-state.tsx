import { cn } from "@okouai/ui";
import type { ProductIllustrationName } from "../../lib/product-illustrations.ts";
import { ProductIllustration } from "../components/product-illustration.tsx";

/** An illustrated placeholder for a chat header panel with nothing to list. */
export function ChatPanelEmptyState({
  image,
  title,
  description,
  className,
}: {
  readonly image: ProductIllustrationName;
  readonly title: string;
  readonly description: string;
  readonly className?: string;
}) {
  return (
    <div className={cn("flex flex-col items-center text-center", className)}>
      <ProductIllustration name={image} className="h-16 w-24 object-contain" />
      <p className="mt-2 text-sm font-medium text-foreground">{title}</p>
      <p className="mt-0.5 text-[13px] leading-5 text-muted-foreground">
        {description}
      </p>
    </div>
  );
}
