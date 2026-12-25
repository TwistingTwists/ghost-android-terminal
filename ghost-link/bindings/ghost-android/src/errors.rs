//! Stable JNI codes. Keep in sync with Kotlin LinkError. Only this adapter knows
//! the legacy ghostd wire messages. Unknown failures must never remove a shortcut.
use jni::{
    JNIEnv,
    objects::{JThrowable, JValue},
};
use std::io::ErrorKind;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(i32)]
pub enum Code {
    Other = 0,
    Denied = 1,
    Busy = 2,
    Unavailable = 3,
    Ended = 4,
    Limit = 5,
    Invalid = 6,
    Unreachable = 7,
    Timeout = 8,
    Reset = 9,
    Closed = 10,
    Unsupported = 11,
    TooLarge = 12,
    PartialMismatch = 13,
    DestinationExists = 14,
    Full = 15,
    OfferChanged = 16,
}

pub fn classify(error: &anyhow::Error) -> Code {
    for cause in error.chain() {
        if let Some(io) = cause.downcast_ref::<std::io::Error>() {
            match io.kind() {
                ErrorKind::TimedOut => return Code::Timeout,
                ErrorKind::ConnectionReset => return Code::Reset,
                ErrorKind::BrokenPipe | ErrorKind::UnexpectedEof => return Code::Closed,
                ErrorKind::StorageFull => return Code::Full,
                _ => {}
            }
        }
        if cause.is::<tokio::time::error::Elapsed>() {
            return Code::Timeout;
        }
        let message = cause.to_string();
        match message.as_str() {
            "Device not authorized" | "Device access revoked" => return Code::Denied,
            "Session already attached" => return Code::Busy,
            "Session unavailable" => return Code::Unavailable,
            "Session ended" => return Code::Ended,
            "Session limit reached" => return Code::Limit,
            "host identity changed"
            | "Invalid session ID"
            | "Invalid session cursor"
            | "Session ID already used"
            | "invalid address" => return Code::Invalid,
            "Host unreachable" => return Code::Unreachable,
            "File exceeds 256 MiB" => return Code::TooLarge,
            "Partial file changed" => return Code::PartialMismatch,
            "Destination exists" => return Code::DestinationExists,
            "Image folder full" | "Inbox full" => return Code::Full,
            s if s.contains("Offer changed") => return Code::OfferChanged,
            s if s.starts_with("unknown variant ") => return Code::Unsupported,
            _ => {}
        }
        let lower = message.to_ascii_lowercase();
        if lower.contains("timed out")
            || lower.contains("timeout")
            || lower.contains("did not respond")
        {
            return Code::Timeout;
        }
        if lower.contains("reset") {
            return Code::Reset;
        }
        if lower.contains("closed") || lower.contains("end of file") {
            return Code::Closed;
        }
    }
    Code::Other
}

pub fn throw(env: &mut JNIEnv<'_>, code: Code, message: &str) -> jni::errors::Result<()> {
    let detail = env.new_string(message)?;
    let exception = env.new_object(
        "dev/local/ghostterm/link/transport/LinkFailure",
        "(ILjava/lang/String;)V",
        &[JValue::Int(code as i32), JValue::Object(&detail)],
    )?;
    env.throw(JThrowable::from(exception))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn host_reply_and_transport_context_keep_their_meaning() {
        for (reply, code) in [
            ("Device not authorized", Code::Denied),
            ("Device access revoked", Code::Denied),
            ("Session already attached", Code::Busy),
            ("Session unavailable", Code::Unavailable),
            ("Session ended", Code::Ended),
            ("Session limit reached", Code::Limit),
            ("Session ID already used", Code::Invalid),
            ("host identity changed", Code::Invalid),
            ("unknown variant `Files`", Code::Unsupported),
            ("Partial file changed", Code::PartialMismatch),
            ("Destination exists", Code::DestinationExists),
            ("Image folder full", Code::Full),
            ("Inbox full", Code::Full),
            ("File exceeds 256 MiB", Code::TooLarge),
            ("Offer changed", Code::OfferChanged),
            ("Host response: Offer changed", Code::OfferChanged),
            ("unexpected text: Session ended", Code::Other),
        ] {
            assert_eq!(
                classify(&anyhow::anyhow!(reply).context("Host response")),
                code
            );
        }
        let timed_out = anyhow::Error::new(std::io::Error::from(ErrorKind::TimedOut));
        assert_eq!(classify(&timed_out), Code::Timeout);
        assert_eq!(
            classify(&timed_out.context("Host unreachable")),
            Code::Unreachable
        );
        for message in [
            "Timed out opening forwarded stream",
            "Timed out claiming pairing code",
            "Host watch timed out",
        ] {
            assert_eq!(classify(&anyhow::anyhow!(message)), Code::Timeout);
        }
        assert_eq!(Code::OfferChanged as i32, 16);
    }
}
