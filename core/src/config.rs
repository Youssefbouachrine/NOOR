//! Tunable settings. Change them here after tests with the real sensors.

/// Settings used by the filter and the alert engine.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Config {
    /// Closer than this: urgent alert (cm).
    pub urgent_cm: u16,
    /// Closer than this: warning (cm).
    pub warning_cm: u16,
    /// Closer than this: info alert (cm).
    pub info_cm: u16,
    /// Extra distance needed before an alert level goes DOWN (cm).
    /// Prevents flickering when an obstacle sits right at a threshold.
    pub hysteresis_cm: u16,
    /// Number of readings used by the median filter.
    /// At 10 readings per second, 3 readings = about 200 ms before a real
    /// change is trusted.
    pub filter_window: usize,
    /// If no packet arrives from a device for this long (ms), mark it disconnected.
    pub timeout_ms: u64,
    /// Warn when battery drops to or below this percentage.
    pub low_battery_percent: u8,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            urgent_cm: 50,
            warning_cm: 100,
            info_cm: 200,
            hysteresis_cm: 10,
            filter_window: 3,
            timeout_ms: 1_000,
            low_battery_percent: 20,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_thresholds_are_ordered() {
        let c = Config::default();
        assert!(c.urgent_cm < c.warning_cm);
        assert!(c.warning_cm < c.info_cm);
        assert!(c.filter_window >= 1);
    }
}