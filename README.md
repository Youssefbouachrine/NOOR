# NOOR

Assistive system for blind people: a smart cane and a vest with
ultrasonic sensors send distances over Bluetooth LE to a phone app
(Rust core + Android shell) that gives voice and vibration warnings.

NOOR assists the white cane; it does not replace it.

## Structure
- `firmware/` ESP32 code (cane and vest)
- `core/` Rust logic (packets, filtering, alerts)
- `android/` Android app (BLE, voice, UI)
- `docs/` architecture, protocol, tests

## Run the Rust tests
```
cd core
cargo test
```

## Team
- (names and roles)
