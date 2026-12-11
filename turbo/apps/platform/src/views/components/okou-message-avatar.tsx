import { okouMessageAvatarStill } from "../../lib/static-assets.ts";
import { cn } from "@okouai/ui";

/**
 * Okou's still portrait. The looping idle portrait decoded and repainted every
 * frame for as long as a reply was on screen, so the chat shows the still
 * frame instead.
 */
export function OkouMessageAvatar({
  size,
  alt = "",
  className,
  ...attributes
}: {
  size: number;
  alt?: string;
  className?: string;
}) {
  return (
    <img
      {...attributes}
      data-okou-avatar=""
      src={okouMessageAvatarStill}
      alt={alt}
      width={size}
      height={size}
      className={cn("shrink-0", className)}
    />
  );
}
