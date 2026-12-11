use idna::punycode;
use unicode_bidi::{
    BidiClass::{AL, AN, BN, CS, EN, ES, ET, L, NSM, ON, R},
    bidi_class,
};
use unicode_general_category::{GeneralCategory, get_general_category};
use unicode_normalization::{UnicodeNormalization, char::decompose_compatible};

use super::{
    DNS_LABEL_MAX_LENGTH, IDNA_DOT_EQUIVALENTS, has_unsafe_uts46_mapping, is_ipv4_literal_like,
};

const DNS_HOST_MAX_LENGTH: usize = 253;

/// Check the canonical DNS host field accepted by MITM ephemeral registration.
pub fn is_canonical_dns_hostname(host: &str) -> bool {
    host.len() <= DNS_HOST_MAX_LENGTH
        && host.contains('.')
        && host.split('.').all(is_canonical_dns_label)
        && !is_ipv4_literal_like(host)
}

fn is_canonical_dns_label(label: &str) -> bool {
    !label.is_empty()
        && label.len() <= DNS_LABEL_MAX_LENGTH
        && !label.starts_with('-')
        && !label.ends_with('-')
        && label
            .bytes()
            .all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || byte == b'-')
        && label.strip_prefix("xn--").is_none_or(is_canonical_alabel)
}

fn is_canonical_alabel(payload: &str) -> bool {
    let Some(decoded) = punycode::decode_to_string(payload) else {
        return false;
    };
    let Some(first) = decoded.chars().next() else {
        return false;
    };
    if decoded.is_ascii()
        || matches!(
            get_general_category(first),
            GeneralCategory::NonspacingMark
                | GeneralCategory::SpacingMark
                | GeneralCategory::EnclosingMark
        )
        || decoded.chars().any(|ch| {
            has_unsafe_uts46_mapping(ch)
                || ch.is_whitespace()
                || IDNA_DOT_EQUIVALENTS.contains(&ch)
                || matches!(
                    get_general_category(ch),
                    GeneralCategory::Control
                        | GeneralCategory::Format
                        | GeneralCategory::PrivateUse
                        | GeneralCategory::Unassigned
                )
        })
    {
        return false;
    }

    // The outer LDH check already excludes forbidden ASCII label characters.
    // A canonical A-label decodes to fixed-point text in host_normalization.py.
    normalize_alabel_text(&decoded) == decoded
        && valid_label_bidi(&decoded)
        && punycode::encode_str(&decoded).as_deref() == Some(payload)
}

fn normalize_alabel_text(decoded: &str) -> String {
    let mut remapped = String::with_capacity(decoded.len());
    for ch in decoded.chars() {
        match ch {
            '\u{0345}' => remapped.push('\u{03b9}'),
            '\u{1d6d3}' | '\u{1d70d}' | '\u{1d747}' | '\u{1d781}' | '\u{1d7bb}' => {
                remapped.push('\u{03c3}');
            }
            '\u{037a}' | '\u{1f00}'..='\u{1fff}' => {
                // Expose Greek iota subscripts before the whole-label normalization.
                decompose_compatible(ch, |part| {
                    remapped.push(if part == '\u{0345}' { '\u{03b9}' } else { part });
                });
            }
            _ => remapped.push(ch),
        }
    }

    let mut normalized = String::with_capacity(remapped.len());
    for ch in remapped.nfkc() {
        match ch {
            // The addon uses uppercase Cherokee and folds Cyrillic Extended-C
            // variants to the lowercase forms of their common capitals.
            '\u{13a0}'..='\u{13ff}' | '\u{ab70}'..='\u{abbf}' => {
                normalized.extend(ch.to_uppercase())
            }
            '\u{1c80}'..='\u{1c88}' => {
                normalized.extend(ch.to_uppercase().flat_map(char::to_lowercase))
            }
            _ => normalized.extend(ch.to_lowercase()),
        }
    }
    normalized
}

fn valid_label_bidi(label: &str) -> bool {
    // Mirror host_normalization.py's per-label Bidi rules. In particular, a
    // Latin prefix followed by a final RTL character or Arabic digit can be valid.
    let classes: Vec<_> = label.chars().map(bidi_class).collect();
    let first = classes.iter().copied().find(|&class| class != NSM);
    let last = classes.iter().rev().copied().find(|&class| class != NSM);
    let has_arabic_number = classes.contains(&AN);
    let has_european_number = classes.contains(&EN);

    let mut around_first_rtl = classes.splitn(2, |class| matches!(class, R | AL));
    let prefix = around_first_rtl.next().unwrap_or_default();
    let Some(suffix) = around_first_rtl.next() else {
        if !has_arabic_number {
            return true;
        }
        if !classes.contains(&L) {
            return !has_european_number && last == Some(AN);
        }
        return first == Some(L)
            && classes
                .iter()
                .skip_while(|&&class| class != AN)
                .skip(1)
                .all(|&class| class == NSM);
    };

    if has_arabic_number && has_european_number {
        return false;
    }
    if prefix.contains(&L) {
        return first == Some(L)
            && !prefix.contains(&AN)
            && suffix.iter().all(|&class| class == NSM);
    }
    matches!(last, Some(R | AL | AN | EN))
        && classes
            .iter()
            .all(|class| matches!(class, R | AL | AN | EN | ES | CS | ET | ON | BN | NSM))
}
