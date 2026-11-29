//! Valid RGB PNGs with uncompressed pixel data exercise Base64 transport size.
use base64::Engine as _;
use std::io::Write;

pub fn png_base64(width: u32, height: u32) -> std::io::Result<String> {
    Ok(base64::engine::general_purpose::STANDARD.encode(png_bytes(width, height)?))
}

pub fn png_data_uri(width: u32, height: u32) -> std::io::Result<String> {
    const PREFIX: &[u8] = b"data:image/png;base64,";
    let png = png_bytes(width, height)?;
    let uri_len = base64::encoded_len(png.len(), true)
        .and_then(|len| len.checked_add(PREFIX.len()))
        .ok_or_else(|| std::io::Error::other("PNG data URI length overflow"))?;
    let mut bytes = vec![0; uri_len];
    let (prefix, encoded) = bytes.split_at_mut(PREFIX.len());
    prefix.copy_from_slice(PREFIX);
    base64::engine::general_purpose::STANDARD
        .encode_slice(&png, encoded)
        .map_err(std::io::Error::other)?;
    String::from_utf8(bytes).map_err(std::io::Error::other)
}

fn png_bytes(width: u32, height: u32) -> std::io::Result<Vec<u8>> {
    fn chunk(png: &mut Vec<u8>, kind: &[u8; 4], data: &[u8]) {
        png.extend_from_slice(&(data.len() as u32).to_be_bytes());
        png.extend_from_slice(kind);
        png.extend_from_slice(data);
        let mut crc = flate2::Crc::new();
        crc.update(kind);
        crc.update(data);
        png.extend_from_slice(&crc.sum().to_be_bytes());
    }
    let mut png = b"\x89PNG\r\n\x1a\n".to_vec();
    let mut header = Vec::new();
    header.extend_from_slice(&width.to_be_bytes());
    header.extend_from_slice(&height.to_be_bytes());
    header.extend_from_slice(&[8, 2, 0, 0, 0]);
    chunk(&mut png, b"IHDR", &header);
    // Write IDAT into the final PNG instead of copying a separate payload Vec.
    let idat_offset = png.len();
    png.extend_from_slice(b"\0\0\0\0IDAT");
    let mut pixels = flate2::write::ZlibEncoder::new(png, flate2::Compression::none());
    // RGB values repeat every 256 columns and rows. Build each distinct row
    // once, while retaining every pixel and the same per-row zlib writes.
    let row_bytes = 1 + width as usize * 3;
    let period_bytes = width.min(256) as usize * 3;
    let mut scanlines = vec![0; row_bytes * height.min(256) as usize];
    for (row, scanline) in scanlines.chunks_exact_mut(row_bytes).enumerate() {
        let (_, rgb) = scanline.split_at_mut(1);
        let (period, remaining) = rgb.split_at_mut(period_bytes);
        for (column, pixel) in period.as_chunks_mut::<3>().0.iter_mut().enumerate() {
            *pixel = [row as u8, column as u8, 128];
        }
        if !remaining.is_empty() {
            for part in remaining.chunks_mut(period_bytes) {
                let (prefix, _) = period.split_at(part.len());
                part.copy_from_slice(prefix);
            }
        }
    }
    for scanline in scanlines
        .chunks_exact(row_bytes)
        .cycle()
        .take(height as usize)
    {
        pixels.write_all(scanline)?;
    }
    let mut png = pixels.finish()?;
    let idat_bytes = (png.len() - idat_offset - 8) as u32;
    let (_, idat) = png.split_at_mut(idat_offset);
    let (length, data) = idat.split_at_mut(4);
    length.copy_from_slice(&idat_bytes.to_be_bytes());
    let mut crc = flate2::Crc::new();
    crc.update(data);
    png.extend_from_slice(&crc.sum().to_be_bytes());
    chunk(&mut png, b"IEND", &[]);
    Ok(png)
}
