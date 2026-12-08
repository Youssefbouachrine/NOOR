//! Alert logic: turns filtered distances into alert levels and speech.
//!
//! Rules:
//! - Distances are filtered first (median), so one bad reading does nothing.
//! - Each sensor has a level: None, Info, Warning, Urgent.
//! - The level goes UP immediately but goes DOWN only with a safety margin
//!   (hysteresis), so it does not flicker near a threshold.
//! - The cane vibrates at the HIGHEST level among all sensors (the vest
//!   included), because the user holds the cane.
//! - The app speaks only when a sensor's level RISES to Warning or Urgent.
//!   It never repeats the same sentence while the obstacle stays there.
//! - If several sensors want to speak at the same time: the highest level
//!   first, then the vest before the cane (the cane cannot see chest and
//!   head level), then the closest obstacle.

use std::cmp::Reverse;
use std::collections::HashMap;

use crate::config::Config;
use crate::filter::MedianFilter;
use crate::packet::{Distance, Reading, SensorId};

/// How dangerous the closest obstacle is. The numbers are the values written
/// to the cane's Alert characteristic (see `docs/ble-protocol.md`).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum AlertLevel {
    None = 0,
    Info = 1,
    Warning = 2,
    Urgent = 3,
}

impl AlertLevel {
    pub fn as_u8(self) -> u8 {
        self as u8
    }
}

/// Level from a distance alone, with every threshold pushed out by `margin_cm`.
fn level_with_margin(distance: Distance, margin_cm: u16, cfg: &Config) -> AlertLevel {
    let cm = match distance {
        Distance::NoEcho => return AlertLevel::None,
        Distance::Cm(cm) => u32::from(cm),
    };
    let margin = u32::from(margin_cm);

    if cm < u32::from(cfg.urgent_cm) + margin {
        AlertLevel::Urgent
    } else if cm < u32::from(cfg.warning_cm) + margin {
        AlertLevel::Warning
    } else if cm < u32::from(cfg.info_cm) + margin {
        AlertLevel::Info
    } else {
        AlertLevel::None
    }
}

/// New level for a sensor, given its distance and its current level.
///
/// Going up is immediate. Going down needs the distance to be beyond the
/// threshold by `hysteresis_cm`.
pub fn level_for(distance: Distance, current: AlertLevel, cfg: &Config) -> AlertLevel {
    let raw = level_with_margin(distance, 0, cfg);
    let relaxed = level_with_margin(distance, cfg.hysteresis_cm, cfg);
    raw.max(current.min(relaxed))
}

/// Something to say to the user. Kotlin turns it into a sentence in the
/// user's language ("Obstacle ahead, one meter" / "Head level, stop").
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Speech {
    pub sensor: SensorId,
    pub level: AlertLevel,
    pub distance_cm: u16,
}

/// Result of one update.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Decision {
    /// Value to write to the cane's Alert characteristic.
    pub cane_alert: AlertLevel,
    /// What to say now, if anything.
    pub speech: Option<Speech>,
}

#[derive(Debug, Clone)]
struct SensorState {
    filter: MedianFilter,
    level: AlertLevel,
}

/// Keeps the state of every sensor and decides what to do.
#[derive(Debug, Clone)]
pub struct AlertEngine {
    cfg: Config,
    sensors: HashMap<SensorId, SensorState>,
}

impl AlertEngine {
    pub fn new(cfg: Config) -> Self {
        Self { cfg, sensors: HashMap::new() }
    }

    /// Feed new readings (one from the cane, or the 3 of a vest notification)
    /// and get the decision.
    pub fn update(&mut self, readings: &[Reading]) -> Decision {
        let window = self.cfg.filter_window;
        let mut candidates: Vec<Speech> = Vec::new();

        for reading in readings {
            let state = self
                .sensors
                .entry(reading.sensor)
                .or_insert_with(|| SensorState {
                    filter: MedianFilter::new(window),
                    level: AlertLevel::None,
                });

            let filtered = state.filter.push(reading.distance);
            let previous = state.level;
            let level = level_for(filtered, previous, &self.cfg);
            state.level = level;

            if level > previous && level >= AlertLevel::Warning {
                if let Distance::Cm(distance_cm) = filtered {
                    candidates.push(Speech { sensor: reading.sensor, level, distance_cm });
                }
            }
        }

        let cane_alert = self.current_cane_alert();

        let speech = candidates
            .into_iter()
            .max_by_key(|s| (s.level, s.sensor.is_vest(), Reverse(s.distance_cm)));

        Decision { cane_alert, speech }
    }

    /// Highest current alert level across all active sensors.
    pub fn current_cane_alert(&self) -> AlertLevel {
        self.sensors
            .values()
            .map(|s| s.level)
            .max()
            .unwrap_or(AlertLevel::None)
    }

    /// Forget one sensor (for example when its device is disconnected), so a
    /// lost sensor cannot keep the cane vibrating.
    pub fn forget(&mut self, sensor: SensorId) {
        self.sensors.remove(&sensor);
    }

    /// Forget everything.
    pub fn reset(&mut self) {
        self.sensors.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cm(v: u16) -> Distance {
        Distance::Cm(v)
    }

    fn level(distance: Distance, current: AlertLevel) -> AlertLevel {
        level_for(distance, current, &Config::default())
    }

    #[test]
    fn thresholds_with_no_history() {
        use AlertLevel::*;
        assert_eq!(level(cm(0), None), Urgent);
        assert_eq!(level(cm(49), None), Urgent);
        assert_eq!(level(cm(50), None), Warning);
        assert_eq!(level(cm(99), None), Warning);
        assert_eq!(level(cm(100), None), Info);
        assert_eq!(level(cm(199), None), Info);
        assert_eq!(level(cm(200), None), None);
        assert_eq!(level(Distance::NoEcho, None), None);
    }

    #[test]
    fn level_goes_up_immediately() {
        assert_eq!(level(cm(40), AlertLevel::None), AlertLevel::Urgent);
        assert_eq!(level(cm(90), AlertLevel::Info), AlertLevel::Warning);
    }

    #[test]
    fn level_goes_down_only_with_a_margin() {
        use AlertLevel::*;
        // Urgent threshold is 50 cm, margin 10 cm
        assert_eq!(level(cm(55), Urgent), Urgent); // inside the margin
        assert_eq!(level(cm(59), Urgent), Urgent);
        assert_eq!(level(cm(60), Urgent), Warning); // margin passed
        // Warning threshold is 100 cm
        assert_eq!(level(cm(105), Warning), Warning);
        assert_eq!(level(cm(110), Warning), Info);
        // Info threshold is 200 cm
        assert_eq!(level(cm(205), Info), Info);
        assert_eq!(level(cm(210), Info), None);
    }

    #[test]
    fn level_can_drop_several_steps_at_once() {
        assert_eq!(level(cm(500), AlertLevel::Urgent), AlertLevel::None);
        assert_eq!(level(Distance::NoEcho, AlertLevel::Urgent), AlertLevel::None);
    }

    #[test]
    fn no_flicker_around_a_threshold() {
        let cfg = Config::default();
        let mut current = AlertLevel::None;
        let mut seen = Vec::new();
        for d in [98, 102, 99, 105, 97, 111] {
            current = level_for(cm(d), current, &cfg);
            seen.push(current);
        }
        use AlertLevel::*;
        assert_eq!(seen, vec![Warning, Warning, Warning, Warning, Warning, Info]);
    }
}