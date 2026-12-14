//! Read both literal Skill arrays and dispatches sharing signed URL fragments.

use super::{BundleReference, NamedSkillBundle};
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
// Borrow the encoded pair unless JSON escaping requires a decoded string.
#[derive(Deserialize)]
struct CompactSkill<'a>(String, u64, #[serde(borrow)] Cow<'a, str>);

impl CompactSkills<'_> {
    fn expand<E: Error>(self) -> Result<Vec<NamedSkillBundle>, E> {
        let Self {
            prefix,
            between,
            suffix,
            entries,
        } = self;

        // Keep both substitutions in their signed slots. URL parsers can
        // silently strip control characters, changing the signed bytes.
        if !prefix.ends_with("/bundles/v1/")
            || prefix.contains('?')
            || !between.starts_with(".tar.gz?")
            || !between.ends_with("&X-Amz-Signature=")
            || between.matches("X-Amz-Signature=").count() != 1
            || !(suffix.is_empty() || suffix.starts_with('&'))
            || suffix.contains("X-Amz-Signature=")
            || [&prefix, &between, &suffix]
                .iter()
                .any(|s| s.bytes().any(|b| !b.is_ascii_graphic() || b == b'#'))
        {
            return Err(E::custom("invalid Skill URL fragments"));
        }

        // The ingress limit covers each fragment only once. Bound all new
        // strings before copying: URL (two hex values) plus the digest itself.
        let bytes_per_entry = prefix.len() + between.len() + suffix.len() + 3 * 64;
        if entries.len() > DISPATCH_MAX_BODY_BYTES as usize / bytes_per_entry {
            return Err(E::custom("expanded Skill list too large"));
        }

        let mut skills = Vec::with_capacity(entries.len());
        for CompactSkill(name, archive_bytes, encoded) in entries {
            let mut pair = [0; 64];
            if STANDARD.decode_slice(encoded.as_bytes(), &mut pair) != Ok(pair.len()) {
                return Err(E::custom("invalid Skill digest and signature"));
            }
            let mut hex_pair = [0; 128];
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
