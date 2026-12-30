import { describe, it, expect } from "vitest";
import { FeatureSwitchKey } from "../feature-switch-key";
import {
  isFeatureEnabled,
  getAllFeatureStates,
  filterFeatureSwitchOverrides,
  getFeatureSwitchDescriptions,
  getFeatureSwitchMetadata,
} from "../feature-switch";

describe("FeatureSwitchKey", () => {
  it("uses the canonical switch names", () => {
    expect(FeatureSwitchKey.Dummy).toBe("_dummy");
    expect(FeatureSwitchKey.Lab).toBe("_lab");
    expect(FeatureSwitchKey.FeishuIntegration).toBe("_feishuIntegration");
    expect(FeatureSwitchKey.OkouDebug).toBe("_debug");
    expect(FeatureSwitchKey.RealAgentInPreview).toBe("_realAgentInPreview");
    expect(FeatureSwitchKey.TestOauthConnector).toBe("_testOauthConnector");
    expect(FeatureSwitchKey.DesktopComputers).toBe("desktopComputers");
    expect(FeatureSwitchKey.OkouChromeExtension).toBe("okouChromeExtension");
  });
});

describe("isFeatureEnabled", () => {
  it.each([
    FeatureSwitchKey.GoogleDriveOAuthRemediation,
    FeatureSwitchKey.GoogleSlidesOAuthRemediation,
    FeatureSwitchKey.GoogleDocsOAuthRemediation,
    FeatureSwitchKey.GoogleSheetsOAuthRemediation,
  ])("keeps %s off for staff until explicitly enabled", (key) => {
    const staff = { orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe" };
    expect(
      isFeatureEnabled(FeatureSwitchKey.GoogleOAuthRemediation, staff),
    ).toBe(true);
    expect(isFeatureEnabled(key, staff)).toBe(false);
    expect(isFeatureEnabled(key, {})).toBe(false);
    const states = getAllFeatureStates({
      ...staff,
      overrides: { [key]: true },
    });
    expect(states[FeatureSwitchKey.GoogleDriveOAuthRemediation]).toBe(
      key === FeatureSwitchKey.GoogleDriveOAuthRemediation,
    );
    expect(states[FeatureSwitchKey.GoogleSlidesOAuthRemediation]).toBe(
      key === FeatureSwitchKey.GoogleSlidesOAuthRemediation,
    );
    expect(states[FeatureSwitchKey.GoogleDocsOAuthRemediation]).toBe(
      key === FeatureSwitchKey.GoogleDocsOAuthRemediation,
    );
    expect(states[FeatureSwitchKey.GoogleSheetsOAuthRemediation]).toBe(
      key === FeatureSwitchKey.GoogleSheetsOAuthRemediation,
    );
  });

  it.each([
    FeatureSwitchKey.ChromeWebStoreOAuth,
    FeatureSwitchKey.OkouChromeExtension,
    FeatureSwitchKey.GoogleOAuthRemediation,
    FeatureSwitchKey.ChatExternalLinkCopy,
    FeatureSwitchKey.ChatForms,
    FeatureSwitchKey.ChatMediaQuote,
    FeatureSwitchKey.CollapseLongUserMessages,
    FeatureSwitchKey.ChatMediaGallery,
    FeatureSwitchKey.ChatRunActivity,
    FeatureSwitchKey.UsageSubscriptionTokens,
    FeatureSwitchKey.UnifiedBuildHome,
    FeatureSwitchKey.SessionRestore,
    FeatureSwitchKey.KeepPanelOnNavigation,
    FeatureSwitchKey.WorkspacePanelToggle,
    FeatureSwitchKey.ThreadRecents,
    FeatureSwitchKey.RealtimeDrafts,
    FeatureSwitchKey.RunEstimate,
    FeatureSwitchKey.ArtifactUploadFormat,
    FeatureSwitchKey.ArtifactOpenInGoogleDrive,
    FeatureSwitchKey.ImageModelGuidance,
    FeatureSwitchKey.DesktopWebChat,
    FeatureSwitchKey.DesktopComputers,
    FeatureSwitchKey.FullBleedPresentationPreview,
    FeatureSwitchKey.ComposerRoundControls,
    FeatureSwitchKey.IosComposerTemplates,
  ])("enables %s for staff by default and honors Lab overrides", (key) => {
    const staff = { orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe" };
    for (const [context, enabled] of [
      [{}, false],
      [{ userId: "external-user" }, false],
      [{ orgId: "external-org" }, false],
      [{ userId: "external-user", orgId: "external-org" }, false],
      [{ orgId: "external-org", overrides: { [key]: true } }, true],
      [staff, true],
      [{ ...staff, overrides: { [key]: false } }, false],
    ] as const) {
      expect(isFeatureEnabled(key, context)).toBe(enabled);
      expect(getAllFeatureStates(context)[key]).toBe(enabled);
    }
  });

  it.each([
    [FeatureSwitchKey.GeminiAntigravity, "released"],
    [FeatureSwitchKey.ArtifactThreePointTiming, "internal"],
    [FeatureSwitchKey.ComposerImageCategories, "released"],
    [FeatureSwitchKey.HolidayTemplates, "released"],
    [FeatureSwitchKey.NewYear, "released"],
    [FeatureSwitchKey.PresentationColorThemes, "released"],
    [FeatureSwitchKey.SmoothMailDraftExpansion, "released"],
    [FeatureSwitchKey.ComposerVoiceOnly, "released"],
    [FeatureSwitchKey.AppStoreConnect, "released"],
    [FeatureSwitchKey.LocalCodingAgents, "released"],
  ] as const)("enables %s for everyone and honors overrides", (key, stage) => {
    expect(getFeatureSwitchMetadata()[key].rolloutStage).toBe(stage);
    for (const identity of [
      {},
      { orgId: "external-org" },
      { userId: "external-user", orgId: "external-org" },
      { orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe" },
      { userId: "staff-colleague", orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe" },
      { userId: "staff-colleague", orgId: "external-org" },
    ]) {
      expect(isFeatureEnabled(key, identity)).toBe(true);
      expect(getAllFeatureStates(identity)[key]).toBe(true);
      for (const enabled of [false, true]) {
        const context = { ...identity, overrides: { [key]: enabled } };
        expect(isFeatureEnabled(key, context)).toBe(enabled);
        expect(getAllFeatureStates(context)[key]).toBe(enabled);
      }
    }
  });

  it.each([
    FeatureSwitchKey.WorkflowAsSkills,
    FeatureSwitchKey.ChallengeTemplates,
    FeatureSwitchKey.GooglePostmasterConnector,
  ])("keeps %s opt-in for all workspaces", (key) => {
    expect(getFeatureSwitchMetadata()[key].rolloutStage).toBe("alpha");
    for (const orgId of ["external-org", "org_3ANttyrbWYJk6JKRSTRLEsbsDLe"]) {
      expect(getAllFeatureStates({ orgId })[key]).toBe(false);
      expect(
        getAllFeatureStates({ orgId, overrides: { [key]: true } })[key],
      ).toBe(true);
    }
  });

  it("keeps image preview modes off by default for other users, including staff", () => {
    const key = FeatureSwitchKey.ImagePreviewMode;
    for (const identity of [
      {},
      { userId: "external-user", orgId: "external-org" },
      { userId: "staff-colleague", orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe" },
    ]) {
      expect(isFeatureEnabled(key, identity)).toBe(false);
      expect(getAllFeatureStates(identity)[key]).toBe(false);
    }
  });

  it("keeps reply avatars visible until a user opts in to hiding them", () => {
    const key = FeatureSwitchKey.HideChatReplyAvatar;
    expect(getFeatureSwitchMetadata()[key].rolloutStage).toBe("alpha");
    for (const orgId of ["external-org", "org_3ANttyrbWYJk6JKRSTRLEsbsDLe"]) {
      expect(isFeatureEnabled(key, { orgId })).toBe(false);
      expect(isFeatureEnabled(key, { orgId, overrides: { [key]: true } })).toBe(
        true,
      );
    }
  });

  it("should return true for globally enabled switch", () => {
    expect(isFeatureEnabled(FeatureSwitchKey.Dummy, {})).toBe(true);
  });

  it("should return true for globally enabled switch even with context", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.Dummy, { userId: "any-user" }),
    ).toBe(true);
  });

  it("should return false for disabled switch without context", () => {
    expect(isFeatureEnabled(FeatureSwitchKey.Banking, {})).toBe(false);
  });

  it("should return false for disabled switch with non-matching userId", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.Banking, {
        userId: "some-user",
      }),
    ).toBe(false);
  });

  it("should return true when orgId hash matches enabledOrgIdHashes", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.Lab, {
        orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe",
      }),
    ).toBe(true);
  });

  it("should return false when orgId does not match enabledOrgIdHashes", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.Lab, {
        orgId: "org_nonexistent",
      }),
    ).toBe(false);
  });

  it("should return false when no orgId provided but switch has enabledOrgIdHashes", () => {
    expect(isFeatureEnabled(FeatureSwitchKey.Lab, {})).toBe(false);
  });

  it("should apply user overrides to a staff-default switch", () => {
    const staffOrgId = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
    expect(
      isFeatureEnabled(FeatureSwitchKey.Lab, {
        orgId: staffOrgId,
      }),
    ).toBe(true);
    expect(
      isFeatureEnabled(FeatureSwitchKey.Lab, {
        orgId: staffOrgId,
        overrides: { [FeatureSwitchKey.Lab]: false },
      }),
    ).toBe(false);
    expect(
      isFeatureEnabled(FeatureSwitchKey.Lab, {
        orgId: "org_nonexistent",
        overrides: { [FeatureSwitchKey.Lab]: true },
      }),
    ).toBe(true);
  });

  it("should return true when orgId matches even if userId does not", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.Lab, {
        userId: "non-matching-user",
        orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe",
      }),
    ).toBe(true);
  });
});

describe("getAllFeatureStates", () => {
  it("should return states for all feature switches", () => {
    const states = getAllFeatureStates();
    // Globally enabled switches should be true
    expect(states[FeatureSwitchKey.Dummy]).toBe(true);
  });

  it("should enable switches when orgId matches enabledOrgIdHashes", () => {
    const states = getAllFeatureStates({
      orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe",
    });
    expect(states[FeatureSwitchKey.Lab]).toBe(true);
    // Globally enabled should still be true
    expect(states[FeatureSwitchKey.Dummy]).toBe(true);
    // Switches without org hashes should remain false
    expect(states[FeatureSwitchKey.Banking]).toBe(false);
  });

  it("should return false for switches with orgId hashes when orgId does not match", () => {
    const states = getAllFeatureStates({
      orgId: "org_nonexistent",
    });
    expect(states[FeatureSwitchKey.Lab]).toBe(false);
    expect(states[FeatureSwitchKey.Dummy]).toBe(true);
  });

  it("should reflect the current staff org rollout matrix", () => {
    const staffOrgStates = getAllFeatureStates({
      orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe",
    });
    expect(staffOrgStates[FeatureSwitchKey.FeishuIntegration]).toBe(false);
    expect(staffOrgStates[FeatureSwitchKey.Lab]).toBe(true);
    expect(staffOrgStates[FeatureSwitchKey.OkouDebug]).toBe(false);
    expect(staffOrgStates[FeatureSwitchKey.Banking]).toBe(false);

    const otherOrgStates = getAllFeatureStates({
      orgId: "org_nonexistent",
    });
    expect(otherOrgStates[FeatureSwitchKey.Lab]).toBe(false);
    expect(otherOrgStates[FeatureSwitchKey.OkouDebug]).toBe(false);
    expect(otherOrgStates[FeatureSwitchKey.Banking]).toBe(false);
  });

  it("should apply overrides to enable disabled features", () => {
    const states = getAllFeatureStates({
      overrides: { [FeatureSwitchKey.Banking]: true },
    });
    expect(states[FeatureSwitchKey.Banking]).toBe(true);
    // Non-overridden disabled feature stays false
    expect(states[FeatureSwitchKey.TestOauthConnector]).toBe(false);
  });

  it("should apply overrides to disable enabled features", () => {
    const states = getAllFeatureStates({
      overrides: { [FeatureSwitchKey.Dummy]: false },
    });
    expect(states[FeatureSwitchKey.Dummy]).toBe(false);
    // Non-overridden disabled feature stays false
    expect(states[FeatureSwitchKey.Banking]).toBe(false);
  });

  it("should ignore override keys that are no longer registered", () => {
    const states = getAllFeatureStates({
      overrides: {
        removedFeature: true,
      } as Partial<Record<FeatureSwitchKey, boolean>>,
    });

    expect("removedFeature" in states).toBe(false);
  });
});

describe("feature switch override filtering", () => {
  it("keeps registered overrides when the input also contains unknown keys", () => {
    const switches = Object.fromEntries(
      Object.values(FeatureSwitchKey).map((key) => {
        return [key, true];
      }),
    );

    expect(
      filterFeatureSwitchOverrides({ ...switches, unknownFeature: true }),
    ).toStrictEqual(switches);
  });
});

describe("getFeatureSwitchDescriptions", () => {
  it("should return a record with all feature switch keys", () => {
    const descriptions = getFeatureSwitchDescriptions();
    for (const key of Object.values(FeatureSwitchKey)) {
      expect(descriptions).toHaveProperty(key);
    }
  });

  it("should return a description string for every switch", () => {
    const descriptions = getFeatureSwitchDescriptions();
    for (const key of Object.values(FeatureSwitchKey)) {
      expect(descriptions[key]).toEqual(expect.any(String));
    }
  });
});

describe("getFeatureSwitchMetadata", () => {
  it("should return display metadata for every switch", () => {
    const metadata = getFeatureSwitchMetadata();
    for (const key of Object.values(FeatureSwitchKey)) {
      expect(metadata[key]?.maintainer).toMatch(/@okou\.ai$/u);
      expect(key).toMatch(/^[a-zA-Z0-9_]+$/u);
      expect(metadata[key]?.description).toMatch(/\S/u);
      expect(metadata[key]?.rolloutStage).toMatch(
        /^(released|beta|alpha|internal)$/u,
      );
    }
  });

  it("should classify only underscore-prefixed switches as internal", () => {
    const metadata = getFeatureSwitchMetadata();

    for (const key of Object.values(FeatureSwitchKey)) {
      if (key.startsWith("_")) {
        expect(metadata[key].rolloutStage).toBe("internal");
      } else {
        expect(metadata[key].rolloutStage).not.toBe("internal");
      }
    }
  });

  it("should classify non-internal switches by rollout audience", () => {
    const metadata = getFeatureSwitchMetadata();

    expect(metadata[FeatureSwitchKey.Banking].rolloutStage).toBe("alpha");
    expect(metadata[FeatureSwitchKey.ChatForms].rolloutStage).toBe("beta");
    expect(metadata[FeatureSwitchKey.OkouChromeExtension].rolloutStage).toBe(
      "beta",
    );
    expect(metadata[FeatureSwitchKey.DeveloperOnboarding].rolloutStage).toBe(
      "released",
    );
    expect(metadata[FeatureSwitchKey.RealtimeDrafts].rolloutStage).toBe("beta");
    expect(metadata[FeatureSwitchKey.SessionRestore].rolloutStage).toBe("beta");
    expect(metadata[FeatureSwitchKey.DesktopWebChat].rolloutStage).toBe("beta");
  });
});

describe("overrides", () => {
  it("should enable a disabled feature when override is true", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.Banking, {
        overrides: { [FeatureSwitchKey.Banking]: true },
      }),
    ).toBe(true);
  });

  it("should disable an enabled feature when override is false", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.Dummy, {
        overrides: { [FeatureSwitchKey.Dummy]: false },
      }),
    ).toBe(false);
  });

  it("should not affect keys without overrides", () => {
    expect(
      isFeatureEnabled(FeatureSwitchKey.TestOauthConnector, {
        overrides: { [FeatureSwitchKey.Banking]: true },
      }),
    ).toBe(false);
  });

  it("should behave identically when no overrides provided", () => {
    expect(isFeatureEnabled(FeatureSwitchKey.Dummy, {})).toBe(true);
    expect(isFeatureEnabled(FeatureSwitchKey.Banking, {})).toBe(false);
    expect(
      isFeatureEnabled(FeatureSwitchKey.Dummy, { userId: "any-user" }),
    ).toBe(true);
  });
});
