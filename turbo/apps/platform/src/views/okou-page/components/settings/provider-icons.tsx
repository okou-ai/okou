import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import type { ModelProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { platformOkouMarkDarkImg } from "../../../../lib/static-assets.ts";
import { ConnectorIcon } from "./connector-icons.tsx";
import { settingsIcon } from "./settings-icon-assets.ts";

const PROVIDER_ICONS: Readonly<
  Partial<Record<ModelProviderType, PublicConnectorCatalogIcon>>
> = Object.freeze({
  "claude-code-oauth-token": settingsIcon("anthropic"),
  "codex-oauth-token": settingsIcon("openai"),
  antigravity: settingsIcon("antigravity"),
  "built-in": { url: platformOkouMarkDarkImg, invertInDarkMode: true },
});

// Chat identifies Gemini by model brand. Settings identify the Antigravity account.
const CHAT_MODEL_ICONS = Object.freeze({
  ...PROVIDER_ICONS,
  antigravity: settingsIcon("gemini"),
});

export function ChatModelIcon({
  type,
  size,
  className,
}: {
  type: ModelProviderType | undefined;
  size?: number;
  className?: string;
}) {
  return (
    <ConnectorIcon
      icon={type && CHAT_MODEL_ICONS[type]}
      size={size}
      className={className}
    />
  );
}

export function ProviderIcon({
  type,
  size,
  className,
}: {
  type: ModelProviderType;
  size?: number;
  className?: string;
}) {
  const icon = PROVIDER_ICONS[type];
  if (!icon) {
    return <DefaultIcon size={size ?? 28} />;
  }
  return <ConnectorIcon icon={icon} size={size} className={className} />;
}

function DefaultIcon({ size }: { size: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      className="shrink-0"
    >
      <path
        d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2Zm0 18c-4.41 0-8-3.59-8-8s3.59-8 8-8 8 3.59 8 8-3.59 8-8 8Zm-1-13h2v6h-2Zm0 8h2v2h-2Z"
        fill="currentColor"
        className="text-muted-foreground"
      />
    </svg>
  );
}
