//! Median filter for noisy ultrasonic distances.
//!
//! Ultrasonic sensors sometimes return one random wrong value (a spike).
//! The median of the last few readings ignores a single spike but still
//! follows a real change after a short delay.

use std::collections::VecDeque;

use crate::packet::{Distance, NO_ECHO};

/// Median of the last `window` readings.
///
/// "No echo" counts as the largest possible distance, so one missing echo
/// among close readings is ignored, and one close reading among missing
/// echoes is ignored too.
#[derive(Debug, Clone)]
pub struct MedianFilter {
    window: usize,
    values: VecDeque<u16>,
}

impl MedianFilter {
    /// `window` is the number of readings kept (a window of 0 is treated as 1).
    pub fn new(window: usize) -> Self {
        let window = window.max(1);
        Self { window, values: VecDeque::with_capacity(window) }
    }

    /// Add a reading and get the filtered distance.
    ///
    /// Until the window is full, the median of the readings received so far
    /// is used. With an even number of readings the CLOSER of the two middle
    /// values is taken: when unsure, warn earlier.
    pub fn push(&mut self, distance: Distance) -> Distance {
        let raw = match distance {
            Distance::Cm(cm) => cm,
            Distance::NoEcho => NO_ECHO,
        };

        if self.values.len() == self.window {
            self.values.pop_front();
        }
        self.values.push_back(raw);

        let mut sorted: Vec<u16> = self.values.iter().copied().collect();
        sorted.sort_unstable();
        let median = sorted[(sorted.len() - 1) / 2];

        if median == NO_ECHO {
            Distance::NoEcho
        } else {
            Distance::Cm(median)
        }
    }

    /// Forget all readings (for example after a reconnection).
    pub fn clear(&mut self) {
        self.values.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cm(v: u16) -> Distance {
        Distance::Cm(v)
    }

    #[test]
    fn first_reading_passes_through() {
        let mut f = MedianFilter::new(3);
        assert_eq!(f.push(cm(120)), cm(120));
    }

    #[test]
    fn a_single_spike_is_ignored() {
        let mut f = MedianFilter::new(3);
        f.push(cm(100));
        f.push(cm(100));
        assert_eq!(f.push(cm(30)), cm(100));
    }

    #[test]
    fn a_real_change_is_followed_after_two_readings() {
        let mut f = MedianFilter::new(3);
        f.push(cm(200));
        f.push(cm(200));
        assert_eq!(f.push(cm(50)), cm(200)); // could still be a spike
        assert_eq!(f.push(cm(50)), cm(50)); // confirmed
    }

    #[test]
    fn a_single_missing_echo_is_ignored() {
        let mut f = MedianFilter::new(3);
        f.push(cm(100));
        f.push(cm(100));
        assert_eq!(f.push(Distance::NoEcho), cm(100));
    }

    #[test]
    fn repeated_missing_echo_becomes_no_echo() {
        let mut f = MedianFilter::new(3);
        f.push(cm(100));
        f.push(Distance::NoEcho);
        assert_eq!(f.push(Distance::NoEcho), Distance::NoEcho);
    }

    #[test]
    fn even_count_takes_the_closer_value() {
        let mut f = MedianFilter::new(3);
        f.push(cm(100));
        assert_eq!(f.push(Distance::NoEcho), cm(100));
    }

    #[test]
    fn window_of_one_or_zero_does_not_filter() {
        for window in [0, 1] {
            let mut f = MedianFilter::new(window);
            assert_eq!(f.push(cm(100)), cm(100));
            assert_eq!(f.push(cm(30)), cm(30));
        }
    }

    #[test]
    fn clear_forgets_old_readings() {
        let mut f = MedianFilter::new(3);
        f.push(cm(300));
        f.push(cm(300));
        f.clear();
        assert_eq!(f.push(cm(40)), cm(40));
    }
}