import { expect, type Locator, type Page } from "@playwright/test";

// Read the active palette in the same element tree as the control. Workspace
// themes can override these tokens independently of the system color scheme.
function tokenColor(button: Locator, token: string) {
  return button.evaluate((element, name) => {
    const sample = document.createElement("span");
    sample.style.color = `hsl(var(--${name}))`;
    element.append(sample);
    const color = getComputedStyle(sample).color;
    sample.remove();
    return color;
  }, token);
}

async function expectNavigationIcon(button: Locator) {
  const icon = button.locator("svg:visible");
  await expect(button).toHaveCSS("width", "32px");
  await expect(button).toHaveCSS("height", "32px");
  await expect(icon).toHaveCSS("width", "18px");
  await expect(icon).toHaveCSS("height", "18px");
  await expect(icon).toHaveCSS("stroke-width", "1.5px");
  await expect(icon).toHaveCSS("opacity", "1");
}

export async function checkChatIcons(page: Page) {
  const more = page
    .locator("header")
    .getByRole("button", { name: "More actions", exact: true });
  const icon = more.locator("svg");
  const sidebarMenu = page.getByTestId("chat-thread-menu-trigger").first();

  for (const colorScheme of ["light", "dark"] as const) {
    await page.emulateMedia({ colorScheme });
    await expect(page.locator("html")).toHaveAttribute(
      "data-theme",
      colorScheme,
    );
    await sidebarMenu.hover();
    await expectNavigationIcon(sidebarMenu);
    await expectNavigationIcon(more);
    await expect(icon).toHaveCSS(
      "color",
      await tokenColor(more, "muted-foreground"),
    );
    await more.hover();
    // The shared tooltip and the menu put their state on the same trigger.
    await expect(
      page
        .locator('[data-slot="tooltip-content"]')
        .filter({ hasText: "More actions" }),
    ).toBeVisible();
    await expect(more).not.toHaveAttribute("aria-expanded", "true");
    await expect(icon).toHaveCSS("color", await tokenColor(more, "foreground"));
    await more.click();
    await expect(more).toHaveAttribute("aria-expanded", "true");
    await expect(icon).toHaveCSS(
      "color",
      await tokenColor(more, "selected-foreground"),
    );
    await page.keyboard.press("Escape");
    await expect(more).not.toHaveAttribute("aria-expanded", "true");
  }
}
