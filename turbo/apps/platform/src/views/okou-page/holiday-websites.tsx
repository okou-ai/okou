import type { BuiltinWebsiteTemplateItem } from "@okouai/api-contracts/contracts/builtin-templates";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogTitle,
  DialogTrigger,
  RailViewport as PreviewTrack,
  Textarea,
  useMediaQuery,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { ArrowUpRight, Play } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import {
  bindWebsitePreviews$,
  commitWebsitePreviews$,
  holidayDialogChanged$,
} from "../../signals/okou-page/website-motion-preview.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { websitePreview } from "./composer-template-catalog.ts";
import { RAIL_ROOT_CLASS } from "./rail-boundary.ts";
import { ComposerRailPager } from "./rail-pager.tsx";
import { RailViewport } from "./rail-viewport.tsx";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";
import { TEMPLATE_CARD } from "./template-card.tsx";
import { TEMPLATE_TILE_COVER, TEMPLATE_TILE_MEDIA } from "./template-tile.ts";
import { TemplateCoverImage } from "./website-motion-preview.tsx";

interface Website {
  readonly slug: string;
  readonly title: string;
  readonly description: string;
  readonly sample: string;
  readonly previewUrl: string;
  readonly previewImageUrl: string;
  readonly previewVideoUrl?: string | undefined;
  readonly iframeAllow?: string;
  readonly item: BuiltinWebsiteTemplateItem | undefined;
}
interface WebsiteProps {
  readonly site: Website;
  readonly signals: ComposerSignals;
}

const HOLIDAY_PAGER_TOP =
  "top-[calc(82cqw*9/32)] @md:top-[calc((100cqw-0.75rem)*9/64)] @2xl:top-[calc((100cqw-1.5rem)*3/32)]";

export function HolidayWebsites({
  sites,
  signals,
}: {
  readonly sites: readonly Website[];
  readonly signals: ComposerSignals;
}) {
  const bindPreviews = useSet(bindWebsitePreviews$);
  const commitPreviews = useSet(commitWebsitePreviews$);
  const revision = sites
    .map((site) => {
      return site.slug;
    })
    .join(",");
  return (
    <div className={RAIL_ROOT_CLASS} data-rail-root="">
      <RailViewport
        data-rail="holiday"
        contentRevision={revision}
        className="snap-x snap-mandatory overflow-x-auto scroll-smooth motion-reduce:scroll-auto [scrollbar-width:none] [&::-webkit-scrollbar]:hidden"
      >
        <PreviewTrack
          data-rail-track=""
          className="flex w-max gap-3"
          contentRevision={revision}
          onViewportMount={bindPreviews}
          onContentCommit={commitPreviews}
        >
          {sites.map((site) => {
            return (
              <WebsiteTile key={site.slug} site={site} signals={signals} />
            );
          })}
        </PreviewTrack>
      </RailViewport>
      <ComposerRailPager side="back" className={HOLIDAY_PAGER_TOP} />
      <ComposerRailPager side="forward" className={HOLIDAY_PAGER_TOP} />
    </div>
  );
}

function WebsiteTile({ site, signals }: WebsiteProps) {
  const { t } = useTranslation();
  const dialogChanged = useSet(holidayDialogChanged$);
  const desktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  return (
    <Dialog onOpenChange={dialogChanged}>
      <div className="w-[82cqw] shrink-0 snap-start @md:w-[calc((100cqw-0.75rem)/2)] @2xl:w-[calc((100cqw-1.5rem)/3)]">
        <DialogTrigger
          aria-label={site.title}
          render={<Button variant="quiet" className={TEMPLATE_CARD} />}
        >
          <span className={`${TEMPLATE_TILE_MEDIA} block aspect-video`}>
            <span className={TEMPLATE_TILE_COVER}>
              <TemplateCoverImage
                coverUrl={site.previewImageUrl}
                previewVideoUrl={site.previewVideoUrl}
              />
            </span>
            <span
              aria-hidden
              className="absolute inset-0 flex items-center justify-center bg-black/20 opacity-0 group-hover/tile:opacity-100 group-focus-visible/tile:opacity-100 motion-safe:transition-opacity"
            >
              <span className="flex items-center gap-1.5 rounded-full bg-background px-3 py-2 text-sm font-medium text-foreground">
                <Play aria-hidden className="fill-current" />
                {t(($) => {
                  return $.chat.holidayTemplates.tryIt;
                })}
              </span>
            </span>
          </span>
        </DialogTrigger>
        <div className="mt-2 flex items-center justify-between gap-2">
          <span className="min-w-0 truncate text-sm font-medium">
            {site.title}
          </span>
          <DialogTrigger
            aria-label={t(
              ($) => {
                return $.chat.templates.useTemplate;
              },
              {
                title: site.title,
              },
            )}
            render={
              <Button
                variant="outline"
                size="xs"
                className="shrink-0 text-xs"
              />
            }
          >
            {t(($) => {
              return $.artifacts.templates.useThisTemplate;
            })}
          </DialogTrigger>
        </div>
        <p className="mt-0.5 line-clamp-2 text-xs leading-5 text-muted-foreground">
          {site.description}
        </p>
      </div>
      <DialogContent
        mode={desktop ? "windowed" : "fullscreen"}
        maxWidth={1200}
        height={760}
        closeLabel={t(($) => {
          return $.actions.close;
        })}
        aria-describedby={undefined}
        initialFocus={(type) => {
          if (desktop && type !== "touch") {
            return document.getElementById(`holiday-${site.slug}`);
          }
          return false;
        }}
        contentClassName="flex flex-col gap-0 p-0 md:flex-row"
      >
        <div className="mx-3 mt-14 min-h-64 flex-1 overflow-hidden rounded-xl bg-muted md:my-4 md:ml-4 md:mr-0 md:min-w-0">
          <iframe
            title={site.title}
            src={site.previewUrl}
            referrerPolicy="no-referrer"
            sandbox={
              site.item
                ? "allow-scripts allow-same-origin"
                : "allow-scripts allow-same-origin allow-downloads"
            }
            allow={site.iframeAllow}
            className="block size-full border-0"
          />
        </div>
        <WebsiteBrief site={site} signals={signals} />
      </DialogContent>
    </Dialog>
  );
}

function WebsiteBrief({ site, signals }: WebsiteProps) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.holidayTemplates;
    },
    { returnObjects: true },
  );
  const { home, websiteExamples } = signals.taskChips;
  const requests = useGet(home.holidayRequests$);
  const setRequests = useSet(home.holidayRequests$);
  const request = requests.get(site.slug) ?? "";
  const choose = useSet(websiteExamples.choose$);
  const applyReference = useSet(home.useWebsiteExample$);
  const lifetime = useGet(pageSignal$);
  const update = (value: string) => {
    setRequests((before) => {
      return new Map(before).set(site.slug, value);
    });
  };
  const apply = () => {
    const text = request.trim();
    if (!text) {
      return;
    }
    if (site.item) {
      detach(
        choose(websitePreview(site.item), text, true, lifetime),
        Reason.DomCallback,
      );
      return;
    }
    const reference = t(
      ($) => {
        return $.chat.holidayTemplates.reference;
      },
      {
        title: site.title,
        url: site.previewUrl,
      },
    );
    detach(
      applyReference(`${reference}\n${text}`, true, lifetime),
      Reason.DomCallback,
    );
  };
  return (
    <div className="shrink-0 p-4 md:w-80 md:overflow-y-auto md:p-6 lg:w-96">
      <div className="flex items-center justify-between gap-2 md:block">
        <DialogTitle className="min-w-0 truncate leading-6 md:pr-9">
          {site.title}
        </DialogTitle>
        <p className="mt-2 hidden text-sm text-muted-foreground md:block">
          {site.description}
        </p>
        <a
          href={site.previewUrl}
          target="_blank"
          rel="noopener noreferrer"
          className="inline-flex shrink-0 items-center gap-1 text-sm text-muted-foreground hover:text-foreground md:mt-2"
        >
          {copy.open}
          <ArrowUpRight size={15} aria-hidden />
        </a>
      </div>
      <div className="mt-3 mb-1 flex min-h-7 items-center justify-between md:mt-6">
        <label htmlFor={`holiday-${site.slug}`} className="text-sm font-medium">
          {copy.request}
        </label>
        {!request.trim() && (
          <Button
            variant="link"
            type="button"
            size="xs"
            className="px-0 text-xs"
            onClick={() => {
              update(site.sample);
            }}
          >
            {copy.fill}
          </Button>
        )}
      </div>
      <Textarea
        id={`holiday-${site.slug}`}
        rows={3}
        className="resize-none md:min-h-36"
        placeholder={copy.hint}
        value={request}
        onChange={(event) => {
          update(event.currentTarget.value);
        }}
      />
      <DialogClose
        disabled={!request.trim()}
        render={<Button type="button" className="mt-3 w-full" />}
        onClick={apply}
      >
        {t(($) => {
          return $.artifacts.library.addToChat;
        })}
      </DialogClose>
    </div>
  );
}
