//! End-to-end tests for the NOOR Rust core.
//!
//! Feeds raw BLE packets (just like Kotlin will) through parsing, median
//! filtering, alert decisions, and connection monitoring.

use noor_core::alert::{AlertEngine, AlertLevel};
use noor_core::config::Config;
use noor_core::connection::{ConnectionEvent, Device};
use noor_core::engine::NoorEngine;
use noor_core::packet::{Battery, Distance, Reading, SensorId};

fn reading(sensor: SensorId, cm: u16) -> Reading {
    Reading {
        sensor,
        distance: Distance::Cm(cm),
        battery: Battery::Percent(80),
    }
}

fn no_echo(sensor: SensorId) -> Reading {
    Reading {
        sensor,
        distance: Distance::NoEcho,
        battery: Battery::Percent(80),
    }
}

#[test]
fn parses_vest_12_byte_notification_from_protocol_doc() {
    let mut engine = AlertEngine::new(Config::default());

    // From docs/ble-protocol.md:
    // left 150 cm (Info), center 50 cm (Warning), right no echo (None)
    let bytes = [
        0x02, 0x96, 0x00, 0x46, // VestLeft, 150 cm, 70%
        0x03, 0x32, 0x00, 0x46, // VestCenter, 50 cm, 70%
        0x04, 0xFF, 0xFF, 0x46, // VestRight, no echo, 70%
    ];

    let readings = Reading::parse_many(&bytes).unwrap();
    let decision = engine.update(&readings);

    assert_eq!(decision.cane_alert, AlertLevel::Warning);
    let speech = decision.speech.expect("vest center should trigger warning speech");
    assert_eq!(speech.sensor, SensorId::VestCenter);
    assert_eq!(speech.level, AlertLevel::Warning);
    assert_eq!(speech.distance_cm, 50);
}

#[test]
fn single_ultrasonic_spike_does_not_trigger_alert() {
    let mut engine = AlertEngine::new(Config::default());

    // Stable clear path
    assert_eq!(engine.update(&[reading(SensorId::CaneFront, 250)]).cane_alert, AlertLevel::None);
    assert_eq!(engine.update(&[reading(SensorId::CaneFront, 250)]).cane_alert, AlertLevel::None);

    // One spike at 20 cm should be filtered out by median-of-3
    let spike = engine.update(&[reading(SensorId::CaneFront, 20)]);
    assert_eq!(spike.cane_alert, AlertLevel::None);
    assert_eq!(spike.speech, None);
}

#[test]
fn real_obstacle_confirmed_on_second_close_reading() {
    let mut engine = AlertEngine::new(Config::default());

    engine.update(&[reading(SensorId::CaneFront, 250)]);
    engine.update(&[reading(SensorId::CaneFront, 250)]);

    // First 30 cm reading: median is still 250
    assert_eq!(engine.update(&[reading(SensorId::CaneFront, 30)]).cane_alert, AlertLevel::None);

    // Second 30 cm reading: median becomes 30 -> Urgent
    let d = engine.update(&[reading(SensorId::CaneFront, 30)]);
    assert_eq!(d.cane_alert, AlertLevel::Urgent);
    let speech = d.speech.expect("urgent obstacle should speak");
    assert_eq!(speech.sensor, SensorId::CaneFront);
    assert_eq!(speech.level, AlertLevel::Urgent);
    assert_eq!(speech.distance_cm, 30);
}

#[test]
fn does_not_repeat_speech_while_obstacle_stays_at_same_level() {
    let mut engine = AlertEngine::new(Config::default());

    let first = engine.update(&[reading(SensorId::CaneFront, 80)]);
    assert!(first.speech.is_some());

    let second = engine.update(&[reading(SensorId::CaneFront, 75)]);
    assert_eq!(second.cane_alert, AlertLevel::Warning);
    assert_eq!(second.speech, None);

    let third = engine.update(&[reading(SensorId::CaneFront, 70)]);
    assert_eq!(third.cane_alert, AlertLevel::Warning);
    assert_eq!(third.speech, None);
}

#[test]
fn speaks_again_when_level_rises_from_warning_to_urgent() {
    let mut engine = AlertEngine::new(Config::default());

    let d1 = engine.update(&[reading(SensorId::CaneFront, 80)]);
    assert_eq!(d1.speech.unwrap().level, AlertLevel::Warning);

    // First urgent reading is still median 80 because window is 3: wait, with 2 items [80, 30]
    // median picks closer (30)! So it rises immediately.
    let d2 = engine.update(&[reading(SensorId::CaneFront, 30)]);
    assert_eq!(d2.cane_alert, AlertLevel::Urgent);
    assert_eq!(d2.speech.unwrap().level, AlertLevel::Urgent);
}

#[test]
fn info_level_vibrates_softly_without_speaking() {
    let mut engine = AlertEngine::new(Config::default());

    let d = engine.update(&[reading(SensorId::CaneFront, 150)]);
    assert_eq!(d.cane_alert, AlertLevel::Info);
    assert_eq!(d.speech, None);
}

#[test]
fn vest_takes_speech_priority_over_cane_at_same_level() {
    let mut engine = AlertEngine::new(Config::default());

    // Even though cane is closer (60 cm vs 90 cm), vest covers chest/head level.
    let d = engine.update(&[
        reading(SensorId::CaneFront, 60),
        reading(SensorId::VestCenter, 90),
    ]);

    assert_eq!(d.cane_alert, AlertLevel::Warning);
    assert_eq!(d.speech.unwrap().sensor, SensorId::VestCenter);
}

#[test]
fn higher_level_takes_priority_even_from_cane() {
    let mut engine = AlertEngine::new(Config::default());

    let d = engine.update(&[
        reading(SensorId::VestLeft, 80),  // Warning
        reading(SensorId::CaneFront, 30), // Urgent
    ]);

    assert_eq!(d.cane_alert, AlertLevel::Urgent);
    let speech = d.speech.unwrap();
    assert_eq!(speech.sensor, SensorId::CaneFront);
    assert_eq!(speech.level, AlertLevel::Urgent);
}

#[test]
fn closest_vest_sensor_wins_tie() {
    let mut engine = AlertEngine::new(Config::default());

    let d = engine.update(&[
        reading(SensorId::VestLeft, 90),
        reading(SensorId::VestRight, 65),
    ]);

    let speech = d.speech.unwrap();
    assert_eq!(speech.sensor, SensorId::VestRight);
    assert_eq!(speech.distance_cm, 65);
}

#[test]
fn cane_vibrates_for_vest_obstacle_when_cane_is_clear() {
    let mut engine = AlertEngine::new(Config::default());

    let d = engine.update(&[
        no_echo(SensorId::CaneFront),
        reading(SensorId::VestCenter, 40),
    ]);

    assert_eq!(d.cane_alert, AlertLevel::Urgent);
}

#[test]
fn forgetting_disconnected_sensor_stops_its_vibration() {
    let mut engine = AlertEngine::new(Config::default());

    let d1 = engine.update(&[
        no_echo(SensorId::CaneFront),
        reading(SensorId::VestCenter, 35),
    ]);
    assert_eq!(d1.cane_alert, AlertLevel::Urgent);

    engine.forget(SensorId::VestCenter);
    let d2 = engine.update(&[no_echo(SensorId::CaneFront)]);
    assert_eq!(d2.cane_alert, AlertLevel::None);
}

#[test]
fn reset_clears_all_sensor_history() {
    let mut engine = AlertEngine::new(Config::default());

    engine.update(&[reading(SensorId::CaneFront, 30)]);
    engine.reset();

    // After reset, the previous Urgent level is gone so a new Warning speaks again.
    let d = engine.update(&[reading(SensorId::CaneFront, 80)]);
    assert_eq!(d.cane_alert, AlertLevel::Warning);
    assert!(d.speech.is_some());
}

#[test]
fn full_noor_engine_handles_timeout_and_low_battery() {
    let mut noor = NoorEngine::new(Config::default());

    // Cane connects at t = 0 ms with low battery (15%) and obstacle at 40 cm
    let cane_pkt = Reading {
        sensor: SensorId::CaneFront,
        distance: Distance::Cm(40),
        battery: Battery::Percent(15),
    }
    .to_bytes();

    let out = noor.on_bytes(&cane_pkt, 0).unwrap();
    assert_eq!(out.decision.cane_alert, AlertLevel::Urgent);
    assert!(out.events.contains(&ConnectionEvent::Connected(Device::Cane)));
    assert!(out.events.contains(&ConnectionEvent::LowBattery {
        device: Device::Cane,
        percent: 15,
    }));

    // At t = 999 ms, still connected
    let tick_ok = noor.tick(999);
    assert!(tick_ok.events.is_empty());
    assert_eq!(tick_ok.cane_alert, AlertLevel::Urgent);

    // At t = 1000 ms, cane times out -> Disconnected and cane_alert resets to None
    let tick_lost = noor.tick(1000);
    assert_eq!(tick_lost.events, vec![ConnectionEvent::Disconnected(Device::Cane)]);
    assert_eq!(tick_lost.cane_alert, AlertLevel::None);
}
