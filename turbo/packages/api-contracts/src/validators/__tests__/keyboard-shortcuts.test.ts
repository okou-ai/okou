import { expect, test } from "vitest";
import {
  currentShortcutOverrides,
  shortcutUpdateSchema,
} from "../keyboard-shortcuts";

test.each([
  { rename: "x" },
  { rename: "mod+k" },
  { rename: "mod+shift+b" },
  { togglePanelFullscreen: "mod+alt+e" },
  { rename: "mod+shift+[" },
  { switchToPreviousPanel: "mod+shift+]" },
  { switchToNextTab: "mod+shift+{" },
  { switchToNextPanel: "mod+shift+]" },
  { rename: "mod+j", newChat: "mod+j" },
  { rename: "f2" },
  { rename: "mod+shift+e" },
  { rename: "mod+shift+arrowup" },
  { previousThread: "mod+j" },
  { rename: "ctrl+j" },
  { rename: "shift+mod+k" },
  { other: "mod+j" },
])("rejects unsafe, conflicting or noncanonical overrides %j", (overrides) => {
  expect(
    shortcutUpdateSchema.safeParse({ platform: "windows", overrides }).success,
  ).toBe(false);
});

test("freeing a default allows another action to claim it", () => {
  const update = {
    platform: "mac",
    overrides: { newChat: null, rename: "mod+n", newProject: "ctrl+j" },
  };
  expect(shortcutUpdateSchema.parse(update)).toStrictEqual(update);
});

test("old pin preferences can coexist with a reassigned shortcut", () => {
  const update = {
    platform: "linux",
    overrides: { togglePanelPin: "mod+alt+j", rename: "mod+alt+j" },
  };
  expect(shortcutUpdateSchema.parse(update)).toStrictEqual(update);
});

test("both bracket shortcuts can be reassigned after clearing or changing their owners", () => {
  const update = {
    platform: "mac",
    overrides: {
      switchToPreviousPanel: "mod+shift+]",
      switchToNextPanel: null,
      rename: "mod+shift+[",
    },
  };
  expect(shortcutUpdateSchema.parse(update)).toStrictEqual(update);
});

test("tab shortcuts can be reassigned to panels and other actions", () => {
  const update = {
    platform: "mac",
    overrides: {
      switchToPreviousTab: "mod+j",
      switchToNextTab: null,
      switchToPreviousPanel: "mod+shift+]",
      rename: "mod+shift+[",
    },
  };
  expect(shortcutUpdateSchema.parse(update)).toStrictEqual(update);
});

test("saved bindings take priority over new panel defaults and remain editable", () => {
  const overrides = currentShortcutOverrides({
    rename: "mod+alt+[",
    newChat: "mod+shift+w",
    toggleArchive: "mod+alt+e",
    switchToNextPanel: null,
  });
  expect(overrides).toStrictEqual({
    rename: "mod+alt+[",
    newChat: "mod+shift+w",
    toggleArchive: "mod+alt+e",
    togglePanelFullscreen: null,
    switchToPreviousPanel: null,
    switchToNextPanel: null,
    closePanelTab: null,
  });
  expect(
    shortcutUpdateSchema.safeParse({ platform: "mac", overrides }).success,
  ).toBe(true);
});
