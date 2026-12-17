//! RFC 7798 single NAL units and fragmentation units for VideoToolbox.
//! The bundled RTP payloader drops IDR_N_LP (type 20) and only constructs
//! fragmentation headers for types 0, 1 and 19. Keep the original NAL type,
//! layer and temporal ID for every slice, including CRA and multi-slice IDRs.
use bytes::{Bytes, BytesMut};
use webrtc::rtp::{Error, codecs::h265::HevcPayloader, packetizer::Payloader};

#[derive(Debug)]
pub(super) struct Hevc;

impl Payloader for Hevc {
    fn payload(&mut self, mtu: usize, frame: &Bytes) -> Result<Vec<Bytes>, Error> {
        if mtu <= 3 {
            return Err(Error::ErrBufferTooSmall);
        }
        let (mut offsets, prefix) = HevcPayloader::parse(frame);
        if offsets.first() != Some(&0) {
            return Err(Error::ErrShortPacket);
        }
        offsets.push(frame.len());
        let mut packets = Vec::new();
        for (&start, &end) in offsets.iter().zip(offsets.iter().skip(1)) {
            let nal = frame.slice(start + prefix..end);
            let &[first, second, ref body @ ..] = nal.as_ref() else {
                return Err(Error::ErrShortPacket);
            };
            if nal.len() <= mtu {
                packets.push(nal);
                continue;
            }
            let chunks = body.chunks(mtu - 3);
            let last = chunks.len() - 1;
            for (index, part) in chunks.enumerate() {
                let start = u8::from(index == 0) << 7;
                let end = u8::from(index == last) << 6;
                let kind = (first >> 1) & 0x3f;
                let mut fragment = BytesMut::with_capacity(3 + part.len());
                fragment.extend_from_slice(&[
                    (first & 0x81) | (49 << 1),
                    second,
                    start | end | kind,
                ]);
                fragment.extend_from_slice(part);
                packets.push(fragment.freeze());
            }
        }
        Ok(packets)
    }

    fn clone_to(&self) -> Box<dyn Payloader + Send + Sync> {
        Box::new(Self)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preserves_parameter_sets_and_complete_hevc_slices_at_an_exact_fragment_boundary() {
        for kind in [1, 19, 20, 21, 39] {
            let frame = Bytes::from(vec![
                0,
                0,
                0,
                1,
                64,
                1,
                9,
                0,
                0,
                0,
                1,
                kind << 1,
                3,
                1,
                2,
                3,
                4,
                5,
                6,
                7,
                8,
            ]);
            let packets = Hevc.payload(7, &frame).unwrap();
            assert_eq!(
                packets,
                vec![
                    Bytes::from_static(&[64, 1, 9]),
                    Bytes::from(vec![98, 3, 128 | kind, 1, 2, 3, 4]),
                    Bytes::from(vec![98, 3, 64 | kind, 5, 6, 7, 8]),
                ]
            );
        }
    }
}
