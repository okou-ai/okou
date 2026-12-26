#!/usr/bin/env python3
"""Generate light and dark Android tokens for every Web workspace palette."""

import argparse
import colorsys
import re
from pathlib import Path

ANDROID = Path(__file__).resolve().parents[1]
ROOT = ANDROID.parent
SOURCE = ROOT / "turbo/packages/ui/src/styles/globals.css"
PLATFORM = ROOT / "turbo/apps/platform/src/views/css/index.css"
OUTPUT = (
    ANDROID
    / "core/ui/src/main/kotlin/ai/okou/android/designsystem/foundations/OkouColorTokens.generated.kt"
)


def block(source, selector):
    start = source.index(selector) + len(selector)
    end = source.index("}", start)
    return dict(re.findall(r"--([\w-]+)\s*:\s*([^;]+);", source[start:end]))


def rgba(name, variables, seen=()):
    if name in seen:
        raise ValueError(f"Cyclic color: {name}")
    value = variables[name].strip()
    reference = re.fullmatch(r"(?:hsl\(\s*)?var\(\s*--([\w-]+)\s*\)\s*\)?", value)
    if reference:
        return rgba(reference[1], variables, (*seen, name))
    # Presets tint the neutral ramp by supplying just the hue of an HSL triple.
    if value.startswith("var(--okou-color-theme-hue)"):
        value = value.replace("var(--okou-color-theme-hue)", variables["okou-color-theme-hue"])
    match = re.fullmatch(r"([\d.]+)\s+([\d.]+)%\s+([\d.]+)%(?:\s*/\s*([\d.]+)%?)?", value)
    if not match:
        raise ValueError(f"Unsupported color {name}: {value}")
    hue, saturation, lightness = (float(match[i]) for i in (1, 2, 3))
    red, green, blue = colorsys.hls_to_rgb(hue / 360, lightness / 100, saturation / 100)
    alpha = float(match[4]) / (100 if value.endswith("%") else 1) if match[4] else 1
    return (red, green, blue, alpha)


def color_expression(expression, variables):
    expression = re.sub(r"\s+", " ", expression).strip().replace("hsl( ", "hsl(").replace(" )", ")")
    reference = re.fullmatch(r"hsl\(var\(--([\w-]+)\)(?:\s*/\s*var\(--([\w-]+)\))?\)", expression)
    if reference:
        color = rgba(reference[1], variables)
        if reference[2]:
            alpha = variables[reference[2]]
            return (*color[:3], float(alpha.rstrip("%")) / (100 if alpha.endswith("%") else 1))
        return color
    # Web's filled-state colors mix in sRGB.
    mix = re.fullmatch(
        r"color-mix\(\s*in srgb,\s*hsl\(var\(--([\w-]+)\)\),\s*hsl\(var\(--([\w-]+)\)\)\s*var\(--([\w-]+)\)\s*\)",
        expression,
    )
    if mix:
        a, b = rgba(mix[1], variables), rgba(mix[2], variables)
        fraction = float(variables[mix[3]].rstrip("%")) / 100
        return tuple(x * (1 - fraction) + y * fraction for x, y in zip(a, b))
    raise ValueError(f"Unsupported exported color: {expression}")


def camel(name):
    first, *rest = name.split("-")
    first = first if not first[0].isdigit() else "c" + first
    return first + "".join(part.title() for part in rest)


def argb(color):
    r, g, b, a = (max(0, min(255, round(v * 255))) for v in color)
    return f"Color(0x{a:02X}{r:02X}{g:02X}{b:02X})"


def palette_lines(label, base, bindings, presets, overrides):
    def resolve(variables):
        return {
            camel(name): argb(color_expression(bindings[name], variables))
            for name in sorted(bindings)
        }

    default = resolve(base)
    tokens = f"Okou{label}ColorTokens"
    lines = [f"val {tokens} =", "    OkouColorTokens("]
    lines += [f"        {name} = {color}," for name, color in default.items()]
    lines += [
        "    )",
        "",
        f"internal fun {label.lower()}ColorTokens(palette: OkouColorPalette): OkouColorTokens =",
        "    when (palette) {",
        f"        OkouColorPalette.DEFAULT -> {tokens}",
    ]
    for name, preset in presets.items():
        # Resolve aliases and color-mix *after* applying the Web cascade. Emit only differences.
        colors = resolve(base | preset | overrides)
        palette = name.replace("-", "_").upper()
        lines += [f"        OkouColorPalette.{palette} ->", f"            {tokens}.copy("]
        lines += [
            f"                {key} = {color},"
            for key, color in colors.items()
            if color != default[key]
        ]
        lines.append("            )")
    return lines + ["    }", ""]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Fail when generated files have drifted")
    args = parser.parse_args()
    css = re.sub(r"/\*.*?\*/", "", SOURCE.read_text(), flags=re.S)
    light = block(css, "  :root {")
    dark = light | block(css, '  [data-theme="dark"] {')
    bindings = {
        key.removeprefix("color-"): value
        for key, value in block(css, "@theme {").items()
        if key.startswith("color-")
    }
    app_css = re.sub(r"/\*.*?\*/", "", PLATFORM.read_text(), flags=re.S)
    app_css = re.sub(r"\s+", " ", app_css)
    bindings["sidebar-border"] = block(app_css, "@theme {")["color-sidebar-border"]
    bindings["state-layer"] = "hsl(var(--state-layer))"
    # Default has a picker swatch but never receives the workspace palette overrides.
    presets = {
        match[1]: block(app_css, match[0])
        for match in re.finditer(r'\[data-color-theme="([\w-]+)"\]\s*\{', app_css)
        if match[1] != "default"
    }
    selector = "[data-gradient-color-themes][data-color-theme] {"
    shared = block(app_css, ":root" + selector)
    night = shared | block(app_css, ':root:is( .dark, [data-theme="dark"] )' + selector)
    names = sorted(bindings)
    lines = [
        "// Generated by android/scripts/sync-design-tokens.py. Do not edit by hand.",
        "// Sources: turbo/packages/ui/src/styles/globals.css and",
        "// turbo/apps/platform/src/views/css/index.css.",
        "package ai.okou.android.designsystem.foundations",
        "",
        "import ai.okou.android.OkouColorPalette",
        "import androidx.compose.runtime.Immutable",
        "import androidx.compose.ui.graphics.Color",
        "",
        "/** The Web's `--color-*` roles for one workspace palette and appearance. */",
        "@Immutable",
        "data class OkouColorTokens(",
    ]
    lines += [f"    /** Web: --color-{name} */\n    val {camel(name)}: Color," for name in names]
    lines += [")", ""]
    lines += palette_lines("Light", light, bindings, presets, shared)
    lines += palette_lines("Dark", dark, bindings, presets, night)
    content = "\n".join(lines)
    stale = not OUTPUT.exists() or OUTPUT.read_text() != content
    if args.check:
        if stale:
            parser.exit(1, f"Design tokens are out of date: {OUTPUT.relative_to(ROOT)}\n")
    elif stale:
        OUTPUT.parent.mkdir(parents=True, exist_ok=True)
        OUTPUT.write_text(content)
    print(
        f"{'Checked' if args.check else 'Mapped'} {len(names)} Web roles "
        f"in {len(presets) + 1} palettes, light and dark."
    )


if __name__ == "__main__":
    main()
