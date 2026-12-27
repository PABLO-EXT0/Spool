use spool_core::SpoolError;

/// Parses a single HTTP `Range` header value according to RFC 9110 §14.1.2.
///
/// Supports:
/// - `bytes=start-end` (clamping `end` to `total_len - 1`)
/// - `bytes=start-`
/// - `bytes=-suffix`
///
/// Returns `Ok(None)` if the header is empty, `Ok(Some((start, end)))` for a
/// valid inclusive byte range, or `Err(SpoolError::RangeNotSatisfiable)` for
/// invalid syntax, empty files, multi-range requests, or out-of-bounds ranges.
pub fn parse_range_header(header: &str, total_len: u64) -> Result<Option<(u64, u64)>, SpoolError> {
    let trimmed = header.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }

    let Some((unit, spec)) = trimmed.split_once('=') else {
        return Err(SpoolError::RangeNotSatisfiable);
    };

    if !unit.trim().eq_ignore_ascii_case("bytes") {
        return Err(SpoolError::RangeNotSatisfiable);
    }

    if total_len == 0 {
        return Err(SpoolError::RangeNotSatisfiable);
    }

    let spec = spec.trim();
    if spec.is_empty() || spec.contains(',') {
        return Err(SpoolError::RangeNotSatisfiable);
    }

    let Some((start_str, end_str)) = spec.split_once('-') else {
        return Err(SpoolError::RangeNotSatisfiable);
    };

    if end_str.contains('-') {
        return Err(SpoolError::RangeNotSatisfiable);
    }

    let start_str = start_str.trim();
    let end_str = end_str.trim();
    let last_byte = total_len - 1;

    match (start_str.is_empty(), end_str.is_empty()) {
        // bytes=-
        (true, true) => Err(SpoolError::RangeNotSatisfiable),
        // bytes=-suffix
        (true, false) => {
            let suffix = parse_u64_strict(end_str).ok_or(SpoolError::RangeNotSatisfiable)?;
            if suffix == 0 {
                return Err(SpoolError::RangeNotSatisfiable);
            }
            let start = total_len.saturating_sub(suffix);
            Ok(Some((start, last_byte)))
        }
        // bytes=start-
        (false, true) => {
            let start = parse_u64_strict(start_str).ok_or(SpoolError::RangeNotSatisfiable)?;
            if start >= total_len {
                return Err(SpoolError::RangeNotSatisfiable);
            }
            Ok(Some((start, last_byte)))
        }
        // bytes=start-end
        (false, false) => {
            let start = parse_u64_strict(start_str).ok_or(SpoolError::RangeNotSatisfiable)?;
            let end = parse_u64_strict(end_str).ok_or(SpoolError::RangeNotSatisfiable)?;
            if start >= total_len || start > end {
                return Err(SpoolError::RangeNotSatisfiable);
            }
            Ok(Some((start, end.min(last_byte))))
        }
    }
}

fn parse_u64_strict(s: &str) -> Option<u64> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse::<u64>().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_header_returns_none() {
        assert_eq!(parse_range_header("", 100).unwrap(), None);
        assert_eq!(parse_range_header("   ", 100).unwrap(), None);
    }

    #[test]
    fn parses_closed_range() {
        assert_eq!(parse_range_header("bytes=0-9", 100).unwrap(), Some((0, 9)));
        assert_eq!(
            parse_range_header("bytes=10-50", 100).unwrap(),
            Some((10, 50))
        );
        assert_eq!(parse_range_header("BYTES=5-5", 100).unwrap(), Some((5, 5)));
    }

    #[test]
    fn clamps_end_to_eof() {
        assert_eq!(
            parse_range_header("bytes=90-999", 100).unwrap(),
            Some((90, 99))
        );
    }

    #[test]
    fn parses_open_ended_range() {
        assert_eq!(
            parse_range_header("bytes=25-", 100).unwrap(),
            Some((25, 99))
        );
        assert_eq!(
            parse_range_header("bytes=99-", 100).unwrap(),
            Some((99, 99))
        );
    }

    #[test]
    fn parses_suffix_range() {
        assert_eq!(
            parse_range_header("bytes=-10", 100).unwrap(),
            Some((90, 99))
        );
        assert_eq!(
            parse_range_header("bytes=-500", 100).unwrap(),
            Some((0, 99))
        );
    }

    #[test]
    fn rejects_empty_file() {
        assert!(matches!(
            parse_range_header("bytes=0-0", 0),
            Err(SpoolError::RangeNotSatisfiable)
        ));
        assert!(matches!(
            parse_range_header("bytes=0-", 0),
            Err(SpoolError::RangeNotSatisfiable)
        ));
        assert!(matches!(
            parse_range_header("bytes=-10", 0),
            Err(SpoolError::RangeNotSatisfiable)
        ));
    }

    #[test]
    fn rejects_out_of_bounds_and_malformed_ranges() {
        for bad in [
            "bytes=100-110",
            "bytes=100-",
            "bytes=50-20",
            "bytes=-0",
            "bytes=-",
            "bytes=abc-def",
            "bytes=0-10,20-30",
            "items=0-10",
            "bytes=+0-10",
            "bytes=0-10-20",
            "invalid",
        ] {
            assert!(
                matches!(
                    parse_range_header(bad, 100),
                    Err(SpoolError::RangeNotSatisfiable)
                ),
                "expected RangeNotSatisfiable for {bad:?}"
            );
        }
    }
}
