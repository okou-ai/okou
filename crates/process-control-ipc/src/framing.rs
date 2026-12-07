use std::io::{self, Read};
use std::ops::RangeInclusive;

pub(super) fn read_bounded_length(
    reader: &mut impl Read,
    allowed: RangeInclusive<usize>,
    invalid_length: &'static str,
) -> io::Result<usize> {
    let mut prefix = [0; 4];
    reader.read_exact(&mut prefix)?;
    let length = u32::from_be_bytes(prefix) as usize;
    if !allowed.contains(&length) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, invalid_length));
    }
    Ok(length)
}
