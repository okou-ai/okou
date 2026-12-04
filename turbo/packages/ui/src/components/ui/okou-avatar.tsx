import type { ImgHTMLAttributes } from "react";
import { cn } from "../../lib/utils";

const OKOU_AVATAR_ASSET_BASE =
  "https://static.okou.io/platform/views/okou-page/assets/okou-avatar";

type OkouAvatarMood = "idle" | "happy";

const OKOU_AVATAR_ASSETS = {
  idle: {
    withBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/still-03b2c9a3000b.webp`,
      animated: `${OKOU_AVATAR_ASSET_BASE}/idle-e3e2058fcf50.webp`,
    },
    withoutBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/idle-nobg-still-1ea53ab507e7.webp`,
      animated: `${OKOU_AVATAR_ASSET_BASE}/idle-nobg-75d73759fa11.webp`,
    },
  },
  happy: {
    withBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/happy-still-42a3587debb5.webp`,
      animated: `${OKOU_AVATAR_ASSET_BASE}/happy-642ece1eb71c.webp`,
    },
    withoutBackground: {
      still: `${OKOU_AVATAR_ASSET_BASE}/happy-nobg-still-1966e955efd8.webp`,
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
   * `animated` serves the animated WebP when reduced motion is not requested;
   * `static` serves the still WebP frame.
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
  motion = "animated",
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
        media="(prefers-reduced-motion: no-preference)"
        srcSet={assets.animated}
      />
      {portrait}
    </picture>
  );
}

export { OkouAvatar, type OkouAvatarProps, type OkouAvatarMood };
