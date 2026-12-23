import {
  Button,
  Dialog,
  DialogContent,
  DialogTitle,
  DialogTrigger,
  useMediaQuery,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";
import { TEMPLATE_CARD } from "./template-card.tsx";

export function holidayAsset(file: string) {
  return platformStaticAssetUrl(
    `views/okou-page/assets/christmas-studio-764b3a49e288/${file}`,
  );
}

// North Pole Post design IDs, in display order.
const designs = [
  [8, "The Holiday Issue", "圣诞杂志封面"],
  [18, "By the Fire", "壁炉旁"],
  [3, "Bear Hugs", "小熊的拥抱"],
  [21, "Kitten Post", "小猫来信"],
  [2, "A Little Snow", "飘雪水晶球"],
  [0, "The Tree Incident", "圣诞树疑案"],
  [11, "On the Tree", "树上的照片"],
  [5, "Jingle Disco", "圣诞舞会"],
  [6, "The Bookshop", "冬日书店"],
  [16, "Christmas Express", "北极列车票"],
  [4, "After Dark", "平安夜邀请函"],
  [12, "Gingerbread Duo", "姜饼搭档"],
  [10, "Sleigh Bells", "雪橇铃声"],
  [19, "Elf of the Year", "年度小精灵"],
  [14, "Stocking Stuffers", "圣诞袜"],
  [15, "Reindeer Cam", "驯鹿合影"],
  [17, "The Nutcracker", "胡桃夹子"],
  [1, "Santa’s IOU", "圣诞兑换券"],
  [9, "Santa’s Secret", "圣诞老人的秘密"],
  [7, "Sweater Weather", "圣诞毛衣"],
] as const;

export function HolidayCards() {
  const { t, i18n } = useTranslation();
  const desktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  const chinese = i18n.language.startsWith("zh");
  const make = t(($) => {
    return $.chat.holidayTemplates.cards;
  });
  return (
    <section aria-label={make} className="mt-3">
      <h3 className="mb-3 text-base font-medium">{make}</h3>
      <div className="grid grid-cols-3 gap-2 @md:gap-4">
        {designs.map(([id, name, localized]) => {
          const title = chinese ? localized : name;
          return (
            <div key={id}>
              <Dialog>
                <DialogTrigger
                  aria-label={`${make} · ${title}`}
                  render={<Button variant="quiet" className={TEMPLATE_CARD} />}
                >
                  <span className="relative block overflow-hidden rounded-xl bg-muted">
                    <img
                      alt=""
                      src={holidayAsset(`post/${String(id)}.webp`)}
                      width={600}
                      height={800}
                      loading="lazy"
                      className="h-auto w-full group-hover/tile:scale-[1.04] motion-safe:transition-transform motion-safe:duration-300"
                    />
                    <span
                      aria-hidden
                      className="absolute inset-0 flex items-center justify-center bg-black/20 opacity-0 group-focus-visible/tile:opacity-100 group-hover/tile:opacity-100 motion-safe:transition-opacity"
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
                    src={holidayAsset(
                      `post/index.html?card=${String(id)}&lang=${chinese ? "zh" : "en"}`,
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
