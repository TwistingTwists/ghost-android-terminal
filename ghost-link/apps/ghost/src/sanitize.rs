pub(crate) const MAX_ERROR_DETAIL_LEN: usize = 200;

/// Returns `detail` trimmed if it is non-empty, bounded, printable ASCII, and free of
/// known secrets or invitation prefixes (`ghost1.` case-insensitive).
pub(crate) fn sanitize_detail(detail: &str, secrets: &[&str]) -> Option<String> {
    let trimmed = detail.trim();
    if trimmed.is_empty()
        || trimmed.len() > MAX_ERROR_DETAIL_LEN
        || !trimmed.bytes().all(|b| (0x20..=0x7e).contains(&b))
        || trimmed.to_ascii_lowercase().contains("ghost1.")
        || secrets
            .iter()
            .any(|secret| !secret.is_empty() && trimmed.contains(secret))
    {
        return None;
    }
    Some(trimmed.to_owned())
}

pub(crate) fn sanitize_message(prefix: &str, detail: &str, secrets: &[&str]) -> String {
    match sanitize_detail(detail, secrets) {
        Some(clean) => format!("{prefix}: {clean}"),
        None => prefix.to_owned(),
    }
}

pub(crate) fn sanitize_error(prefix: &str, err: &anyhow::Error, secrets: &[&str]) -> anyhow::Error {
    anyhow::anyhow!("{}", sanitize_message(prefix, &err.to_string(), secrets))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_detail_and_error_enforce_ascii_length_and_secret_redaction() {
        assert_eq!(
            sanitize_detail("  Device not authorized  ", &[]),
            Some("Device not authorized".to_owned())
        );
        assert_eq!(sanitize_detail("   ", &[]), None);
        assert_eq!(sanitize_detail("\x1b[31mred\x1b[0m", &[]), None);
        assert_eq!(sanitize_detail("line1\nline2", &[]), None);
        assert_eq!(
            sanitize_detail(&"a".repeat(MAX_ERROR_DETAIL_LEN + 1), &[]),
            None
        );
        assert_eq!(
            sanitize_detail(&"a".repeat(MAX_ERROR_DETAIL_LEN), &[]),
            Some("a".repeat(MAX_ERROR_DETAIL_LEN))
        );

        assert_eq!(sanitize_detail("bad ghost1.abc.def", &[]), None);
        assert_eq!(sanitize_detail("bad GHOST1.abc.def", &[]), None);
        assert_eq!(
            sanitize_detail("ticket leaked: SECRET_TICKET", &["", "SECRET_TICKET"]),
            None
        );

        let err = anyhow::anyhow!("rejected token SECRET_TOKEN");
        let sanitized = sanitize_error("Host rejected", &err, &["SECRET_TOKEN", "SECRET_TICKET"]);
        assert_eq!(sanitized.to_string(), "Host rejected");

        let clean_err = anyhow::anyhow!("Invalid or expired invitation");
        let preserved = sanitize_error("Host rejected", &clean_err, &["SECRET_TOKEN"]);
        assert_eq!(
            preserved.to_string(),
            "Host rejected: Invalid or expired invitation"
        );
    }
}
