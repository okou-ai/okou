import { platformStaticAssetUrl } from "./static-assets.ts";

/**
 * The product illustration set, drawn to one brief in the brand illustration
 * style.
 *
 * A picture that sits on the page ground has a light and a dark file, because
 * its outline has to stay visible on both. A picture with only a light file is
 * printed on paper: its surface, such as `bg-illustration-canvas`, keeps the
 * same value in both themes.
 *
 * Every file name carries its own content hash. `static.okou.io` caches for a
 * year, so a redrawn picture lands on a new path instead of serving stale.
 */
const PRODUCT_ILLUSTRATIONS = {
  "empty-chat": {
    width: 432,
    height: 288,
    light: "empty-chat-2d5ab71c2924.webp",
    dark: "empty-chat-dark-fcd72e8975a7.webp",
  },
  "empty-artifact": {
    width: 432,
    height: 288,
    light: "empty-artifact-6e03fd765ce6.webp",
    dark: "empty-artifact-dark-520803849651.webp",
  },
  "empty-artifact-compact": {
    width: 288,
    height: 192,
    light: "empty-artifact-compact-1278e7bfbc9c.webp",
    dark: "empty-artifact-compact-dark-db8bb72c2579.webp",
  },
  "empty-mail": {
    width: 288,
    height: 192,
    light: "empty-mail-e78ec3cdcec1.webp",
    dark: "empty-mail-dark-2e5d8604e5bf.webp",
  },
  "empty-automations": {
    width: 432,
    height: 288,
    light: "empty-automations-423f0f8e2efd.webp",
    dark: "empty-automations-dark-d023f9561375.webp",
  },
  "empty-automations-compact": {
    width: 288,
    height: 192,
    light: "empty-automations-compact-ab728f8f1647.webp",
    dark: "empty-automations-compact-dark-25c89c465842.webp",
  },
  "empty-search": {
    width: 432,
    height: 288,
    light: "empty-search-093896b04f51.webp",
    dark: "empty-search-dark-4118ac6be1ad.webp",
  },
  "empty-workflow": {
    width: 432,
    height: 288,
    light: "empty-workflow-502dba38c0dc.webp",
    dark: "empty-workflow-dark-1eeac8883efc.webp",
  },
  "empty-usage": {
    width: 432,
    height: 288,
    light: "empty-usage-e19a632611d3.webp",
    dark: "empty-usage-dark-f384da1baeb9.webp",
  },
  "empty-connector": {
    width: 432,
    height: 288,
    light: "empty-connector-42988adeb352.webp",
    dark: "empty-connector-dark-342e69b2db4a.webp",
  },
  "git-clean": {
    width: 288,
    height: 192,
    light: "git-clean-08efacd6ae44.webp",
    dark: "git-clean-dark-8ab32e489b43.webp",
  },
  "agent-no-computer": {
    width: 720,
    height: 480,
    light: "agent-no-computer-9b47d86a68b9.webp",
  },
  "agent-setup": {
    width: 576,
    height: 384,
    light: "agent-setup-8f43336d9b6c.webp",
    dark: "agent-setup-dark-3382e8730e3d.webp",
  },
  "agent-install": {
    width: 288,
    height: 192,
    light: "agent-install-1e9079db1a63.webp",
    dark: "agent-install-dark-c901b7b4ff16.webp",
  },
  "agent-session-unavailable": {
    width: 576,
    height: 384,
    light: "agent-session-unavailable-47a17677fe76.webp",
    dark: "agent-session-unavailable-dark-67a5612697d3.webp",
  },
  "device-offline": {
    width: 576,
    height: 384,
    light: "device-offline-61ec6d3ca9a1.webp",
    dark: "device-offline-dark-477301ef8a1d.webp",
  },
  "computer-install": {
    width: 624,
    height: 384,
    light: "computer-install-bceccb042dd3.webp",
    dark: "computer-install-dark-4b7a17339a7c.webp",
  },
  "browser-blank": {
    width: 432,
    height: 288,
    light: "browser-blank-e159afe1c596.webp",
    dark: "browser-blank-dark-09088a980315.webp",
  },
  "browser-disconnected": {
    width: 432,
    height: 288,
    light: "browser-disconnected-609df8069828.webp",
    dark: "browser-disconnected-dark-903a3b264f72.webp",
  },
  "browser-not-live": {
    width: 432,
    height: 288,
    light: "browser-not-live-50c874657cec.webp",
    dark: "browser-not-live-dark-94fc5ebc33f7.webp",
  },
  "take-a-breather": {
    width: 576,
    height: 351,
    light: "take-a-breather-b92ed7f65424.webp",
    dark: "take-a-breather-dark-08d1a06da323.webp",
  },
  "letter-stamp": {
    width: 180,
    height: 132,
    light: "letter-stamp-c0da99546e81.webp",
  },
  "startup-reconnect": {
    width: 624,
    height: 624,
    light: "startup-reconnect-c74ec483564f.webp",
    dark: "startup-reconnect-dark-4c023c8fe652.webp",
  },
  "switch-account": {
    width: 432,
    height: 432,
    light: "switch-account-5d785b17da52.webp",
    dark: "switch-account-dark-b7be45266afe.webp",
  },
  "pay-as-you-go": {
    width: 720,
    height: 480,
    light: "pay-as-you-go-25b52d1ceb2a.webp",
  },
  "holiday-offer": {
    width: 768,
    height: 528,
    light: "holiday-offer-81c3d0a24bb4.webp",
  },
  "plan-pro": {
    width: 168,
    height: 168,
    light: "plan-pro-880326f90035.webp",
    dark: "plan-pro-dark-3e7603f12988.webp",
  },
  "plan-team": {
    width: 168,
    height: 168,
    light: "plan-team-c3c9fc2f6baf.webp",
    dark: "plan-team-dark-0247e3fd158b.webp",
  },
  "plan-enterprise": {
    width: 168,
    height: 168,
    light: "plan-enterprise-ae307b07196a.webp",
    dark: "plan-enterprise-dark-9860856c2017.webp",
  },
  "get-started-channel": {
    width: 624,
    height: 435,
    light: "get-started-channel-61e0065e3041.webp",
  },
  "get-started-invite": {
    width: 762,
    height: 454,
    light: "get-started-invite-19f4496f1b5b.webp",
  },
  "get-started-checkin": {
    width: 588,
    height: 564,
    light: "get-started-checkin-4b293f22b1b3.webp",
  },
  "onboarding-choice": {
    width: 432,
    height: 288,
    light: "onboarding-choice-7feda8447cd4.webp",
    dark: "onboarding-choice-dark-be5acac8b830.webp",
  },
  "onboarding-role": {
    width: 432,
    height: 288,
    light: "onboarding-choice-da3254a781d8.webp",
    dark: "onboarding-choice-dark-45571ccdddab.webp",
  },
  "builder-cloud": {
    width: 720,
    height: 480,
    light: "builder-cloud-d9d85db27ae7.webp",
    dark: "builder-cloud-dark-bfff49f83888.webp",
  },
  "builder-theme": {
    width: 720,
    height: 480,
    light: "builder-theme-88ab2377500d.webp",
    dark: "builder-theme-dark-5753e08a4a6e.webp",
  },
  "builder-goals": {
    width: 720,
    height: 480,
    light: "builder-goals-335ba3ff878d.webp",
    dark: "builder-goals-dark-c73f034308d6.webp",
  },
  "builder-device": {
    width: 720,
    height: 480,
    light: "builder-device-03b6ddce69a5.webp",
    dark: "builder-device-dark-d55a8aacdd7e.webp",
  },
  "builder-apps": {
    width: 720,
    height: 480,
    light: "builder-apps-046762d2ce49.webp",
    dark: "builder-apps-dark-e344efde0f70.webp",
  },
  "onboarding-compliance": {
    width: 426,
    height: 336,
    light: "onboarding-compliance-8ada74944426.webp",
    dark: "onboarding-compliance-dark-ce077df610d5.webp",
  },
  "onboarding-skip-sources": {
    width: 672,
    height: 624,
    light: "onboarding-skip-sources-ea0b6325f770.webp",
    dark: "onboarding-skip-sources-dark-4b7959066d75.webp",
  },
  "onboarding-ready": {
    width: 1560,
    height: 480,
    light: "onboarding-ready-1c69739cc912.webp",
    dark: "onboarding-ready-dark-8f62c4dade95.webp",
  },
  "onboarding-passkey": {
    width: 1260,
    height: 945,
    light: "onboarding-passkey-9709fe3e634f.webp",
    dark: "onboarding-passkey-dark-99dc8d3ad29f.webp",
  },
  "onboarding-passkey-added": {
    width: 1260,
    height: 945,
    light: "onboarding-passkey-added-82a38aa1ec83.webp",
    dark: "onboarding-passkey-added-dark-99b3027b8cfc.webp",
  },
  "privacy-work": {
    width: 252,
    height: 144,
    light: "privacy-work-3a6b96f5df11.png",
  },
  "privacy-cloud": {
    width: 252,
    height: 144,
    light: "privacy-cloud-b5f2ee2c4fd2.png",
  },
  "privacy-peek": {
    width: 252,
    height: 144,
    light: "privacy-peek-ed29520c7dae.png",
  },
  "onboarding-passkey-motion": {
    width: 840,
    height: 630,
    light: "onboarding-passkey-motion-6b32c3ada99a.webp",
    dark: "onboarding-passkey-motion-dark-d556c2039861.webp",
  },
  "onboarding-passkey-added-motion": {
    width: 840,
    height: 630,
    light: "onboarding-passkey-added-motion-f19e2688619a.webp",
    dark: "onboarding-passkey-added-motion-dark-459778a1fc2a.webp",
  },
} as const satisfies Record<
  string,
  {
    readonly width: number;
    readonly height: number;
    readonly light: string;
    readonly dark?: string;
  }
>;

export type ProductIllustrationName = keyof typeof PRODUCT_ILLUSTRATIONS;

export function productIllustration(
  name: ProductIllustrationName,
  theme: "light" | "dark",
) {
  const art = PRODUCT_ILLUSTRATIONS[name];
  const file = theme === "dark" && "dark" in art ? art.dark : art.light;
  return {
    src: platformStaticAssetUrl(`views/okou-page/assets/illustrations/${file}`),
    width: art.width,
    height: art.height,
  };
}
