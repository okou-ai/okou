#![cfg(test)]

use std::io::ErrorKind;

use runner_rpc_proto::{
    debug_events::{MAX_BATCH_BYTES, read_batch, write_batch},
    stream::{MAX_DATA_BYTES, MAX_STREAM_FRAMES},
};
use tokio::io::AsyncReadExt;

const END: &[u8] = &[0, 0, 0, 1, 1];
const DATA: &[u8] = &[0, 0, 0, 2, 0, 42];

#[tokio::test]
async fn batches_preserve_data_frames_and_stop_at_end() {
    for len in [0, 1024, 900_000, MAX_BATCH_BYTES] {
        let data: Vec<_> = (0..=250u8).cycle().take(len).collect();
        let mut wire = Vec::with_capacity(len + 5 * (len.div_ceil(MAX_DATA_BYTES) + 1));
        write_batch(&mut wire, &data).await.unwrap();

        let mut remaining = wire.as_slice();
        for chunk in data.chunks(MAX_DATA_BYTES) {
            let (frame, rest) = remaining.split_at(5 + chunk.len());
            assert_eq!(frame[..4], (chunk.len() as u32 + 1).to_be_bytes());
            assert_eq!(frame[4], 0);
            assert_eq!(&frame[5..], chunk);
            remaining = rest;
        }
        assert_eq!(remaining, END);

        wire.push(42);
        let mut input = wire.as_slice();
        assert_eq!(read_batch(&mut input).await.unwrap(), data);
        assert_eq!(input, [42]);
    }
}

#[tokio::test]
async fn fragmented_input_appends_short_frames_in_order() {
    let wire = [DATA, &[0, 0, 0, 5, 0, 1, 2, 3, 4], END].concat();
    for split in 1..wire.len() {
        let (first, rest) = wire.split_at(split);
        let mut input = first.chain(rest);
        assert_eq!(read_batch(&mut input).await.unwrap(), [42, 1, 2, 3, 4]);
    }
}

#[tokio::test]
async fn incomplete_or_invalid_frames_never_return_a_partial_batch() {
    for suffix in [
        vec![],                                    // missing End
        vec![0, 0],                                // truncated length
        vec![0, 0, 0, 3, 0, 42],                   // truncated Data
        [&[0, 0, 0, 1, 0], END].concat(),          // empty Data
        [&[0, 0, 0, 2, 1, 42], END].concat(),      // malformed End
        [&[0, 0, 0, 2, b'{', b'}'], END].concat(), // control on input
    ] {
        let wire = [DATA, &suffix].concat();
        assert!(read_batch(&mut wire.as_slice()).await.is_err());
    }
}

#[tokio::test]
async fn rejects_excess_data_before_reading_its_payload_or_writing_any_bytes() {
    let data = vec![42; MAX_BATCH_BYTES + 1];
    let mut wire = Vec::new();
    assert!(write_batch(&mut wire, &data).await.is_err());
    assert!(wire.is_empty());

    write_batch(&mut wire, &data[..MAX_BATCH_BYTES])
        .await
        .unwrap();
    wire.truncate(wire.len() - END.len());
    wire.extend_from_slice(DATA);
    wire.extend_from_slice(END);
    let mut input = wire.as_slice();
    assert_eq!(
        read_batch(&mut input).await.unwrap_err().kind(),
        ErrorKind::InvalidData
    );
    assert_eq!(input, [&[42], END].concat());
}

#[tokio::test]
async fn tiny_frames_must_still_leave_room_for_end() {
    let mut wire = DATA.repeat(MAX_STREAM_FRAMES as usize);
    wire.extend_from_slice(END);
    let mut valid = &wire[DATA.len()..];
    assert_eq!(
        read_batch(&mut valid).await.unwrap().len(),
        MAX_STREAM_FRAMES as usize - 1
    );
    assert_eq!(
        read_batch(&mut wire.as_slice()).await.unwrap_err().kind(),
        ErrorKind::InvalidData
    );
}
