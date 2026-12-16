import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  buttonVariants,
  cn,
} from "@okouai/ui";
import { BookOpen } from "lucide-react";
import { publicSiteUrl } from "../../lib/public-site-url.ts";
import { useTranslation } from "react-i18next";

export function RemoteGuideButton({
  variant = "outline",
}: {
  // Outline beside a search field; neutral beside a neutral button.
  readonly variant?: "outline" | "neutral";
}) {
  const { t, i18n } = useTranslation();
  const label = t(($) => {
    return $.remoteAccessGuide.bannerTitle;
  });
  return (
    <TooltipProvider delay={200}>
      <Tooltip>
        <TooltipTrigger
          render={
            <a
              href={publicSiteUrl(
                i18n.resolvedLanguage ?? i18n.language,
                "docs/connectors/remote-access",
              )}
              target="_blank"
              rel="noopener noreferrer"
              aria-label={label}
              className={cn(
                buttonVariants({ variant, size: "icon" }),
                "shrink-0 text-muted-foreground hover:text-foreground",
              )}
            />
          }
        >
          <BookOpen size={16} aria-hidden />
        </TooltipTrigger>
        <TooltipContent>
          <p className="text-xs">{label}</p>
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}
