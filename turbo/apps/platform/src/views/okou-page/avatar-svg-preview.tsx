import { cn } from "@okouai/ui";
import {
  AVATAR_ARTWORK_SLOT,
  AVATAR_HEAD_SLOT,
  avatarSvgComposition,
  avatarSvgContentTransform,
  type ResolvedAvatarSvgConfig,
} from "./avatar-svg-utils.ts";

interface AvatarSvgPreviewProps {
  config: ResolvedAvatarSvgConfig;
  size?: number;
  className?: string;
  alt?: string;
  "data-testid"?: string;
}

/**
 * Renders a composite avatar by layering neck, head, and sweater SVG images.
 */
export function AvatarSvgPreview({
  config,
  size,
  className,
  alt,
  "data-testid": testId,
}: AvatarSvgPreviewProps) {
  const composition = avatarSvgComposition(config);
  const { behind, head, front, headOffsetY } = composition;
  const transform = avatarSvgContentTransform(composition);
  const layerClassName = "absolute inset-0 h-full w-full object-cover";
  const layer = (src: string) => {
    return <img key={src} alt="" src={src} className={layerClassName} />;
  };

  return (
    <div
      className={cn("relative overflow-hidden", className)}
      style={size ? { width: size, height: size } : undefined}
      {...(alt ? { role: "img", "aria-label": alt } : undefined)}
      data-testid={testId}
    >
      <div
        {...AVATAR_ARTWORK_SLOT}
        className="absolute inset-0"
        style={transform ? { transform } : undefined}
      >
        {behind.map(layer)}
        <div
          {...AVATAR_HEAD_SLOT}
          className="absolute inset-0"
          style={{
            transform: `translateY(${headOffsetY}%)`,
          }}
        >
          {head.map(layer)}
        </div>
        {front.map(layer)}
      </div>
    </div>
  );
}
