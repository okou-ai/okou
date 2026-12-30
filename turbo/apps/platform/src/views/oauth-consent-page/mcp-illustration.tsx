import { useTranslation } from "react-i18next";
import { Bot, Terminal } from "lucide-react";
import { platformOkouMarkDarkImg } from "../../lib/static-assets.ts";
import { connectorCatalogIcon } from "../okou-page/components/settings/connector-icons.tsx";

type Example = "computer" | "agents" | "files" | "apps";

function AppIcons() {
  return (
    <g filter="url(#mcp-float)">
      {(
        [
          ["slack", "translate(325 18) rotate(-10 23 23)"],
          ["cloudflare", "translate(383 21) rotate(8 23 23)"],
          ["figma", "translate(330 71) rotate(6 23 23)"],
          ["vercel", "translate(378 66) rotate(-6 23 23)"],
        ] as const
      ).map(([slug, transform]) => {
        return (
          <g key={slug} transform={transform}>
            <rect
              y="3"
              width="46"
              height="46"
              rx="12"
              fill="#d5d5dc"
              stroke="#bcbec6"
            />
            <rect width="46" height="46" rx="12" fill="#fff" stroke="#deddea" />
            <image
              href={connectorCatalogIcon(slug).url}
              x="10"
              y="10"
              width="26"
              height="26"
            />
          </g>
        );
      })}
    </g>
  );
}

function Destination({ example }: { readonly example: Example }) {
  if (example === "apps") {
    return <AppIcons />;
  }
  if (example === "files") {
    return (
      <g filter="url(#mcp-float)">
        <path
          d="M323 49 Q322 40 331 40 H354 L366 49 H418 Q426 49 426 57 V105 H325Z"
          fill="#177acc"
        />
        <g transform="rotate(8 385 76)">
          <rect
            x="344"
            y="23"
            rx="5"
            width="68"
            height="83"
            fill="#fff"
            stroke="#99adb9"
          />
          <path
            d="M353 33H390M353 40H402M353 47H376"
            stroke="#c3ceda"
            strokeWidth="3"
            strokeLinecap="round"
          />
        </g>
        <path
          d="M318 65Q317 59 324 59H426Q433 59 432 66L425 110Q424 116 417 116H334Q326 116 325 109Z"
          fill="url(#mcp-blueTop)"
          stroke="#339ad5"
        />
        <path d="M321 61H429" stroke="#c6f6ff" />
        <path
          d="M367 85h17m-17 6h17"
          stroke="#c9f1ff"
          strokeWidth="3"
          strokeLinecap="round"
        />
      </g>
    );
  }
  return (
    <>
      <g transform="translate(320 65)" filter="url(#mcp-float)">
        <rect x="18" y="37" height="17" width="78" fill="#323236" rx="9" />
        <path
          d="M1 19L10 3 Q12 -1 22 -1 H94 Q104 -1 106 3 L115 19 V39 Q115 49 103 49 H13 Q1 49 1 39Z"
          fill="url(#mcp-metal)"
          stroke="#838899"
          strokeWidth=".75"
        />
        <path
          d="M1 20L10 3 Q12 -1 22 -1 H94 Q104 -1 106 3 L115 20 Q115 25 105 25 H11Q1 25 1 20Z"
          fill="url(#mcp-cover)"
          stroke="#f9faff"
          strokeWidth="1"
        />
        <g fill="#383940">
          <rect x="15" y="35" width="9" height="3" rx="1.5" />
          <rect x="32" y="35" width="9" height="3" rx="1.5" />
          <circle cx="98" cy="36.5" r="2.5" />
          <circle cx="79" cy="36" r="1.4" fill="#fff" />
        </g>
      </g>
      {example === "agents" ? (
        <g
          transform="translate(350 10) rotate(7 28 29)"
          filter="url(#mcp-float)"
        >
          <rect width="58" height="58" rx="16" fill="#fff" stroke="#e0ddda" />
          <Bot x="8" y="8" width="42" height="42" color="#6775eb" />
        </g>
      ) : (
        <g
          transform="translate(340 17) rotate(5 40 30)"
          filter="url(#mcp-float)"
        >
          <rect
            width="80"
            height="56"
            rx="9"
            fill="#181920"
            stroke="#747683"
            strokeWidth="1.2"
          />
          <rect
            x=".8"
            y=".8"
            width="78.4"
            height="54.4"
            rx="8"
            fill="url(#mcp-term)"
          />
          <path d="M1 14H79" stroke="#686871" strokeWidth=".7" />
          <circle cx="9" cy="7.6" r="2" fill="#ff7d77" />
          <circle cx="16" cy="7.6" r="2" fill="#ffd673" />
          <circle cx="23" cy="7.6" r="2" fill="#74dba1" />
          <path
            d="M13 25l8 8-8 8"
            stroke="#fff"
            strokeLinecap="round"
            strokeLinejoin="round"
            strokeWidth="3.4"
            fill="none"
          />
          <path
            d="M27 41h13"
            stroke="#a3f2ca"
            strokeWidth="3.5"
            strokeLinecap="round"
          />
        </g>
      )}
    </>
  );
}

function Paint() {
  return (
    <defs>
      <linearGradient id="mcp-metal">
        <stop stopColor="#a6a8b1" />
        <stop offset=".06" stopColor="#f7f9ff" />
        <stop offset=".14" stopColor="#e2e4e9" />
        <stop offset=".75" stopColor="#c0c3ce" />
        <stop offset=".93" stopColor="#eff2fd" />
        <stop offset="1" stopColor="#9195a4" />
      </linearGradient>
      <linearGradient id="mcp-cover" x2=".75" y2="1">
        <stop stopColor="#fff" />
        <stop offset="1" stopColor="#b6bac4" />
      </linearGradient>
      <linearGradient id="mcp-blueTop" x2="0" y2="1">
        <stop stopColor="#8bddf9" />
        <stop offset="1" stopColor="#29a4ef" />
      </linearGradient>
      <linearGradient id="mcp-term" x2=".5" y2="1">
        <stop stopColor="#575962" />
        <stop offset="1" stopColor="#1a1921" />
      </linearGradient>
      <linearGradient id="mcp-screen" x2="1" y2=".9">
        <stop stopColor="#91aeff" />
        <stop offset=".45" stopColor="#e1e7ff" />
        <stop offset="1" stopColor="#7f92f0" />
      </linearGradient>
      <linearGradient id="mcp-orange" x2=".35" y2="1">
        <stop stopColor="#ffde81" />
        <stop offset=".53" stopColor="#ffb631" />
        <stop offset="1" stopColor="#ff9c09" />
      </linearGradient>
      <filter id="mcp-float" x="-35%" width="170%" y="-50%" height="205%">
        <feDropShadow
          dx="0"
          dy="6"
          stdDeviation="5"
          floodOpacity=".14"
          floodColor="#453d62"
        />
      </filter>
      <radialGradient id="mcp-floor">
        <stop stopColor="#423348" stopOpacity=".2" />
        <stop offset="1" stopColor="#615c66" stopOpacity="0" />
      </radialGradient>
      <path id="mcp-spark" d="M0-9Q1-1 9 0Q1 1 0 9Q-1 1-9 0Q-1-1 0-9" />
    </defs>
  );
}

function Laptop() {
  return (
    <g filter="url(#mcp-float)">
      <rect
        x="11"
        y="32"
        width="105"
        height="79"
        rx="7"
        fill="#292930"
        stroke="#9394a2"
        strokeWidth="1.4"
      />
      <rect
        x="14.5"
        y="35"
        width="98"
        height="70"
        rx="4"
        fill="url(#mcp-screen)"
      />
      <path
        d="M14.5 86Q43 56 65 66T112.5 44V59Q89 73 76 86T14.5 100Z"
        fill="#ffffff40"
      />
      <rect x="54" y="34" width="19" height="4.4" rx="2" fill="#26252a" />
      <path
        d="M11 108H116L125 113Q125 117 118 117H9Q3 117 2 113Z"
        fill="url(#mcp-metal)"
        stroke="#91929d"
        strokeWidth=".8"
      />
      <path d="M3 113H124" stroke="#fff" strokeWidth=".8" />
      <path
        d="M54 113H73"
        stroke="#84858d"
        strokeWidth="1.8"
        strokeLinecap="round"
      />
    </g>
  );
}

function McpMark() {
  return (
    <>
      <circle cx="221" cy="66" r="51" stroke="#f2a01f" strokeOpacity=".23" />
      <circle
        cx="221"
        cy="66"
        r="61"
        stroke="#f2a01f"
        strokeDasharray="1 5"
        strokeLinecap="round"
        strokeOpacity=".48"
      />
      <g filter="url(#mcp-float)">
        <rect
          x="185"
          y="32"
          width="72"
          height="72"
          rx="20"
          fill="#e78f12"
          stroke="#cb7615"
        />
        <rect
          x="185"
          y="28"
          width="72"
          height="72"
          rx="20"
          fill="url(#mcp-orange)"
          stroke="#eb9a28"
          strokeWidth="1.2"
        />
        <rect
          x="186"
          y="29"
          width="70"
          height="70"
          rx="19"
          stroke="#fff5d6"
          opacity=".8"
        />
        <image
          href={platformOkouMarkDarkImg}
          x="193"
          y="36"
          width="56"
          height="56"
        />
      </g>
    </>
  );
}

export function McpIllustration({
  client,
  logo,
  example,
  target,
}: {
  readonly client: string;
  readonly logo: string | undefined;
  readonly example: Example;
  readonly target: string;
}) {
  const { t } = useTranslation();
  return (
    <figure className="row-start-1 mx-auto w-full max-w-[302px] sm:max-w-none">
      <div className="relative" aria-hidden="true">
        <svg
          viewBox="0 0 442 130"
          fill="none"
          className="w-full overflow-visible"
        >
          <Paint />
          <ellipse cx="64" cy="118" rx="64" ry="7" fill="url(#mcp-floor)" />
          <ellipse cx="376" cy="118" rx="65" ry="8" fill="url(#mcp-floor)" />
          <path
            d="M116 76 C149 76 147 65 184 65M258 65C295 65 289 76 326 76"
            stroke="currentColor"
            strokeOpacity=".47"
            strokeWidth="1.7"
            strokeDasharray="2 5"
            strokeLinecap="round"
          />
          <circle
            cx="149"
            cy="71"
            r="4.5"
            fill="#637af9"
            stroke="#fff"
            strokeWidth="2"
          />
          <circle
            cx="293"
            cy="72"
            r="4.5"
            fill="#f6a322"
            stroke="#fff"
            strokeWidth="2"
          />
          <Laptop />
          <McpMark />
          <Destination example={example} />
          <use
            href="#mcp-spark"
            fill="#ed981e"
            transform="translate(138 23) scale(.82)"
          />
          <use
            href="#mcp-spark"
            fill="#7a8af1"
            transform="translate(298 108) scale(.94)"
          />
          <use
            href="#mcp-spark"
            fill="#e99c2d"
            transform="translate(325 32) scale(.55)"
          />
          <circle cx="128" cy="104" r="2.5" fill="#697cf4" />
          <circle cx="273" cy="25" r="2.5" fill="#efa834" />
        </svg>
        <span className="absolute top-[37%] left-[9.4%] grid aspect-square w-[10%] place-items-center overflow-hidden rounded-[25%] bg-[#ffffff] text-[#383546]">
          <Terminal className="size-3/4" />
          {logo?.startsWith("https://") && (
            <img
              key={logo}
              src={logo}
              alt=""
              referrerPolicy="no-referrer"
              className="absolute size-full bg-[#ffffff] object-contain p-1"
              onError={(event) => {
                event.currentTarget.hidden = true;
              }}
            />
          )}
        </span>
      </div>
      <figcaption className="grid grid-cols-[29%_1fr_29%] items-start text-center text-xs font-medium sm:text-[13px]">
        <bdi className="line-clamp-2 wrap-anywhere" title={client}>
          {client}
        </bdi>
        <span>
          {t(($) => {
            return $.auth.mcp.service;
          })}
        </span>
        <span>{target}</span>
      </figcaption>
    </figure>
  );
}
