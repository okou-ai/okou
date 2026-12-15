use super::*;

#[test]
fn http_dates_preserve_the_provider_minimum_in_utc() {
    let now = "1994-11-06T08:49:36.250".parse().unwrap();
    for value in [
        "Sun, 06 Nov 1994 08:49:37 GMT",
        "Sunday, 06-Nov-94 08:49:37 GMT",
        "Sun Nov  6 08:49:37 1994",
        "Sun Nov 06 08:49:37 1994",
    ] {
        let retry = ObjectDownloadRetryBudget::default()
            .next_retry(http_date_delay(value, now))
            .unwrap();
        assert_eq!(retry.delay(), Duration::from_millis(750), "{value}");
    }
}

#[test]
fn rfc850_rolls_back_only_beyond_fifty_years() {
    let now = "2026-11-06T08:49:37".parse().unwrap();
    // The cutoff itself is Friday in 2076. One second later resolves to Saturday in 1976.
    let cutoff = http_date_delay("Friday, 06-Nov-76 08:49:37 GMT", now).unwrap();
    assert!(cutoff > OBJECT_DOWNLOAD_BUDGET);
    assert_eq!(
        http_date_delay("Saturday, 06-Nov-76 08:49:38 GMT", now),
        Some(Duration::ZERO)
    );
}
