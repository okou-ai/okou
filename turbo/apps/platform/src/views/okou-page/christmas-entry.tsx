import { platformStaticAssetUrl } from "../../lib/static-assets.ts";
import { useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  christmasTreeHref$,
  mountChristmasEntry$,
  showChristmasIntro$,
} from "../../signals/christmas-entry.ts";

export function ChristmasEntry({
  intro = false,
}: {
  readonly intro?: boolean;
}) {
  const { t } = useTranslation();
  const mount = useSet(mountChristmasEntry$);
  const play = useSet(showChristmasIntro$);
  const link = useLoadable(christmasTreeHref$);
  const href = link.state === "hasData" ? link.data : null;
  return (
    <div ref={mount} className={href ? "contents" : "hidden"}>
      {href && (
        <a
          ref={intro ? play : undefined}
          href={href}
          className="relative z-10 grid size-11 shrink-0 place-items-center rounded-full focus-visible:outline-2 md:size-9"
        >
          <img
            src={platformStaticAssetUrl(
              "christmas-2026-31ca068dac40/christmas-tree-2026-d4.png",
            )}
            className="size-8 md:size-9"
            width={36}
            height={36}
            alt={t(($) => {
              return $.appShell.openChristmasTree;
            })}
          />
          {intro && (
            <svg
              aria-hidden="true"
              viewBox="0 0 32 32"
              className="pointer-events-none absolute left-1/2 top-[18%] size-5 -translate-x-1/2 -translate-y-1/2 opacity-0 md:top-[8%]"
            >
              <path
                fill="#ffdf91"
                d="M16 0Q17 14 30 16Q17 17 16 32Q15 18 2 16Q15 14 16 0"
              />
              <path
                fill="white"
                d="M16 7Q17 15 24 16Q17 17 16 25Q15 17 8 16Q15 15 16 7"
              />
            </svg>
          )}
        </a>
      )}
    </div>
  );
}
