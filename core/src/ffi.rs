//! FFI packing and Android JNI bindings for [`NoorEngine`].
//!
//! Instead of JSON or heavy serialization dependencies, updates are packed into
//! a flat `i32` array (`IntArray` in Kotlin):
//!
//! ```text
//! [0]  status          (0 = ok, -1 = packet/handle error)
//! [1]  cane_alert      (0..=3)
//! [2]  has_speech      (0 or 1)
//! [3]  speech_sensor   (0 = none, 1 = CaneFront, 2 = VestLeft, 3 = VestCenter, 4 = VestRight)
//! [4]  speech_level    (0..=3)
//! [5]  speech_dist_cm  (0..=65535)
//! [6]  cane_connected  (0 or 1)
//! [7]  vest_connected  (0 or 1)
//! [8]  cane_battery    (-1 = unknown, 0..=100)
//! [9]  vest_battery    (-1 = unknown, 0..=100)
//! [10] event_count     (N)
//!      followed by N * 3 ints: (event_type, device, percent)
//!      event_type: 1 = Connected, 2 = Disconnected, 3 = LowBattery
//!      device:     1 = Cane, 2 = Vest
//! ```

use crate::alert::{AlertLevel, Speech};
use crate::connection::{ConnectionEvent, Device};
use crate::engine::{NoorEngine, TickOutput, UpdateOutput};

pub const STATUS_OK: i32 = 0;
pub const STATUS_ERR: i32 = -1;

pub const EVENT_CONNECTED: i32 = 1;
pub const EVENT_DISCONNECTED: i32 = 2;
pub const EVENT_LOW_BATTERY: i32 = 3;

pub const DEVICE_CANE: i32 = 1;
pub const DEVICE_VEST: i32 = 2;

const HEADER_LEN: usize = 11;

fn device_code(device: Device) -> i32 {
    match device {
        Device::Cane => DEVICE_CANE,
        Device::Vest => DEVICE_VEST,
    }
}

fn battery_code(battery: Option<u8>) -> i32 {
    battery.map(i32::from).unwrap_or(-1)
}

fn pack_state(
    engine: &NoorEngine,
    cane_alert: AlertLevel,
    speech: Option<Speech>,
    events: &[ConnectionEvent],
) -> Vec<i32> {
    let mut out = Vec::with_capacity(HEADER_LEN + events.len() * 3);
    out.push(STATUS_OK);
    out.push(i32::from(cane_alert.as_u8()));

    match speech {
        Some(s) => {
            out.push(1);
            out.push(i32::from(s.sensor.as_u8()));
            out.push(i32::from(s.level.as_u8()));
            out.push(i32::from(s.distance_cm));
        }
        None => {
            out.push(0);
            out.push(0);
            out.push(0);
            out.push(0);
        }
    }

    out.push(i32::from(engine.is_connected(Device::Cane)));
    out.push(i32::from(engine.is_connected(Device::Vest)));
    out.push(battery_code(engine.battery_percent(Device::Cane)));
    out.push(battery_code(engine.battery_percent(Device::Vest)));
    out.push(events.len() as i32);

    for &event in events {
        match event {
            ConnectionEvent::Connected(d) => {
                out.push(EVENT_CONNECTED);
                out.push(device_code(d));
                out.push(0);
            }
            ConnectionEvent::Disconnected(d) => {
                out.push(EVENT_DISCONNECTED);
                out.push(device_code(d));
                out.push(0);
            }
            ConnectionEvent::LowBattery { device, percent } => {
                out.push(EVENT_LOW_BATTERY);
                out.push(device_code(device));
                out.push(i32::from(percent));
            }
        }
    }

    out
}

/// Pack an [`UpdateOutput`] into the FFI integer array.
pub fn pack_update(engine: &NoorEngine, out: &UpdateOutput) -> Vec<i32> {
    pack_state(engine, out.decision.cane_alert, out.decision.speech, &out.events)
}

/// Pack a [`TickOutput`] into the FFI integer array.
pub fn pack_tick(engine: &NoorEngine, tick: &TickOutput) -> Vec<i32> {
    pack_state(engine, tick.cane_alert, None, &tick.events)
}

/// Pack an error response (`status = -1`).
pub fn pack_error() -> Vec<i32> {
    let mut out = vec![0; HEADER_LEN];
    out[0] = STATUS_ERR;
    out[8] = -1;
    out[9] = -1;
    out
}

#[cfg(target_os = "android")]
mod android_jni {
    use std::sync::Mutex;

    use jni::objects::{JByteArray, JClass, JIntArray};
    use jni::sys::{jint, jlong, jsize};
    use jni::JNIEnv;

    use super::{pack_error, pack_tick, pack_update};
    use crate::config::Config;
    use crate::engine::NoorEngine;

    fn to_jint_array<'local>(env: &mut JNIEnv<'local>, values: &[i32]) -> JIntArray<'local> {
        let arr = env
            .new_int_array(values.len() as jsize)
            .expect("allocate jintArray");
        let jvalues: Vec<jint> = values.iter().copied().collect();
        env.set_int_array_region(&arr, 0, &jvalues)
            .expect("populate jintArray");
        arr
    }

    #[no_mangle]
    pub extern "system" fn Java_com_noor_app_RustBridge_nativeCreate(
        _env: JNIEnv,
        _class: JClass,
    ) -> jlong {
        let engine = Mutex::new(NoorEngine::new(Config::default()));
        Box::into_raw(Box::new(engine)) as jlong
    }

    #[no_mangle]
    pub extern "system" fn Java_com_noor_app_RustBridge_nativeDestroy(
        _env: JNIEnv,
        _class: JClass,
        handle: jlong,
    ) {
        if handle != 0 {
            // SAFETY: `handle` was allocated by `Box::into_raw` in `nativeCreate`.
            unsafe {
                drop(Box::from_raw(handle as *mut Mutex<NoorEngine>));
            }
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_noor_app_RustBridge_nativeReset(
        _env: JNIEnv,
        _class: JClass,
        handle: jlong,
    ) {
        if handle == 0 {
            return;
        }
        // SAFETY: `handle` is a live `Mutex<NoorEngine>` until `nativeDestroy`.
        let mutex = unsafe { &*(handle as *const Mutex<NoorEngine>) };
        if let Ok(mut engine) = mutex.lock() {
            engine.reset();
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_noor_app_RustBridge_nativeOnBytes<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        handle: jlong,
        bytes: JByteArray<'local>,
        now_ms: jlong,
    ) -> JIntArray<'local> {
        if handle == 0 {
            return to_jint_array(&mut env, &pack_error());
        }
        let Ok(raw_bytes) = env.convert_byte_array(&bytes) else {
            return to_jint_array(&mut env, &pack_error());
        };
        // SAFETY: `handle` is a live `Mutex<NoorEngine>` until `nativeDestroy`.
        let mutex = unsafe { &*(handle as *const Mutex<NoorEngine>) };
        let Ok(mut engine) = mutex.lock() else {
            return to_jint_array(&mut env, &pack_error());
        };

        let packed = match engine.on_bytes(&raw_bytes, now_ms.max(0) as u64) {
            Ok(out) => pack_update(&engine, &out),
            Err(_) => pack_error(),
        };
        to_jint_array(&mut env, &packed)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_noor_app_RustBridge_nativeTick<'local>(
        mut env: JNIEnv<'local>,
        _class: JClass<'local>,
        handle: jlong,
        now_ms: jlong,
    ) -> JIntArray<'local> {
        if handle == 0 {
            return to_jint_array(&mut env, &pack_error());
        }
        // SAFETY: `handle` is a live `Mutex<NoorEngine>` until `nativeDestroy`.
        let mutex = unsafe { &*(handle as *const Mutex<NoorEngine>) };
        let Ok(mut engine) = mutex.lock() else {
            return to_jint_array(&mut env, &pack_error());
        };

        let tick = engine.tick(now_ms.max(0) as u64);
        let packed = pack_tick(&engine, &tick);
        to_jint_array(&mut env, &packed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;
    use crate::packet::{Battery, Distance, Reading, SensorId};

    #[test]
    fn packs_update_with_speech_and_events() {
        let mut engine = NoorEngine::new(Config::default());
        let pkt = Reading {
            sensor: SensorId::VestCenter,
            distance: Distance::Cm(40),
            battery: Battery::Percent(18),
        }
        .to_bytes();

        let out = engine.on_bytes(&pkt, 100).unwrap();
        let packed = pack_update(&engine, &out);

        assert_eq!(packed[0], STATUS_OK);
        assert_eq!(packed[1], 3); // Urgent
        assert_eq!(packed[2], 1); // has_speech
        assert_eq!(packed[3], 3); // VestCenter
        assert_eq!(packed[4], 3); // Urgent
        assert_eq!(packed[5], 40);
        assert_eq!(packed[6], 0); // cane not connected
        assert_eq!(packed[7], 1); // vest connected
        assert_eq!(packed[8], -1); // cane battery unknown
        assert_eq!(packed[9], 18); // vest battery 18%
        assert_eq!(packed[10], 2); // Connected + LowBattery
        assert_eq!(&packed[11..], &[EVENT_CONNECTED, DEVICE_VEST, 0, EVENT_LOW_BATTERY, DEVICE_VEST, 18]);
    }

    #[test]
    fn packs_tick_disconnect_event() {
        let mut engine = NoorEngine::new(Config::default());
        let pkt = Reading {
            sensor: SensorId::CaneFront,
            distance: Distance::Cm(30),
            battery: Battery::Percent(80),
        }
        .to_bytes();

        engine.on_bytes(&pkt, 0).unwrap();
        let tick = engine.tick(1000);
        let packed = pack_tick(&engine, &tick);

        assert_eq!(packed[0], STATUS_OK);
        assert_eq!(packed[1], 0); // alert cleared on timeout
        assert_eq!(packed[6], 0); // cane disconnected
        assert_eq!(packed[10], 1);
        assert_eq!(&packed[11..], &[EVENT_DISCONNECTED, DEVICE_CANE, 0]);
    }

    #[test]
    fn pack_error_sets_err_status() {
        let packed = pack_error();
        assert_eq!(packed[0], STATUS_ERR);
        assert_eq!(packed.len(), HEADER_LEN);
    }
}
