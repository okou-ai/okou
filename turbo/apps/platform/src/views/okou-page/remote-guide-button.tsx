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

export function RemoteGuideButton() {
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
                buttonVariants({ variant: "outline", size: "icon" }),
                "shrink-0 text-muted-foreground hover:text-foreground",
              )}
            />
          }
        >
          <BookOpen size={15} aria-hidden />
        </TooltipTrigger>
        <TooltipContent>
          <p className="text-xs">{label}</p>
        </TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}
