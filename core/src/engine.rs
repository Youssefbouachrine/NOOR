//! Top-level session coordinator combining packet parsing, alert logic,
//! and connection/battery monitoring.
//!
//! This is the single entry point that the Android shell (`RustBridge.kt`)
//! and the PC simulator call.

use crate::alert::{AlertEngine, AlertLevel, Decision};
use crate::config::Config;
use crate::connection::{ConnectionEvent, ConnectionMonitor, Device};
use crate::packet::{PacketError, Reading};

/// Output from feeding a BLE notification into [`NoorEngine`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UpdateOutput {
    pub decision: Decision,
    pub events: Vec<ConnectionEvent>,
}

/// Output from a periodic timeout check via [`NoorEngine::tick`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TickOutput {
    pub cane_alert: AlertLevel,
    pub events: Vec<ConnectionEvent>,
}

/// Unified NOOR core state machine.
#[derive(Debug, Clone)]
pub struct NoorEngine {
    alerts: AlertEngine,
    connections: ConnectionMonitor,
}

impl NoorEngine {
    pub fn new(cfg: Config) -> Self {
        Self {
            alerts: AlertEngine::new(cfg),
            connections: ConnectionMonitor::new(cfg),
        }
    }

    /// Process raw BLE bytes (4 bytes for cane, 12 bytes for vest, or any
    /// multiple of 4 bytes from a simulator) received at `now_ms`.
    pub fn on_bytes(&mut self, bytes: &[u8], now_ms: u64) -> Result<UpdateOutput, PacketError> {
        let readings = Reading::parse_many(bytes)?;
        Ok(self.on_readings(&readings, now_ms))
    }

    /// Process decoded readings received at `now_ms`.
    pub fn on_readings(&mut self, readings: &[Reading], now_ms: u64) -> UpdateOutput {
        let events = self.connections.on_readings(readings, now_ms);
        let decision = self.alerts.update(readings);
        UpdateOutput { decision, events }
    }

    /// Check for timed-out devices at `now_ms` and clear their alert state so
    /// a disconnected sensor never keeps the cane vibrating.
    pub fn tick(&mut self, now_ms: u64) -> TickOutput {
        let events = self.connections.check_timeouts(now_ms);
        for event in &events {
            if let ConnectionEvent::Disconnected(device) = event {
                for &sensor in device.sensors() {
                    self.alerts.forget(sensor);
                }
            }
        }
        TickOutput {
            cane_alert: self.alerts.current_cane_alert(),
            events,
        }
    }

    pub fn is_connected(&self, device: Device) -> bool {
        self.connections.is_connected(device)
    }

    pub fn battery_percent(&self, device: Device) -> Option<u8> {
        self.connections.battery_percent(device)
    }

    pub fn reset(&mut self) {
        self.alerts.reset();
        self.connections.reset();
    }
}
