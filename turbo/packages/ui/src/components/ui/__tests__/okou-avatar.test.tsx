import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";

import { OkouAvatar } from "../okou-avatar";

describe("OkouAvatar", () => {
  it("renders the upright still WebP when static", () => {
    const { container } = render(<OkouAvatar size={40} motion="static" />);

    const avatar = container.querySelector("img[data-okou-avatar]");
    expect(avatar).toHaveAttribute("data-okou-avatar", "static");
    expect(avatar).toHaveAttribute("width", "40");
    expect(avatar).toHaveAttribute("height", "40");
    expect(avatar).toHaveAttribute("aria-hidden", "true");
    expect(avatar).toHaveAttribute(
      "src",
      expect.stringContaining("/still-03b2c9a3000b.webp"),
    );
    expect(container.querySelector("picture")).toBeNull();
  });

  it("renders the transparent happy WebP when background is disabled", () => {
    const { container } = render(
      <OkouAvatar size={28} mood="happy" motion="static" background={false} />,
    );

    const avatar = container.querySelector("img[data-okou-avatar]");
    expect(avatar).toHaveAttribute("width", "28");
    expect(avatar).toHaveAttribute(
      "src",
      expect.stringContaining("/happy-nobg-still-1966e955efd8.webp"),
    );
    expect(container.querySelector("picture")).toBeNull();
  });

  it("is named when it stands for Okou on its own", () => {
    render(<OkouAvatar size={32} motion="static" label="Okou" />);

    const avatar = screen.getByRole("img", { name: "Okou" });
    expect(avatar).toBeInTheDocument();
    expect(avatar).not.toHaveAttribute("aria-hidden");
  });

  it("serves animated AVIF with WebP fallback for motion-safe viewers and still WebP fallback", () => {
    const { container } = render(
      <OkouAvatar size={56} mood="idle" motion="animated" />,
    );

    const sources = container.querySelectorAll(
      'picture > source[media="(prefers-reduced-motion: no-preference)"]',
    );
    const avatar = container.querySelector("picture > img[data-okou-avatar]");
    expect(sources).toHaveLength(2);
    expect(sources[0]).toHaveAttribute("type", "image/avif");
    expect(sources[0]).toHaveAttribute(
      "srcset",
      expect.stringContaining("/idle-2025fdf1ed37.avif"),
    );
    expect(sources[1]).toHaveAttribute(
      "srcset",
      expect.stringContaining("/idle-e3e2058fcf50.webp"),
    );
    expect(avatar).toHaveAttribute("data-okou-avatar", "animated");
    expect(avatar).toHaveAttribute(
      "src",
      expect.stringContaining("/still-03b2c9a3000b.webp"),
    );
  });

  it("serves animated transparent happy AVIF with WebP fallback when animated without background", () => {
    const { container } = render(
      <OkouAvatar
        size={28}
        mood="happy"
        motion="animated"
        background={false}
      />,
    );

    const sources = container.querySelectorAll(
      'picture > source[media="(prefers-reduced-motion: no-preference)"]',
    );
    const avatar = container.querySelector("picture > img[data-okou-avatar]");
    expect(sources).toHaveLength(2);
    expect(sources[0]).toHaveAttribute("type", "image/avif");
    expect(sources[0]).toHaveAttribute(
      "srcset",
      expect.stringContaining("/happy-nobg-7031268db4cc.avif"),
    );
    expect(sources[1]).toHaveAttribute(
      "srcset",
      expect.stringContaining("/happy-nobg-6d6591281f2f.webp"),
    );
    expect(avatar).toHaveAttribute(
      "src",
      expect.stringContaining("/happy-nobg-still-1966e955efd8.webp"),
    );
  });
});
