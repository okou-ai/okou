import { expect, test } from "vitest";
import { shortcutUpdateSchema } from "../keyboard-shortcuts";

test.each([
  { rename: "x" },
  { rename: "mod+k" },
  { rename: "mod+alt+s" },
  { rename: "mod+shift+[" },
  { switchToPreviousPanel: "mod+shift+]" },
  { switchToNextPanel: "mod+shift+{" },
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

test("both bracket shortcuts can be reassigned after clearing or changing their owners", () => {
  const update = {
    platform: "mac",
    overrides: {
      switchToPreviousPanel: "mod+shift+]",
      switchToNextPanel: null,
      togglePanelPin: "mod+shift+[",
    },
  };
  expect(shortcutUpdateSchema.parse(update)).toStrictEqual(update);
});
