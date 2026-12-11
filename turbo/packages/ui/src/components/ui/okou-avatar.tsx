import type { ImgHTMLAttributes } from "react";
import { cn } from "../../lib/utils";

const OKOU_AVATAR_ASSET_BASE =
  "https://static.okou.io/platform/views/okou-page/assets/okou-avatar";

type OkouAvatarMood = "idle" | "happy";

const OKOU_AVATAR_ASSETS = {
  idle: {
    withBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/still-03b2c9a3000b.webp`,
      animatedAvif: `${OKOU_AVATAR_ASSET_BASE}/idle-2025fdf1ed37.avif`,
      animated: `${OKOU_AVATAR_ASSET_BASE}/idle-e3e2058fcf50.webp`,
    },
    withoutBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/idle-nobg-still-1ea53ab507e7.webp`,
      animatedAvif: `${OKOU_AVATAR_ASSET_BASE}/idle-nobg-1f0725fba13d.avif`,
      animated: `${OKOU_AVATAR_ASSET_BASE}/idle-nobg-75d73759fa11.webp`,
    },
  },
  happy: {
    withBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/happy-still-42a3587debb5.webp`,
      animatedAvif: `${OKOU_AVATAR_ASSET_BASE}/happy-1a0911e1a699.avif`,
      animated: `${OKOU_AVATAR_ASSET_BASE}/happy-642ece1eb71c.webp`,
    },
    withoutBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/happy-nobg-still-1966e955efd8.webp`,
      animatedAvif: `${OKOU_AVATAR_ASSET_BASE}/happy-nobg-7031268db4cc.avif`,
      animated: `${OKOU_AVATAR_ASSET_BASE}/happy-nobg-6d6591281f2f.webp`,
    },
  },
} as const;

interface OkouAvatarProps extends Omit<
  ImgHTMLAttributes<HTMLImageElement>,
  "children" | "src" | "srcSet" | "alt" | "width" | "height" | "role"
> {
  /** Rendered size in px. Omit when the caller sizes the avatar with classes. */
  size?: number;
  /** Avatar mood. Defaults to `idle`. */
  mood?: OkouAvatarMood;
  /**
   * `static` (the default) serves the still WebP frame. `animated` serves the
   * animated AVIF (with animated WebP fallback) when reduced motion is not
   * requested; the browser decodes and repaints it every frame, so keep it to
   * short-lived moments rather than an avatar that stays on screen.
   */
  motion?: "animated" | "static";
  /** Show the brand texture behind the figure. Defaults to true. */
  background?: boolean;
  /** Accessible name. Omit it when adjacent text already names Okou. */
  label?: string;
}

function OkouAvatar({
  size,
  mood = "idle",
  motion = "static",
  background = true,
  label,
  className,
  ...rest
}: OkouAvatarProps) {
  const assets =
    OKOU_AVATAR_ASSETS[mood][
      background ? "withBackground" : "withoutBackground"
    ];
  const portrait = (
    <img
      {...rest}
      src={assets.still}
      alt={label ?? ""}
      aria-hidden={label ? undefined : true}
      width={size}
      height={size}
      data-okou-avatar={motion}
      className={cn("shrink-0", className)}
    />
  );
  if (motion === "static") {
    return portrait;
  }
  return (
    <picture className="contents">
      <source
        className="hidden"
        type="image/avif"
        media="(prefers-reduced-motion: no-preference)"
        srcSet={assets.animatedAvif}
      />
      <source
        className="hidden"
        media="(prefers-reduced-motion: no-preference)"
        srcSet={assets.animated}
      />
      {portrait}
    </picture>
  );
}

export { OkouAvatar, type OkouAvatarProps, type OkouAvatarMood };
