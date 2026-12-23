import type { PickedThreadInputEvent } from "./types";

// Pinned excerpts from okou-ai/okou-skills@3f88e5c, people-search/SKILL.md
// (persona exceptions) and scenarios/b2b-prospecting.md (step 1).
const BUYER_PERSONA = `# people-search / B2B prospecting
Apply only if the user wants new customers. In "find customers for X", X is the seller. Only named buyers count as specific targets. Reuse a confirmed persona. Ask what they sell only if no company, product, URL or brief was supplied.

Read the request and relevant earlier messages first. **Start searching immediately without pausing** when:
- the user gave specific names or an existing list to verify or enrich;
- the request already locks the concrete hard criteria (who, segment/niche, region, role and key exclusions);
- the user explicitly asks to start right away without confirmation; or
- this is a triggered/scheduled run.

Otherwise, for an open-ended request:
1. **Research lightly first**: inspect the user's site/brief (plus 1–2 quick \`web_search\` lookups if needed) to understand what they sell, who buys it and where their angle fits best. Do not launch bulk sourcing or paid email lookups yet.
2. **Present a concrete Buyer Persona (ICP) in chat**:
   - One-sentence core buyer profile and value angle;
   - Priority customer segments (P0 / P1) and clear exclusions (e.g., pure distributors, competitors, or oversized incumbents already touched);
   - Proposed screening table: geography, company size/stage, core traits, high-intent buying signals, target buyer roles and English/local search keywords;
   - Optionally 2–3 representative benchmark companies to calibrate direction.
3. **Confirm 2–4 key levers directly in chat (no \`okou chat form\`)**: right below the Persona, ask if it looks right and list the 2–4 constraints that most shape the search with your recommended defaults stated inline, inviting the user to approve, tweak or add context before you search.

**Do NOT ask:**
- Do not ask about company profile, size, or region when the user already named specific target companies.
- Do not ask for list size up front (default to a fast 5–10 calibration sample unless the user asks for a larger batch).
- Do not add speculative signal checkboxes (e.g., hiring, tech stack) unless the user asked for signal-driven prospecting.

For open-ended prospecting, end the turn and wait for confirmation before sourcing buyers or looking up emails. On approval, carry the agreed criteria into people-search.`;

// Require a sourcing action and a buyer object in the same clause.
const englishRequest =
  /\b(?:find|source|identify|generate|look for|looking for|search for)\s+(?:(?:me|us|some|more|new|potential|target|qualified|prospective|b2b|sales|\d+)\s+){0,5}(?:customers|clients|buyers|prospects|leads|a (?:customer|client|buyer) for)\b(?!\s+(?:of|from our|in (?:our|my) crm)\b)/iu;
// A possessive such as "HMR 的客户" may refer to existing customers.
// Allow a qualifier like "美国的潜在买家" and exclude job titles like "客户经理".
const chineseRequest =
  /(?:获客|(?:找|搜索|开发|拓展|挖掘|筛选|搜寻)(?:[^的]{0,12}|.{0,16}(?:潜在|目标|意向|合适|新)的?)(?:客户|买家|采购商|销售线索))(?=$|[吧吗呢啊呀并及或和、]|然后)/u;

function requestsBuyers(clause: string): boolean {
  const english = englishRequest.exec(clause);
  if (english) {
    return !/\b(?:do not|don't|don’t|how to|how (?:can|do) i|translate)\b/iu.test(
      clause.slice(0, english.index),
    );
  }
  const text = clause.replace(/\s/gu, "");
  const chinese = chineseRequest.exec(text);
  return (
    chinese !== null &&
    !/(?:已有|现有|CRM)/iu.test(text) &&
    !/(?:不要|不用|不再|别|无需|不想|不需要|不$|如何|怎么|翻译)/u.test(
      text.slice(0, chinese.index),
    )
  );
}

export function buyerPersonaGuidance(
  event: PickedThreadInputEvent | null,
): string {
  if (
    event?.eventType !== "input.prompt" ||
    !event.userMessage ||
    event.contextType === "automation" ||
    event.contextType === "proactive"
  ) {
    return "";
  }
  // Keep attachments, reference titles, history and generated context out of routing.
  const text = event.userMessage.parts
    .flatMap((part) => {
      return part.type === "text" ? [part.text] : [];
    })
    .join("");
  return text.split(/[\n。！？!?；;，,]/u).some(requestsBuyers)
    ? BUYER_PERSONA
    : "";
}
