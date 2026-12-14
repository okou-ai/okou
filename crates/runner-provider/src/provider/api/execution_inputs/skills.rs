//! Read both literal Skill arrays and dispatches sharing signed URL fragments.

use super::{BundleReference, NamedSkillBundle, is_bundle_url};
use api_contracts::generated::constants::runners::DISPATCH_MAX_BODY_BYTES;
use base64::{Engine as _, engine::general_purpose::STANDARD};
use serde::de::value::{MapAccessDeserializer, SeqAccessDeserializer};
use serde::de::{Error, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer};
use std::{borrow::Cow, fmt};

pub(super) fn deserialize<'de, D: Deserializer<'de>>(
    deserializer: D,
) -> Result<Vec<NamedSkillBundle>, D::Error> {
    deserializer.deserialize_any(SkillsVisitor)
}

struct SkillsVisitor;

impl<'de> Visitor<'de> for SkillsVisitor {
    type Value = Vec<NamedSkillBundle>;

    fn expecting(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("a Skill array or compact Skill list")
    }

    // Current and rollback APIs send arrays, as do offers without a shared
    // template. Remove only if all supported writers stop emitting arrays.
    // Dispatch on JSON shape so literal arrays need no buffering or second pass.
    fn visit_seq<S: SeqAccess<'de>>(self, seq: S) -> Result<Self::Value, S::Error> {
        Vec::deserialize(SeqAccessDeserializer::new(seq))
    }

    fn visit_map<M: MapAccess<'de>>(self, map: M) -> Result<Self::Value, M::Error> {
        CompactSkills::deserialize(MapAccessDeserializer::new(map))?.expand()
    }
}

#[derive(Deserialize)]
struct CompactSkills<'a> {
    prefix: String,
    between: String,
    suffix: String,
    #[serde(borrow)]
    entries: Vec<CompactSkill<'a>>,
}

// Name, archive bytes, padded standard Base64 of SHA-256 || signature.
#[derive(Deserialize)]
struct CompactSkill<'a>(
    String,
    u64,
    #[serde(borrow, deserialize_with = "encoded_pair")] Cow<'a, str>,
);

const PAIR_BYTES: usize = 64;

// Check the width before collecting entries so the wire size bounds the
// number of buffered rows even when the URL fragments arrive last.
fn encoded_pair<'de, D: Deserializer<'de>>(deserializer: D) -> Result<Cow<'de, str>, D::Error> {
    // Borrow ordinary strings while allowing JSON escapes.
    #[derive(Deserialize)]
    struct Encoded<'a>(#[serde(borrow)] Cow<'a, str>);

    let Encoded(text) = Encoded::deserialize(deserializer)?;
    if Some(text.len()) != base64::encoded_len(PAIR_BYTES, true) {
        return Err(D::Error::custom("invalid Skill pair length"));
    }
    Ok(text)
}

// URL parsers can strip control characters or tolerate incomplete escapes.
// The shared fragments must already be valid on the wire.
fn valid_fragment(text: &str) -> bool {
    let mut bytes = text.bytes();
    while let Some(byte) = bytes.next() {
        if byte == b'%' {
            if !(0..2).all(|_| bytes.next().is_some_and(|b| b.is_ascii_hexdigit())) {
                return false;
            }
        } else if !byte.is_ascii_graphic() || matches!(byte, b'#' | b'\\') {
            return false;
        }
    }
    true
}

impl CompactSkills<'_> {
    fn valid_fragments(&self) -> bool {
        // The download client parses the signed target with the same URL
        // parser. Reject path normalization (including encoded dot segments).
        let Some((authority, path)) = self
            .prefix
            .split_once(':')
            .and_then(|(_, rest)| rest.strip_prefix("//"))
            .and_then(|location| location.split_once('/'))
        else {
            return false;
        };
        let Ok(mut url) = url::Url::parse(&self.prefix) else {
            return false;
        };
        if authority.is_empty()
            || !url.path().ends_with("/bundles/v1/")
            || url.path().strip_prefix('/') != Some(path)
        {
            return false;
        }
        // Nonempty lists pass through the usual per-bundle URL checks.
        if self.entries.is_empty() && !is_bundle_url(&url) {
            return false;
        }
        let Some(before) = self
            .between
            .strip_prefix(".tar.gz?")
            .and_then(|query| query.strip_suffix("&X-Amz-Signature="))
        else {
            return false;
        };
        // Check each side of the hex signature once. Inspect decoded keys
        // only after verifying the parser preserves the signed query bytes.
        (self.suffix.is_empty() || self.suffix.starts_with('&'))
            && valid_fragment(&self.prefix)
            && valid_fragment(&self.between)
            && valid_fragment(&self.suffix)
            && [before, self.suffix.as_str()].into_iter().all(|query| {
                url.set_query(Some(query));
                url.query() == Some(query)
                    && url.query_pairs().all(|(key, _)| key != "X-Amz-Signature")
            })
    }

    fn expand<E: Error>(self) -> Result<Vec<NamedSkillBundle>, E> {
        if !self.valid_fragments() {
            return Err(E::custom("invalid Skill URL fragments"));
        }
        let Self {
            prefix,
            between,
            suffix,
            entries,
        } = self;

        // The ingress limit covers each fragment only once. Bound all new
        // strings before copying: URL (two hex values) plus the digest itself.
        let bytes_per_entry = prefix.len() + between.len() + suffix.len() + 3 * 64;
        if entries.len() > DISPATCH_MAX_BODY_BYTES as usize / bytes_per_entry {
            return Err(E::custom("expanded Skill list too large"));
        }

        let mut skills = Vec::with_capacity(entries.len());
        for CompactSkill(name, archive_bytes, encoded) in entries {
            let mut pair = [0; PAIR_BYTES];
            if STANDARD.decode_slice(encoded.as_bytes(), &mut pair) != Ok(pair.len()) {
                return Err(E::custom("invalid Skill digest and signature"));
            }
            let mut hex_pair = [0; PAIR_BYTES * 2];
            hex::encode_to_slice(pair, &mut hex_pair).map_err(E::custom)?;
            let (digest, signature) = str::from_utf8(&hex_pair).map_err(E::custom)?.split_at(64);
            // Signing depends on exact escaping and query order.
            let download_url = [prefix.as_str(), digest, &between, signature, &suffix].concat();
            skills.push(NamedSkillBundle {
                name,
                bundle: BundleReference {
                    sha256: digest.to_owned(),
                    archive_bytes,
                    download_url,
                },
            });
        }
        Ok(skills)
    }
}
