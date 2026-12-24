// Google sends plain headers and bold labels, sometimes all on one line.
// Only these labels are presentation syntax. Never feed mail to a Markdown renderer.
const HEADER =
  /(^|\s)(\*\*)?(From|To|Cc|Bcc|Recipients?|Subject|Date|Sent|Attachments?|Snippet|Preview|Body|Message)(:\*\*|\*\*:|:)/giu;

interface Header {
  readonly label: string;
  readonly bold: boolean;
  readonly start: number;
  readonly valueStart: number;
  readonly content: boolean;
}

export function gmailPunctuation(text: string) {
  // Markdown escapes ASCII punctuation only. Keep paths and literal \n intact.
  return text.replaceAll(/\\([!-/:-@[-`{-~])/gu, "$1");
}

export function gmailApprovalFields(text: string) {
  const fields: Header[] = [];
  for (const match of text.matchAll(HEADER)) {
    const [, space, bold, label, end] = match;
    if (!label || Boolean(bold) !== (end !== ":")) {
      continue;
    }
    const valueStart = match.index + match[0].length;
    // A bare label in the middle of prose isn't a header. Google's flattened
    // plain-text previews start with a header, e.g. "To: ... Subject: ...".
    if (
      !bold &&
      ((space && space !== "\n" && !fields.length) ||
        (valueStart < text.length && !/\s/u.test(text[valueStart]!)))
    ) {
      continue;
    }
    const content = /^(?:Body|Message|Preview|Snippet)$/iu.test(label);
    const previous = fields.at(-1);
    if (previous && space !== "\n") {
      // A flattened row keeps one label style. Words such as "Message:"
      // in a bold field's value are plain text, as is "To:" in a subject
      // or filename. Only attachments and content follow the subject.
      if (previous.bold !== Boolean(bold)) {
        continue;
      }
      if (
        !content &&
        (/^attachments?$/iu.test(previous.label) ||
          (/^subject$/iu.test(previous.label) &&
            !/^attachments?$/iu.test(label)))
      ) {
        continue;
      }
    }
    fields.push({
      label,
      bold: Boolean(bold),
      start: match.index,
      valueStart,
      content,
    });
    if (content) {
      break;
    }
  }
  if (!fields.length) {
    return;
  }
  const rows = fields.map(
    ({ label, start, valueStart, content }, index, headers) => {
      const raw = text.slice(valueStart, headers[index + 1]?.start).trim();
      const quoted =
        label.toLowerCase() === "subject" && /^\*\*"([^"\n]+)"\*\*$/u.exec(raw);
      return {
        label,
        start,
        value: content ? raw : gmailPunctuation(quoted ? quoted[1]! : raw),
      };
    },
  );
  const subject = rows.find(({ label }) => {
    return label.toLowerCase() === "subject";
  })?.value;
  const intro = text.slice(0, fields[0]!.start).trim();
  return { subject, intro, rows };
}
