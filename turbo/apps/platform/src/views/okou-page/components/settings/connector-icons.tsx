import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import { cn } from "@okouai/ui";
import { appendCapturedPreviewBypassToUrl } from "../../../../lib/preview-bypass-cookie.ts";
import { resolveApiBaseForTarget } from "../../../../signals/api-base.ts";

/**
 * Builds public icon metadata for a connector served by the catalog icon endpoint.
 *
 * `invertInDarkMode` is `false` because `/api/connector-catalog/:connectorSlug/icon`
 * wraps monochrome marks in an SVG whose `@media (prefers-color-scheme: dark)` rule
 * inverts the mark automatically according to the document's CSS `color-scheme`.
 */
export function connectorCatalogIcon(slug: string): PublicConnectorCatalogIcon {
  const url = new URL(
    connectorCatalogContract.icon.path.replace(
      ":connectorSlug",
      encodeURIComponent(slug),
    ),
    resolveApiBaseForTarget("api"),
  );
  appendCapturedPreviewBypassToUrl(url);
  return {
    url: url.href,
    invertInDarkMode: false,
  };
}

/**
 * Connector mark in a square slot, driven by public catalog display data.
 *
 * The slot holds its size and stays empty until the mark can be drawn: while
 * the catalog entry is still on its way, while the image downloads, and if it
 * fails. The mark then fades in, so a slot changes once. A stand-in glyph read
 * as a wrong logo for as long as the catalog took and made every slot change
 * twice, and the caption or title beside each mark already names the
 * connector.
 */
export function ConnectorIcon({
  icon,
  size,
  className,
  loading = "lazy",
}: {
  icon: PublicConnectorCatalogIcon | undefined;
  size?: number;
  className?: string;
  loading?: "lazy" | "eager";
}) {
  const scaled = icon?.scale !== undefined;
  const resolvedSize = size ?? (className === undefined ? 28 : undefined);

  return (
    <span
      className={cn(
        "inline-flex shrink-0 items-center justify-center",
        scaled && "overflow-hidden",
        className,
      )}
      style={
        resolvedSize === undefined
          ? undefined
          : { width: resolvedSize, height: resolvedSize }
      }
    >
      {icon !== undefined && (
        <img
          key={icon.url}
          src={icon.url}
          alt=""
          decoding="async"
          referrerPolicy="no-referrer"
          // A browsed category is a grid of a whole catalog section, so most
          // of its marks are far below the fold. Without this the largest
          // category opens by requesting every icon it holds at once.
          loading={loading}
          className={cn(
            "block h-full w-full max-h-full max-w-full object-contain",
            "opacity-0 data-[loaded=true]:opacity-100 motion-safe:transition-opacity motion-safe:duration-150 motion-safe:ease-out",
            icon.invertInDarkMode && "dark:invert",
          )}
          style={
            icon.scale === undefined
              ? undefined
              : { transform: `scale(${icon.scale})` }
          }
          onLoad={(event) => {
            event.currentTarget.dataset.loaded = "true";
          }}
          onError={(event) => {
            event.currentTarget.hidden = true;
          }}
        />
      )}
    </span>
  );
}
