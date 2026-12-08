//! Connection timeout and battery monitoring for NOOR devices.
//!
//! Tracks logical devices (`Cane` and `Vest`) rather than Bluetooth addresses,
//! so the same logic works whether the packets come from two ESP32s
//! (`NOOR-CANE` + `NOOR-VEST`) or from one phone simulator (`NOOR-SIM`).

use crate::config::Config;
use crate::packet::{Battery, Reading, SensorId};

/// Extra battery percentage above `low_battery_percent` needed before a
/// low-battery warning can fire again.
const BATTERY_HYSTERESIS_PERCENT: u8 = 5;

/// Logical hardware unit.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Device {
    Cane,
    Vest,
}

impl Device {
    /// Which logical device owns `sensor`.
    pub fn from_sensor(sensor: SensorId) -> Self {
        if sensor.is_vest() {
            Self::Vest
        } else {
            Self::Cane
        }
    }

    /// Sensors belonging to this device.
    pub fn sensors(self) -> &'static [SensorId] {
        match self {
            Self::Cane => &[SensorId::CaneFront],
            Self::Vest => &[
                SensorId::VestLeft,
                SensorId::VestCenter,
                SensorId::VestRight,
            ],
        }
    }
}

/// Something Kotlin should announce or display about device health.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnectionEvent {
    Connected(Device),
    Disconnected(Device),
    LowBattery { device: Device, percent: u8 },
}

#[derive(Debug, Clone, Copy, Default)]
struct DeviceState {
    connected: bool,
    last_seen_ms: u64,
    battery: Option<u8>,
    low_battery_warned: bool,
}

/// Watches packet arrival times and battery levels for the cane and the vest.
#[derive(Debug, Clone)]
pub struct ConnectionMonitor {
    cfg: Config,
    cane: DeviceState,
    vest: DeviceState,
}

impl ConnectionMonitor {
    pub fn new(cfg: Config) -> Self {
        Self {
            cfg,
            cane: DeviceState::default(),
            vest: DeviceState::default(),
        }
    }

    fn state_mut(&mut self, device: Device) -> &mut DeviceState {
        match device {
            Device::Cane => &mut self.cane,
            Device::Vest => &mut self.vest,
        }
    }

    fn state(&self, device: Device) -> &DeviceState {
        match device {
            Device::Cane => &self.cane,
            Device::Vest => &self.vest,
        }
    }

    /// Record incoming readings at `now_ms` (monotonic milliseconds).
    pub fn on_readings(&mut self, readings: &[Reading], now_ms: u64) -> Vec<ConnectionEvent> {
        let mut events = Vec::new();
        let threshold = self.cfg.low_battery_percent;
        let reset_threshold = threshold.saturating_add(BATTERY_HYSTERESIS_PERCENT);

        for reading in readings {
            let device = Device::from_sensor(reading.sensor);
            let state = self.state_mut(device);
            state.last_seen_ms = now_ms;

            if !state.connected {
                state.connected = true;
                events.push(ConnectionEvent::Connected(device));
            }

            if let Battery::Percent(percent) = reading.battery {
                state.battery = Some(percent);
                if percent <= threshold && !state.low_battery_warned {
                    state.low_battery_warned = true;
                    events.push(ConnectionEvent::LowBattery { device, percent });
                } else if percent > reset_threshold {
                    state.low_battery_warned = false;
                }
            }
        }

        events
    }

    /// Check whether any connected device has stopped sending for `timeout_ms`.
    pub fn check_timeouts(&mut self, now_ms: u64) -> Vec<ConnectionEvent> {
        let mut events = Vec::new();
        let timeout_ms = self.cfg.timeout_ms;

        for device in [Device::Cane, Device::Vest] {
            let state = self.state_mut(device);
            if state.connected && now_ms.saturating_sub(state.last_seen_ms) >= timeout_ms {
                state.connected = false;
                events.push(ConnectionEvent::Disconnected(device));
            }
        }

        events
    }

    /// Whether `device` is currently considered connected.
    pub fn is_connected(&self, device: Device) -> bool {
        self.state(device).connected
    }

    /// Latest known battery percentage for `device`, if any.
    pub fn battery_percent(&self, device: Device) -> Option<u8> {
        self.state(device).battery
    }

    /// Forget all device state.
    pub fn reset(&mut self) {
        self.cane = DeviceState::default();
        self.vest = DeviceState::default();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::packet::Distance;

    fn pkt(sensor: SensorId, battery: Battery) -> Reading {
        Reading {
            sensor,
            distance: Distance::Cm(150),
            battery,
        }
    }

    #[test]
    fn never_connected_device_does_not_time_out() {
        let mut mon = ConnectionMonitor::new(Config::default());
        assert!(mon.check_timeouts(5_000).is_empty());
        assert!(!mon.is_connected(Device::Cane));
        assert!(!mon.is_connected(Device::Vest));
    }

    #[test]
    fn emits_connected_once_then_disconnected_after_timeout() {
        let mut mon = ConnectionMonitor::new(Config::default());

        let ev1 = mon.on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(80))], 100);
        assert_eq!(ev1, vec![ConnectionEvent::Connected(Device::Cane)]);
        assert!(mon.is_connected(Device::Cane));

        // Subsequent readings do not re-emit Connected
        let ev2 = mon.on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(80))], 200);
        assert!(ev2.is_empty());

        // 999 ms after last packet (200 + 999 = 1199): still alive
        assert!(mon.check_timeouts(1199).is_empty());

        // 1000 ms after last packet: disconnected once
        assert_eq!(
            mon.check_timeouts(1200),
            vec![ConnectionEvent::Disconnected(Device::Cane)]
        );
        assert!(!mon.is_connected(Device::Cane));

        // Checking again does not repeat Disconnected
        assert!(mon.check_timeouts(2000).is_empty());
    }

    #[test]
    fn reconnects_when_packets_resume() {
        let mut mon = ConnectionMonitor::new(Config::default());

        mon.on_readings(&[pkt(SensorId::VestLeft, Battery::Unknown)], 0);
        assert_eq!(
            mon.check_timeouts(1000),
            vec![ConnectionEvent::Disconnected(Device::Vest)]
        );

        let ev = mon.on_readings(&[pkt(SensorId::VestCenter, Battery::Unknown)], 1500);
        assert_eq!(ev, vec![ConnectionEvent::Connected(Device::Vest)]);
        assert!(mon.is_connected(Device::Vest));
    }

    #[test]
    fn vest_packet_with_three_sensors_emits_connected_once() {
        let mut mon = ConnectionMonitor::new(Config::default());
        let ev = mon.on_readings(
            &[
                pkt(SensorId::VestLeft, Battery::Percent(70)),
                pkt(SensorId::VestCenter, Battery::Percent(70)),
                pkt(SensorId::VestRight, Battery::Percent(70)),
            ],
            0,
        );
        assert_eq!(ev, vec![ConnectionEvent::Connected(Device::Vest)]);
        assert_eq!(mon.battery_percent(Device::Vest), Some(70));
    }

    #[test]
    fn low_battery_warns_once_and_uses_hysteresis() {
        let mut mon = ConnectionMonitor::new(Config::default());

        // 20% triggers warning
        let ev = mon.on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(20))], 0);
        assert_eq!(
            ev,
            vec![
                ConnectionEvent::Connected(Device::Cane),
                ConnectionEvent::LowBattery {
                    device: Device::Cane,
                    percent: 20,
                }
            ]
        );

        // Hovering at 21% or 15% does not spam
        assert!(mon
            .on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(21))], 100)
            .is_empty());
        assert!(mon
            .on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(15))], 200)
            .is_empty());

        // Charging past 25% resets the warning flag
        assert!(mon
            .on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(26))], 300)
            .is_empty());

        // Dropping back to 20% warns again
        let ev2 = mon.on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(20))], 400);
        assert_eq!(
            ev2,
            vec![ConnectionEvent::LowBattery {
                device: Device::Cane,
                percent: 20,
            }]
        );
    }

    #[test]
    fn unknown_battery_does_not_trigger_low_battery_or_overwrite_known() {
        let mut mon = ConnectionMonitor::new(Config::default());
        mon.on_readings(&[pkt(SensorId::CaneFront, Battery::Percent(60))], 0);
        let ev = mon.on_readings(&[pkt(SensorId::CaneFront, Battery::Unknown)], 100);
        assert!(ev.is_empty());
        assert_eq!(mon.battery_percent(Device::Cane), Some(60));
    }
}
