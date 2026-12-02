import { strToU8, zipSync } from "fflate";

const P = "http://schemas.openxmlformats.org/presentationml/2006/main";
const A = "http://schemas.openxmlformats.org/drawingml/2006/main";
const R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
const REL = "http://schemas.openxmlformats.org/package/2006/relationships";

export const PPTX_CONTENT_TYPE =
  "application/vnd.openxmlformats-officedocument.presentationml.presentation";

const shape = `<s:sp><s:nvSpPr><s:cNvPr id="2" name="Content"/><s:cNvSpPr/><s:nvPr/></s:nvSpPr><s:spPr/><s:txBody><d:bodyPr/><d:lstStyle/><d:p><d:r><d:t>Slide content</d:t></d:r></d:p></s:txBody></s:sp>`;
const shapeTree = `<s:nvGrpSpPr><s:cNvPr id="1" name=""/><s:cNvGrpSpPr/><s:nvPr/></s:nvGrpSpPr><s:grpSpPr/>`;

export const noteText = "<d:p><d:r><d:t>Speaker text</d:t></d:r></d:p>";

export function notePlaceholder(type: string, paragraphs: string): string {
  return `<s:sp><s:nvSpPr><s:cNvPr id="2" name="Notes"/><s:cNvSpPr/><s:nvPr><s:ph type="${type}"/></s:nvPr></s:nvSpPr><s:spPr/><s:txBody><d:bodyPr/><d:lstStyle/>${paragraphs}</s:txBody></s:sp>`;
}

const target = '<s:tgtEl><s:spTgt spid="2"/></s:tgtEl>';
export const elementAnimation = `<s:timing><s:tnLst><s:par><s:cTn id="1" nodeType="tmRoot"><s:childTnLst><s:animEffect transition="in" filter="fade"><s:cBhvr><s:cTn id="2" dur="500"/>${target}</s:cBhvr></s:animEffect></s:childTnLst></s:cTn></s:par></s:tnLst></s:timing>`;
const visibilitySet = `<s:set><s:cBhvr><s:cTn id="3" dur="1"/>${target}<s:attrNameLst><s:attrName>style.visibility</s:attrName></s:attrNameLst></s:cBhvr><s:to><s:strVal val="visible"/></s:to></s:set>`;
export const visibilityEffect = `<s:timing><s:tnLst><s:par><s:cTn id="1" nodeType="clickEffect"><s:childTnLst>${visibilitySet}</s:childTnLst></s:cTn></s:par></s:tnLst></s:timing>`;
export const selfTimedVisibilityEffect = `<s:timing><s:tnLst><s:par><s:cTn id="1" nodeType="tmRoot"><s:childTnLst><s:set><s:cBhvr><s:cTn id="2" dur="1" nodeType="clickEffect" presetClass="exit"><s:stCondLst><s:cond evt="onClick" delay="0"><s:tgtEl><s:sldTgt/></s:tgtEl></s:cond></s:stCondLst></s:cTn>${target}<s:attrNameLst><s:attrName>style.visibility</s:attrName></s:attrNameLst></s:cBhvr><s:to><s:strVal val="hidden"/></s:to></s:set></s:childTnLst></s:cTn></s:par></s:tnLst></s:timing>`;
export const initializationOnly = `<s:timing><s:tnLst>${visibilitySet}</s:tnLst></s:timing>`;
export const mediaOnlyTiming = `<s:timing><s:tnLst><s:par><s:cTn id="1"><s:stCondLst><s:cond evt="onClick">${target}</s:cond></s:stCondLst><s:childTnLst><s:audio><s:cMediaNode><s:cTn id="2"/>${target}</s:cMediaNode></s:audio><s:video><s:cMediaNode><s:cTn id="3"/>${target}</s:cMediaNode></s:video><s:cmd type="call" cmd="play"><s:cBhvr><s:cTn id="4"/>${target}</s:cBhvr></s:cmd></s:childTnLst></s:cTn></s:par></s:tnLst><s:bldLst><s:bldP spid="2" grpId="0"/></s:bldLst></s:timing>`;

export interface InspectionSlide {
  /** Full notes shape XML; omitted means no notes relationship. */
  readonly notes?: string;
  readonly timing?: string;
  readonly transition?: boolean;
  readonly relationships?: string;
  readonly shapes?: string;
}

/** Real OOXML relationships deliberately do not share slide/notes numbering. */
export function presentationFixture(
  slides: readonly InspectionSlide[],
  overrides: Readonly<Record<string, string>> = {},
): Buffer {
  const entries: Record<string, string> = {
    "_rels/.rels": `<Relationships xmlns="${REL}"><Relationship Id="office" Type="${R}/officeDocument" Target="ppt/presentation.xml"/></Relationships>`,
    "ppt/presentation.xml": `<s:presentation xmlns:s="${P}" xmlns:rel="${R}"><s:sldIdLst>${slides
      .map((_, i) => {
        return `<s:sldId id="${256 + i}" rel:id="ordered-${i}"/>`;
      })
      .join("")}</s:sldIdLst></s:presentation>`,
    "ppt/_rels/presentation.xml.rels": `<Relationships xmlns="${REL}">${slides
      .map((_, i) => {
        return `<Relationship Id="ordered-${i}" Type="${R}/slide" Target="slides/slide${90 - i}.xml"/>`;
      })
      .join("")}</Relationships>`,
  };
  const contentTypes = [
    '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>',
    '<Default Extension="xml" ContentType="application/xml"/>',
    '<Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>',
  ];
  for (const [i, slide] of slides.entries()) {
    const slideName = `slide${90 - i}.xml`;
    entries[`ppt/slides/${slideName}`] =
      `<s:sld xmlns:s="${P}" xmlns:d="${A}"><s:cSld><s:spTree>${shapeTree}${slide.shapes ?? shape}</s:spTree></s:cSld>${slide.transition ? "<s:transition><s:fade/></s:transition>" : ""}${slide.timing ?? ""}</s:sld>`;
    contentTypes.push(
      `<Override PartName="/ppt/slides/${slideName}" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>`,
    );
    let links = slide.relationships ?? "";
    if (slide.notes !== undefined) {
      const notesName = `notesSlide${40 + i}.xml`;
      entries[`ppt/notesSlides/${notesName}`] =
        `<s:notes xmlns:s="${P}" xmlns:d="${A}"><s:cSld><s:spTree>${shapeTree}${slide.notes}</s:spTree></s:cSld></s:notes>`;
      links += `<Relationship Id="notes" Type="${R}/notesSlide" Target="../notesSlides/${notesName}"/>`;
      contentTypes.push(
        `<Override PartName="/ppt/notesSlides/${notesName}" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"/>`,
      );
    }
    if (links) {
      entries[`ppt/slides/_rels/${slideName}.rels`] =
        `<Relationships xmlns="${REL}">${links}</Relationships>`;
    }
  }
  entries["[Content_Types].xml"] =
    `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">${contentTypes.join("")}</Types>`;
  return Buffer.from(
    zipSync(
      Object.fromEntries(
        Object.entries({ ...entries, ...overrides }).map(([name, text]) => {
          return [name, strToU8(text)];
        }),
      ),
    ),
  );
}

/** Flag encrypted members at the ordinary ZIP boundary, without fabricating app state. */
export function encryptedPresentationFixture(): Buffer {
  const bytes = presentationFixture([{}]);
  for (let offset = 0; offset + 10 <= bytes.length; offset += 1) {
    const signature = bytes.readUInt32LE(offset);
    if (signature === 0x04_03_4b_50) {
      bytes.writeUInt16LE(bytes.readUInt16LE(offset + 6) | 1, offset + 6);
    } else if (signature === 0x02_01_4b_50) {
      bytes.writeUInt16LE(bytes.readUInt16LE(offset + 8) | 1, offset + 8);
    }
  }
  return bytes;
}
