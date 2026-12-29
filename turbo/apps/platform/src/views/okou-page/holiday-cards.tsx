import {
  Button,
  Dialog,
  DialogContent,
  DialogTitle,
  DialogTrigger,
  useMediaQuery,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { holidayDialogChanged$ } from "../../signals/okou-page/website-motion-preview.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";
import { TEMPLATE_CARD } from "./template-card.tsx";

export function holidayAsset(file: string) {
  return platformStaticAssetUrl(
    `views/okou-page/assets/christmas-studio-ac28cb8274e0/${file}`,
  );
}

const editorUrl = platformStaticAssetUrl(
  "views/okou-page/assets/christmas-cards-f9e5ca1033e7/index.html",
);

function christmasEditor(id: number) {
  return `${editorUrl}?card=${String(id)}`;
}

function studioCard<Id extends number>(id: Id) {
  return {
    id,
    cover: holidayAsset(`post/${String(id)}.webp`),
    height: 720,
    editor: christmasEditor(id),
  };
}

function workshopCard<Id extends number>(
  id: Id,
  layout: "portrait" | "landscape" = "portrait",
) {
  const cover = new URL(
    `/web/assets/christmas/workshop-362d5ad6d021/card-${String(id)}.webp`,
    editorUrl,
  ).href;
  return {
    id,
    cover,
    editor: christmasEditor(id),
    height: layout === "landscape" ? 360 : 720,
  };
}

// The Cards tab of Christmas Workshop, in gallery order. The old Studio
// editor used ID 21 for a different design, so covers need their own source.
export const christmasCards = [
  studioCard(16),
  studioCard(19),
  studioCard(15),
  studioCard(0),
  studioCard(2),
  studioCard(8),
  workshopCard(13),
  studioCard(5),
  studioCard(11),
  studioCard(3),
  studioCard(7),
  studioCard(1),
  studioCard(17),
  studioCard(6),
  studioCard(14),
  studioCard(12),
  studioCard(4),
  studioCard(9),
  workshopCard(21, "landscape"),
  workshopCard(26, "landscape"),
  workshopCard(31, "landscape"),
  workshopCard(20),
  studioCard(10),
] as const;

export function HolidayCards({
  signals,
  designs,
  newYear,
}: {
  readonly designs: readonly {
    id: string | number;
    title: string;
    cover: string;
    height: number;
    editor: string;
  }[];
  readonly newYear: boolean;
  readonly signals: ComposerSignals;
}) {
  const bindCard = useSet(useGet(signals.taskChips.home.bindHolidayCard$));
  const dialogChanged = useSet(holidayDialogChanged$);
  const { t } = useTranslation();
  const desktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  const make = t(($) => {
    return $.chat.holidayTemplates.cards;
  });
  return (
    <section aria-label={make} className="mt-3">
      <h3 className="mb-3 text-base font-medium">{make}</h3>
      <div className="grid grid-cols-3 gap-2 @md:gap-4">
        {designs.map(({ id, title, cover, height, editor }) => {
          return (
            <div key={id}>
              <Dialog onOpenChange={dialogChanged}>
                <DialogTrigger
                  aria-label={`${make} · ${title}`}
                  render={<Button variant="quiet" className={TEMPLATE_CARD} />}
                >
                  <span className="relative block overflow-hidden rounded-xl bg-muted">
                    <img
                      alt=""
                      src={cover}
                      width={540}
                      height={height}
                      loading="lazy"
                      className="h-auto w-full group-hover/tile:scale-[1.04] motion-safe:transition-transform motion-safe:duration-300"
                    />
                    <span
                      aria-hidden
                      className="absolute inset-0 flex items-center justify-center bg-overlay/20 opacity-0 group-focus-visible/tile:opacity-100 group-hover/tile:opacity-100"
                    >
                      <span className="rounded-full bg-background px-3 py-2 text-sm font-medium text-foreground">
                        {make}
                      </span>
                    </span>
                  </span>
                </DialogTrigger>
                <DialogContent
                  mode={desktop ? "windowed" : "fullscreen"}
                  maxWidth="5xl"
                  height={720}
                  closeLabel={t(($) => {
                    return $.actions.close;
                  })}
                  aria-describedby={undefined}
                  scrollable={false}
                  contentClassName="flex flex-col gap-0 p-0"
                >
                  <DialogTitle className="truncate py-5 pl-5 pr-16 text-base">
                    {make}
                  </DialogTitle>
                  <iframe
                    title={title}
                    ref={bindCard}
                    src={editor}
                    data-card-prompt={t(
                      ($) => {
                        return newYear
                          ? $.chat.holidayTemplates.newYearCardPrompt
                          : $.chat.holidayTemplates.cardPrompt;
                      },
                      { url: cover },
                    )}
                    sandbox="allow-scripts allow-same-origin allow-downloads"
                    referrerPolicy="no-referrer"
                    className="min-h-0 w-full flex-1 border-0"
                  />
                </DialogContent>
              </Dialog>
            </div>
          );
        })}
      </div>
    </section>
  );
}
