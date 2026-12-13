import { computed, type Computed } from "ccstate";
import { logger } from "../../lib/log";
import { resolveSkillRef } from "@okouai/core/github-url";
import { BUILT_IN_SKILLS } from "@okouai/core/built-in-skills";
import { contentBundleSchema } from "@okouai/api-contracts/contracts/content-bundle";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ThreadContext } from "./thread-context.signals";
import type { NamedSkillBundle } from "./run-prompt-and-skills";

const log = logger("api:system-skills");

export function createSystemSkills(
  disabledPaidTools$: Computed<Promise<readonly string[]>>,
  executionPackages$: ThreadContext["executionPackageSources$"],
  featureSwitches$: Computed<Promise<FeatureSwitchContext>>,
) {
  return computed(async (get) => {
    const [disabledPaidTools, packages, features] = await Promise.all([
      get(disabledPaidTools$),
      get(executionPackages$),
      get(featureSwitches$),
    ]);
    if (!packages) {
      return [];
    }
    // The external gen skill unconditionally teaches managed image execution.
    // Other generation types retain their CLI and Agent Tools guidance.
    // computer-use drives `okou remote`, which only exists with Remote Devices.
    const remoteDevicesEnabled = isFeatureEnabled(
      FeatureSwitchKey.RemoteDevices,
      features,
    );
    const skills = BUILT_IN_SKILLS.filter((name) => {
      if (name === "gen") {
        return !disabledPaidTools.includes("image-generation");
      }
      if (name === "computer-use") {
        return remoteDevicesEnabled;
      }
      return true;
    });
    const byUrl = new Map(
      packages.seedSkills.map((skill) => {
        return [skill.url, skill];
      }),
    );
    return skills.flatMap((skillName): readonly NamedSkillBundle[] => {
      // Only a usable bundle matters; the run keeps this pointer whatever the
      // catalog's source version is when the Runner starts.
      const bundle = contentBundleSchema.safeParse(
        byUrl.get(resolveSkillRef(skillName))?.contentBundle,
      );
      if (!bundle.success) {
        log.warn("Seed Skill bundle is unavailable", { skillName });
        return [];
      }
      return [
        {
          name: skillName,
          contentBundle: bundle.data,
        },
      ];
    });
  });
}
