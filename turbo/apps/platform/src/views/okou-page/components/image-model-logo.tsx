import { cn } from "@okouai/ui";
import { settingsIconAssetUrl } from "./settings/settings-icon-assets.ts";

// OpenAI and Gemini reuse the marks the provider settings already ship. The
// ByteDance, Recraft, Qwen and FLUX marks are from @lobehub/icons-static-svg
// 1.107.0 (MIT). A mark with no brand colour of its own follows the row's text.

function AssetMark({
  src,
  invertInDark = false,
}: {
  readonly src: string;
  readonly invertInDark?: boolean;
}) {
  return (
    <img
      src={src}
      width={16}
      height={16}
      alt=""
      className={cn("size-4 shrink-0", invertInDark && "dark:invert")}
    />
  );
}

function ByteDanceMark() {
  return (
    <svg viewBox="0 0 24 24" className="size-4 shrink-0" aria-hidden="true">
      <path
        d="M14.944 18.587l-1.704-.445V10.01l1.824-.462c1-.254 1.84-.461 1.88-.453.032 0 .056 2.235.056 4.972v4.973l-.176-.008c-.104 0-.952-.207-1.88-.446z"
        fill="#00C8D2"
      />
      <path
        d="M7 16.542c0-2.736.024-4.98.064-4.98.032-.008.872.2 1.88.454l1.816.461-.016 4.05-.024 4.049-1.632.422c-.896.23-1.736.445-1.856.469L7 21.523v-4.98z"
        fill="#3C8CFF"
      />
      <path
        d="M19.24 12.477c0-9.03.008-9.515.144-9.475.072.024.784.207 1.576.406.792.207 1.576.405 1.744.445l.296.08-.016 8.56-.024 8.568-1.624.414c-.888.23-1.728.437-1.856.47l-.24.055v-9.523z"
        fill="#78E6DC"
      />
      <path
        d="M1 12.509c0-4.678.024-8.505.064-8.505.032 0 .872.207 1.872.454l1.824.461v7.582c0 4.16-.016 7.574-.032 7.574-.024 0-.872.215-1.88.47L1 21.013v-8.505z"
        fill="#325AB4"
      />
    </svg>
  );
}

function RecraftMark() {
  return (
    <svg
      viewBox="0 0 24 24"
      fill="currentColor"
      fillRule="evenodd"
      className="size-4 shrink-0"
      aria-hidden="true"
    >
      <path d="M18.937 16.017h-6.42c4.293-1.067 6.45-3.727 6.45-7.435C18.968 4.01 15.322 1 10.997 1 7.69 1 5.125 3.966 5.125 8.725c0 1.514.309 3.152.71 4.45H3.488L1.201 23h8.598v-6.982L13.906 23H22.8zm-8.366-2.929c-1.064 0-2.09-1.806-2.09-4.41 0-2.465 1.026-4.202 2.09-4.202s2.09 1.736 2.09 4.202c0 2.604-1.026 4.41-2.09 4.41" />
    </svg>
  );
}

function QwenMark() {
  return (
    <svg viewBox="0 0 24 24" className="size-4 shrink-0" aria-hidden="true">
      <path
        d="M19.713 2.825h-5.907c0-.251-.066-.503-.196-.728L12.819.728A1.46 1.46 0 0 0 11.559 0h-1.58c-.52 0-1 .275-1.26.728l-2.42 4.19a1.45 1.45 0 0 0 0 1.453l.791 1.37c.26.448.74.727 1.26.727h11.36c.52 0 1-.275 1.26-.728l.79-1.37a1.45 1.45 0 0 0 0-1.451l-.79-1.37a1.46 1.46 0 0 0-1.26-.728zM.195 9.905l2.951 5.115a1.46 1.46 0 0 0-.531.531l-.791 1.37a1.45 1.45 0 0 0 0 1.452l.79 1.37c.26.448.74.727 1.26.727h4.84c.52 0 1-.275 1.26-.728l.79-1.37a1.45 1.45 0 0 0 0-1.451L5.086 7.083a1.46 1.46 0 0 0-1.26-.728h-1.58c-.52 0-1 .276-1.26.728l-.79 1.37a1.45 1.45 0 0 0 0 1.452m15.888 13.367 2.951-5.115c.217.125.469.196.728.196h1.582c.52 0 1-.275 1.26-.728l.79-1.37a1.45 1.45 0 0 0 0-1.451l-2.42-4.191a1.46 1.46 0 0 0-1.259-.728h-1.582c-.52 0-1 .276-1.259.728l-5.678 9.838a1.45 1.45 0 0 0 0 1.452l.79 1.37c.26.448.74.727 1.26.727h1.582c.52 0 1-.275 1.26-.728z"
        fill="#082DFF"
      />
    </svg>
  );
}

function FluxMark() {
  return (
    <svg
      viewBox="0 0 24 24"
      fill="currentColor"
      fillRule="evenodd"
      className="size-4 shrink-0"
      aria-hidden="true"
    >
      <path d="M0 20.683L12.01 2.5 24 20.683h-2.233L12.009 5.878 3.471 18.806h12.122l1.239 1.877H0z" />
      <path d="M8.069 16.724l2.073-3.115 2.074 3.115H8.069zM18.24 20.683l-5.668-8.707h2.177l5.686 8.707h-2.196zM19.74 11.676l2.13-3.19 2.13 3.19h-4.26z" />
    </svg>
  );
}

const IMAGE_MODEL_VENDOR_LOGOS = {
  OpenAI: () => {
    return <AssetMark src={settingsIconAssetUrl("openai")} invertInDark />;
  },
  Google: () => {
    return <AssetMark src={settingsIconAssetUrl("gemini")} />;
  },
  ByteDance: ByteDanceMark,
  Recraft: RecraftMark,
  Alibaba: QwenMark,
  "Black Forest Labs": FluxMark,
} as const;

export type ImageModelLogoVendor = keyof typeof IMAGE_MODEL_VENDOR_LOGOS;

/** The 16px mark that leads an image model's row in the picker. */
export function ImageModelLogo({
  vendor,
}: {
  readonly vendor: ImageModelLogoVendor;
}) {
  const Logo = IMAGE_MODEL_VENDOR_LOGOS[vendor];
  return (
    <span data-slot="image-model-logo" data-vendor={vendor} className="flex">
      <Logo />
    </span>
  );
}
