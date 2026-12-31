import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Button,
  Dialog,
  DialogContent,
  DialogTitle,
  DialogTrigger,
  useMediaQuery,
} from "@okouai/ui";
import { useLastResolved } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";

export function CampaignEntry({
  className,
}: {
  readonly className: string | undefined;
}) {
  const switches = useLastResolved(featureSwitches$);
  const { t } = useTranslation();
  const desktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  if (switches?.[FeatureSwitchKey.ChallengeTemplates] !== true) {
    return null;
  }
  const title = t(($) => {
    return $.chat.capabilityHome.create.campaign;
  });

  return (
    <Dialog disablePointerDismissal>
      <DialogTrigger
        render={<Button className={className} variant="neutral" size="sm" />}
      >
        {title}
      </DialogTrigger>
      <DialogContent
        mode={desktop ? "windowed" : "fullscreen"}
        maxWidth={1440}
        height={1000}
        closeLabel={t(($) => {
          return $.actions.close;
        })}
        aria-describedby={undefined}
        scrollable={false}
        contentClassName="flex flex-col gap-0 p-0"
      >
        <DialogTitle className="truncate py-5 pl-5 pr-16 text-base">
          {title}
        </DialogTitle>
        <iframe
          title={title}
          src={platformStaticAssetUrl(
            "views/okou-page/assets/challenge-studio-db591ec7c272/index.html",
          )}
          sandbox="allow-scripts allow-downloads"
          referrerPolicy="no-referrer"
          className="min-h-0 w-full flex-1 border-0"
        />
      </DialogContent>
    </Dialog>
  );
}
