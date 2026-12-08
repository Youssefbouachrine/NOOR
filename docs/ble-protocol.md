# NOOR BLE Protocol (v1)

This file is the contract between the **firmware**, the **Rust core** and the **Android app**.
If you change something here, tell the whole team and update `core/src/packet.rs` and the firmware.

## 1. Devices

The phone connects to two BLE peripherals (ESP32), each advertising its own name:

| Device | BLE name | Role |
|---|---|---|
| Cane | `NOOR-CANE` | 1 ultrasonic sensor, vibration motor, backup buzzer |
| Vest | `NOOR-VEST` | 3 ultrasonic sensors (left, center, right) |
| Phone simulator | `NOOR-SIM` | Optional 2nd phone replacing cane + vest during testing |

The phone is the BLE **central**. The ESP32s (or `NOOR-SIM`) are **peripherals** that send data (notify). The Android app should scan for the **NOOR service UUID** (or accept `NOOR-CANE`, `NOOR-VEST`, and `NOOR-SIM`) so switching between a phone simulator and real ESP32 hardware requires zero app changes.

## 2. GATT service

All three UUIDs are custom (the first 4 bytes spell "NOOR" in ASCII).

| Item | UUID | Properties |
|---|---|---|
| NOOR service | `4e4f4f52-0000-4a1e-9b7a-0a1b2c3d4e00` | |
| Sensor characteristic | `4e4f4f52-0001-4a1e-9b7a-0a1b2c3d4e00` | **Notify** (both devices) |
| Alert characteristic | `4e4f4f52-0002-4a1e-9b7a-0a1b2c3d4e00` | **Write without response** (cane only) |

## 3. Sensor packet (device -> phone)

One packet is **4 bytes**:

| Byte | Field | Type | Notes |
|---|---|---|---|
| 0 | `sensor_id` | u8 | see table below |
| 1-2 | `distance_cm` | u16 **little-endian** | `0xFFFF` = no echo |
| 3 | `battery` | u8 | 0 to 100 (%), `0xFF` = unknown |

### Sensor ids

| Id | Sensor | Where |
|---|---|---|
| `0x01` | `CaneFront` | cane |
| `0x02` | `VestLeft` | vest, chest/head level |
| `0x03` | `VestCenter` | vest, chest/head level |
| `0x04` | `VestRight` | vest, chest/head level |

### Special values

- **No echo:** the ultrasonic sensor timed out (nothing in range, or a soft surface). The firmware **must** send `0xFF 0xFF`, never `0`. A distance of `0` means an obstacle touching the sensor.
- **Unknown battery:** send `0xFF` if the device cannot measure its battery yet.

### Examples

| Bytes (hex) | Meaning |
|---|---|
| `01 64 00 50` | cane, 100 cm, battery 80 % |
| `03 2C 01 64` | vest center, 300 cm (`0x012C`), battery 100 % |
| `04 FF FF FF` | vest right, no echo, battery unknown |

### Several packets in one notification

The vest sends its 3 sensors **in one notification of 12 bytes** (3 packets back to back):

```
02 96 00 46   03 32 00 46   04 FF FF 46
 left 150cm    center 50cm   right no echo
```

The cane sends 1 packet (4 bytes). The vest sends 3 packets (12 bytes). A phone simulator (`NOOR-SIM`) can send 4 bytes, 12 bytes, or all 4 sensors in 16 bytes. The Rust function `Reading::parse_many` accepts any non-empty multiple of 4 bytes.

### Timing

- Each device sends a notification **every 100 ms** (10 Hz).
- If the phone receives nothing from a device for **1 second**, it treats the device as disconnected and speaks a warning ("Cane disconnected").

## 4. Alert command (phone -> cane)

The phone writes **1 byte** to the Alert characteristic. The cane firmware owns the vibration pattern, so the phone does not need to send a command every few milliseconds.

| Value | Level | Distance (reference) | Cane behavior |
|---|---|---|---|
| `0` | none | 200 cm or more | vibration off |
| `1` | info | under 200 cm | soft, slow pulse |
| `2` | warning | under 100 cm | medium pulse |
| `3` | urgent | under 50 cm | strong, fast pulse |

The distances are only a reference: the real thresholds live in the Rust core (`config.rs`) and will be tuned after tests with real sensors.

### Backup mode (phone lost)

If the cane gets **no alert command for 1 second**, it stops trusting the phone. It then uses its **own** sensor and the same thresholds to drive the vibration motor and the buzzer. This keeps the cane useful when the app crashes or Bluetooth drops.

## 5. Firmware example (Arduino C++)

Building a packet on the ESP32:

```cpp
// distance_cm: 0xFFFF if no echo. battery: 0..100 or 0xFF.
void writePacket(uint8_t* out, uint8_t sensorId, uint16_t distanceCm, uint8_t battery) {
  out[0] = sensorId;
  out[1] = distanceCm & 0xFF;         // low byte first (little-endian)
  out[2] = (distanceCm >> 8) & 0xFF;  // high byte
  out[3] = battery;
}

// Vest: 3 packets in one 12-byte notification
uint8_t buf[12];
writePacket(buf + 0, 0x02, leftCm,   battery);
writePacket(buf + 4, 0x03, centerCm, battery);
writePacket(buf + 8, 0x04, rightCm,  battery);
sensorCharacteristic->setValue(buf, 12);
sensorCharacteristic->notify();
```

## 6. Testing without the app

Before writing any Android code, check the ESP32 with the free **nRF Connect** app:
1. Scan, connect to `NOOR-CANE`.
2. Open the NOOR service, enable notifications on the Sensor characteristic.
3. You should see 4-byte values like `01 64 00 50` updating 10 times per second.
4. Write `03` to the Alert characteristic: the vibration motor should run strongly.

## 7. Versioning

This is **v1**. If the packet format changes, increase the version here and keep a short changelog below.

| Version | Change |
|---|---|
| v1 | first version |
