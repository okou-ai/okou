import { BRAND_GUIDES } from "./brand-guide-templates";
import {
  LEGACY_SOCIAL_DESIGNS,
  SOCIAL_DESIGNS,
  SOCIAL_FORMATS,
  socialImageSelection,
} from "./social-image-templates";
import {
  ILLUSTRATION_TEMPLATE_PREVIEW_URLS,
  PRESENTATION_TEMPLATE_EMBED_URLS,
} from "./official-template-preview-urls";
import { HISTORICAL_VIDEO_TEMPLATE_PREVIEW_URLS } from "./historical-video-template-preview-urls";
import {
  WELCOME_THREAD_ASSETS,
  MY_OKOU_WELCOME_THREAD_ASSETS,
} from "./welcome-thread-assets";

// These exact, public publications also need media identity when the App's
// preview deployment does not resolve production okou.app hostnames.
const welcomePreviewContentTypes: Readonly<Record<string, string | undefined>> =
  Object.freeze({
    [WELCOME_THREAD_ASSETS.campaignVisualUrl]: "image/jpeg",
    [WELCOME_THREAD_ASSETS.slackSceneUrl]: "image/png",
    [WELCOME_THREAD_ASSETS.telegramSceneUrl]: "image/png",
    [MY_OKOU_WELCOME_THREAD_ASSETS.myOkouQuickStartUrl]: "text/html",
    [MY_OKOU_WELCOME_THREAD_ASSETS.personalInstructionsUrl]: "image/png",
    [MY_OKOU_WELCOME_THREAD_ASSETS.workflowInstructionsUrl]: "image/png",
    [MY_OKOU_WELCOME_THREAD_ASSETS.workflowSharingUrl]: "image/png",
    "https://welcome-my-okou-20261125.okou.app": "text/html",
    // Keep image paths from the earlier refresh as images in saved messages.
    "https://welcome-my-okou-20261125.okou.app/assets/campaign-visual-b41da7d23fb9.jpg":
      "image/jpeg",
    "https://welcome-my-okou-20261125.okou.app/assets/slack-scene-9ce10cf40647.png":
      "image/png",
    "https://welcome-my-okou-20261125.okou.app/assets/telegram-scene-a83b63a9bd16.png":
      "image/png",
    "https://welcome-my-okou-20261125.okou.app/assets/my-okou-instructions-8ec43cd079ea.png":
      "image/png",
    "https://welcome-my-okou-20261125.okou.app/assets/my-okou-workflow-instructions-5f1222f7d3ea.png":
      "image/png",
    "https://welcome-my-okou-20261125.okou.app/assets/my-okou-workflow-settings-5c32a5d6a9c6.png":
      "image/png",
    // Persisted welcome messages still reference these exact publications.
    "https://static.vm0.io/vm0/welcome-thread/2026-09-17-1e76170cef99/campaign-visual.jpg":
      "image/jpeg",
    "https://static.vm0.io/vm0/welcome-thread/2026-09-17-1e76170cef99/slack-scene.png":
      "image/png",
    "https://static.vm0.io/vm0/welcome-thread/2026-09-17-1e76170cef99/telegram-scene.png":
      "image/png",
    "https://sproutpop-launch-deck-p9jk.okou.app": "text/html",
    "https://coastal-hotel-example.okou.app": "text/html",
    "https://my-okou-quickstart-20261112-review.okou.app": "text/html",
    "https://my-okou-quickstart-20261112-review.okou.app/assets/my-okou-instructions-8ec43cd079ea.png":
      "image/png",
    "https://my-okou-quickstart-20261112-review.okou.app/assets/my-okou-workflow-instructions-5f1222f7d3ea.png":
      "image/png",
    "https://my-okou-quickstart-20261112-review.okou.app/assets/my-okou-workflow-settings-5c32a5d6a9c6.png":
      "image/png",
  });

export function officialTemplatePreviewContentType(
  url: string,
): string | undefined {
  return welcomePreviewContentTypes[url];
}

// The official catalog and welcome assets own these resources. Match complete
// URLs, never a static-host prefix that could admit unrelated executable HTML.
export const officialPreviewUrls = Object.freeze([
  ...new Set([
    ...SOCIAL_DESIGNS.map((design) => {
      return socialImageSelection(design).url;
    }),
    ...LEGACY_SOCIAL_DESIGNS.flatMap((design) => {
      return SOCIAL_FORMATS.map((format) => {
        return socialImageSelection(design, format).url;
      });
    }),
  ]),
  ...BRAND_GUIDES.flatMap(({ cover, pages }) => {
    return [cover, ...pages];
  }),
  ...ILLUSTRATION_TEMPLATE_PREVIEW_URLS,
  ...PRESENTATION_TEMPLATE_EMBED_URLS,
  ...HISTORICAL_VIDEO_TEMPLATE_PREVIEW_URLS,
  WELCOME_THREAD_ASSETS.campaignVisualUrl,
  WELCOME_THREAD_ASSETS.slackSceneUrl,
  WELCOME_THREAD_ASSETS.telegramSceneUrl,
  WELCOME_THREAD_ASSETS.modelTiersUrl,
  WELCOME_THREAD_ASSETS.workflowTemplatePickerUrl,
  WELCOME_THREAD_ASSETS.newAgentDialogUrl,
  WELCOME_THREAD_ASSETS.presentationArtifactUrl,
  WELCOME_THREAD_ASSETS.websiteArtifactUrl,
  WELCOME_THREAD_ASSETS.quickStartUrl,
  ...Object.keys(welcomePreviewContentTypes),
]);

export function isOfficialTemplatePreviewUrl(url: string): boolean {
  return officialPreviewUrls.includes(url);
}
