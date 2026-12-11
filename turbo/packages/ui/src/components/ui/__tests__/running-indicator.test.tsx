/// <reference types="node" />

import { fireEvent, render, screen } from "@testing-library/react";
import { existsSync, readFileSync } from "node:fs";
import { resolve } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { RunningIndicator } from "../running-indicator";

const packageStylesPath = resolve(process.cwd(), "src/styles/globals.css");
const globalsCss = readFileSync(
  existsSync(packageStylesPath)
    ? packageStylesPath
    : resolve(process.cwd(), "packages/ui/src/styles/globals.css"),
  "utf8",
);

/**
 * Returns the declaration body of the rule that `selector` introduces. A class
 * also appears inside other rules' selector lists, so skip any occurrence that
 * is not followed directly by its own opening brace.
 */
function getCssBlock(selector: string) {
  for (
    let selectorIndex = globalsCss.indexOf(selector);
    selectorIndex !== -1;
    selectorIndex = globalsCss.indexOf(
      selector,
      selectorIndex + selector.length,
    )
  ) {
    const openingBraceIndex = globalsCss.indexOf("{", selectorIndex);
    if (openingBraceIndex === -1) {
      break;
    }
    const betweenSelectorAndBrace = globalsCss.slice(
      selectorIndex + selector.length,
      openingBraceIndex,
    );
    if (betweenSelectorAndBrace.trim() !== "") {
      continue;
    }

    let depth = 0;
    for (let index = openingBraceIndex; index < globalsCss.length; index += 1) {
      if (globalsCss[index] === "{") {
        depth += 1;
      } else if (globalsCss[index] === "}") {
        depth -= 1;
        if (depth === 0) {
          return globalsCss.slice(openingBraceIndex + 1, index);
        }
      }
    }
    break;
  }

  throw new Error(`Missing CSS rule for ${selector}`);
}

// Happy DOM does not implement CSS animations or the Web Animations API.
// Model the browser-owned animation returned by each layer at this boundary.
function mockAnimation(layer: Element, startTime: number) {
  const animation = { startTime };
  Object.defineProperty(layer, "getAnimations", {
    configurable: true,
    value: () => {
      return [animation];
    },
  });
  return animation;
}

describe("RunningIndicator", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("keeps the dot and ripple layers concentric", () => {
    render(<RunningIndicator data-testid="running-indicator" />);

    const indicator = screen.getByTestId("running-indicator");
    expect(indicator).toHaveAttribute("aria-hidden", "true");
    expect(indicator.children).toHaveLength(2);

    for (const layer of indicator.children) {
      expect(layer).toHaveAttribute("aria-hidden", "true");
      expect(layer).toHaveClass("top-1/2", "left-1/2");
      expect(layer.getAttribute("class")).toContain(
        "[transform:translate(-50%,-50%)",
      );
    }

    const rippleKeyframes = getCssBlock("@keyframes running-indicator-ripple");
    expect(rippleKeyframes).not.toMatch(/transform:(?![^;]*translate\()/);
  });

  it("sets the resting offset through transform, not translate or scale", () => {
    render(<RunningIndicator data-testid="running-indicator" />);

    // The keyframes animate `transform`. Tailwind's `translate-*` and `scale-*`
    // utilities set the individual CSS properties, which compose on top of the
    // animation instead of being replaced by it and double the centring offset
    // for the whole cycle.
    for (const layer of screen.getByTestId("running-indicator").children) {
      expect(layer.getAttribute("class")).not.toMatch(
        /(^|\s)-?translate-[xy]-/,
      );
      expect(layer.getAttribute("class")).not.toMatch(/(^|\s)scale-/);
    }
  });

  it("rests the dot and starts the ripple from its first frame", () => {
    render(<RunningIndicator data-testid="running-indicator" />);

    const [dot, ripple] = screen.getByTestId("running-indicator").children;
    expect(dot).toHaveClass(
      "[transform:translate(-50%,-50%)_scale(0.76)]",
      "opacity-[0.43]",
    );
    expect(ripple).toHaveClass(
      "[transform:translate(-50%,-50%)_scale(0.8)]",
      "opacity-0",
      "animate-running-indicator-ripple",
    );
  });

  it("keeps separately mounted indicators on one timeline", () => {
    const onAnimationStart = vi.fn();
    render(
      <RunningIndicator
        data-testid="first-running"
        onAnimationStart={onAnimationStart}
      />,
    );
    const first = screen.getByTestId("first-running");
    const outerAnimation = mockAnimation(first, 125);
    const firstRipple = first.children[1]!;
    const firstAnimation = mockAnimation(firstRipple, 125);
    fireEvent.animationStart(firstRipple);
    expect(firstAnimation.startTime).toBe(0);
    expect(onAnimationStart).toHaveBeenCalledTimes(1);
    expect(outerAnimation.startTime).toBe(125);

    render(<RunningIndicator data-testid="second-running" />);
    const secondRipple = screen.getByTestId("second-running").children[1]!;
    const secondAnimation = mockAnimation(secondRipple, 725);
    fireEvent.animationStart(secondRipple);
    expect(secondAnimation.startTime).toBe(0);
  });

  it("realigns a recreated animation without remounting", () => {
    render(<RunningIndicator data-testid="running-indicator" />);
    const ripple = screen.getByTestId("running-indicator").children[1]!;

    const initialAnimation = mockAnimation(ripple, 125);
    fireEvent.animationStart(ripple);
    expect(initialAnimation.startTime).toBe(0);

    // Hiding and showing an ancestor creates a new CSS animation on the same
    // element, rather than mounting a new RunningIndicator.
    const restartedAnimation = mockAnimation(ripple, 975);
    fireEvent.animationStart(ripple);
    expect(restartedAnimation.startTime).toBe(0);
  });
});
