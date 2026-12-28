import { command, state } from "ccstate";
import { animationFrame } from "signal-timers";
import { onRef } from "../utils.ts";

const STRIDE_MS = 570;
const GROUND_MS = 34_500;
const INTRO_STRIDES = 3;
const MAX_SPARKS = 220;
const SPARK_COLORS = ["#ffb84d", "#ffd98a", "#fff6d8"] as const;

function rotate(degrees: number): Keyframe[] {
  return [0, degrees, 0, -degrees, 0].map((angle) => {
    return { transform: `rotate(${angle}deg)`, easing: "ease-in-out" };
  });
}

// Every stride starts and ends on the resting pose, so finishing the current
// one is all it takes to stop.
const STRIDE: Readonly<Record<string, Keyframe[]>> = {
  "leg-front": rotate(24),
  "leg-back": rotate(-24),
  goose: rotate(1.8),
  sled: rotate(-1.1),
  bob: [0, -1.6, 0, -1.6, 0].map((y) => {
    return { transform: `translateY(${y}px)`, easing: "ease-in-out" };
  }),
  sparkler: [1, 1.3, 0.85, 1.2, 1].map((scale) => {
    return { transform: `scale(${scale})` };
  }),
};

function pausedAnimation(
  element: HTMLElement | SVGElement,
  keyframes: Keyframe[],
  duration: number,
) {
  const animation = element.animate(keyframes, {
    duration,
    iterations: Infinity,
  });
  animation.pause();
  return animation;
}

function createWalk(root: HTMLElement, signal: AbortSignal) {
  const strides = [...root.querySelectorAll<HTMLElement>("[data-ride]")].map(
    (part) => {
      return pausedAnimation(part, STRIDE[part.dataset.ride!]!, STRIDE_MS);
    },
  );
  // The ground lays the same strip three times; one third is a seamless loop.
  const ground = [
    ...root.querySelectorAll<HTMLElement>("[data-ride-ground]"),
  ].map((strip) => {
    return pausedAnimation(
      strip,
      [{ transform: "translateX(-33.3333%)" }, { transform: "translateX(0)" }],
      GROUND_MS,
    );
  });
  strides[0]?.addEventListener(
    "finish",
    () => {
      for (const strip of ground) {
        strip.pause();
      }
    },
    { signal },
  );
  signal.addEventListener(
    "abort",
    () => {
      for (const animation of [...strides, ...ground]) {
        animation.pause();
      }
    },
    { once: true },
  );
  return {
    start(iterations = Infinity) {
      for (const stride of strides) {
        stride.effect?.updateTiming({ iterations });
        stride.play();
      }
      for (const strip of ground) {
        strip.play();
      }
    },
    settle() {
      for (const stride of strides) {
        const current = stride.effect?.getComputedTiming().currentIteration;
        if (stride.playState === "running" && typeof current === "number") {
          stride.effect?.updateTiming({ iterations: current + 1 });
        }
      }
    },
  };
}

interface Spark {
  x: number;
  y: number;
  vx: number;
  vy: number;
  life: number;
  readonly span: number;
  readonly width: number;
}

function createSparks(canvas: HTMLCanvasElement, signal: AbortSignal) {
  const context = canvas.getContext("2d");
  let sparks: Spark[] = [];
  let previous: number | null = null;
  const draw = () => {
    if (!context) {
      return;
    }
    const time = performance.now();
    const elapsed = Math.min((time - (previous ?? time)) / 1000, 0.04);
    previous = time;
    const { clientWidth, clientHeight } = canvas;
    // Setting the size also clears the canvas. The pill grows to the left, so
    // sparks are measured from its right edge, which stays put.
    const ratio = Math.min(window.devicePixelRatio, 3);
    canvas.width = clientWidth * ratio;
    canvas.height = clientHeight * ratio;
    context.setTransform(ratio, 0, 0, ratio, clientWidth * ratio, 0);
    const snow = clientHeight - 9;
    sparks = sparks.filter((spark) => {
      spark.life -= elapsed;
      return spark.life > 0;
    });
    for (const spark of sparks) {
      spark.vy += 130 * elapsed;
      spark.x += spark.vx * elapsed;
      spark.y += spark.vy * elapsed;
      if (spark.y > snow) {
        spark.y = snow;
        spark.vy *= -0.3;
        spark.vx *= 0.5;
      }
      const left = spark.life / spark.span;
      context.globalAlpha = Math.min(1, left * 1.6);
      context.strokeStyle = SPARK_COLORS[Math.floor(left * 2.99)]!;
      context.lineWidth = spark.width;
      context.beginPath();
      context.moveTo(spark.x, spark.y);
      context.lineTo(spark.x - spark.vx * 0.035, spark.y - spark.vy * 0.035);
      context.stroke();
    }
    context.globalAlpha = 1;
    if (sparks.length > 0) {
      animationFrame(draw, { signal });
    } else {
      previous = null;
    }
  };
  return (event: PointerEvent, count: number, power: number) => {
    const box = canvas.getBoundingClientRect();
    if (sparks.length === 0) {
      animationFrame(draw, { signal });
    }
    for (let index = 0; index < count; index++) {
      const angle = Math.random() * Math.PI * 2;
      const speed = power * (0.35 + Math.random() * 0.65);
      const span = 0.45 + Math.random() * 0.5;
      sparks.push({
        x: event.clientX - box.right,
        y: event.clientY - box.top,
        vx: Math.cos(angle) * speed,
        vy: Math.sin(angle) * speed - power * 0.25,
        life: span,
        span,
        width: 1.2 + Math.random() * 1.2,
      });
    }
    sparks = sparks.slice(-MAX_SPARKS);
  };
}

const introPlayed$ = state(false);

/**
 * The Holiday Studio entry's scene. The goose walks while a mouse or keyboard
 * focus is on the entry, the pointer trails sparks, and a press makes it hop.
 * Animations and canvas belong to the mounted entry. Navigation never waits
 * for them, and reduced motion leaves the scene still.
 */
export const holidayRideRef$ = onRef(
  command(({ get, set }, root: HTMLElement, signal: AbortSignal) => {
    const canvas = root.querySelector("canvas");
    const bob = root.querySelector<HTMLElement>("[data-ride=bob]");
    if (
      !canvas ||
      !bob ||
      typeof root.animate !== "function" ||
      window.matchMedia("(prefers-reduced-motion: reduce)").matches
    ) {
      return;
    }
    const walk = createWalk(root, signal);
    const spark = createSparks(canvas, signal);
    const peek = root.querySelector<HTMLElement>("[data-ride-peek]");
    // CSS cannot ease to a line's own width, and the line differs by language.
    const measurePeek = () => {
      root.style.setProperty("--holiday-peek", `${peek?.scrollWidth ?? 0}px`);
    };
    let trail = { x: 0, y: 0 };
    root.addEventListener(
      "pointerenter",
      (event) => {
        if (event.pointerType === "mouse") {
          measurePeek();
          walk.start();
        }
      },
      { signal },
    );
    root.addEventListener("pointerleave", walk.settle, { signal });
    root.addEventListener(
      "focus",
      () => {
        if (root.matches(":focus-visible")) {
          measurePeek();
          walk.start();
        }
      },
      { signal },
    );
    root.addEventListener("blur", walk.settle, { signal });
    root.addEventListener(
      "pointermove",
      (event) => {
        const { clientX: x, clientY: y } = event;
        if (
          event.pointerType === "mouse" &&
          Math.hypot(x - trail.x, y - trail.y) > 5
        ) {
          trail = { x, y };
          spark(event, 5, 38);
        }
      },
      { passive: true, signal },
    );
    root.addEventListener(
      "pointerdown",
      (event) => {
        spark(event, 34, 120);
        bob.animate(
          [
            { transform: "translateY(0)", easing: "ease-out" },
            { transform: "translateY(-9px)", easing: "ease-in" },
            { transform: "translateY(0)" },
          ],
          { duration: 380, composite: "add" },
        );
      },
      { signal },
    );
    // One short walk per app load introduces the goose; coming back to the
    // home stays quiet.
    if (!get(introPlayed$)) {
      set(introPlayed$, true);
      walk.start(INTRO_STRIDES);
    }
  }),
);
