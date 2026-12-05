//! Client I/O errors for codec failures and Guest error responses.

use std::io;

use guest_control_proto::ProtocolError;

pub(crate) fn invalid_input(error: ProtocolError) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, error.to_string())
}

pub(crate) fn invalid_data(error: ProtocolError) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, error.to_string())
}

pub(crate) fn guest_error(payload: &[u8]) -> io::Error {
    match guest_control_proto::decode_error(payload) {
        Ok(message) => io::Error::other(message.to_owned()),
        Err(error) => invalid_data(error),
    }
}
