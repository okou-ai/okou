import { FeatureSwitchKey } from "./feature-switch-key";
import { FEISHU_PLATFORMS } from "./feishu-platform";
import type { IntegrationChannel } from "./integration-routes";

export const INTEGRATION_SWITCHES: Partial<
  Record<IntegrationChannel, FeatureSwitchKey>
> = {
  wechat: FeatureSwitchKey.WechatIntegration,
  feishu: FEISHU_PLATFORMS.feishu.featureSwitch,
  lark: FEISHU_PLATFORMS.lark.featureSwitch,
};
