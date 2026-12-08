//! Parsing of the NOOR BLE sensor packets.
//!
//! Wire format (4 bytes, see `docs/ble-protocol.md`):
//!
//! | byte | meaning                                        |
//! |------|------------------------------------------------|
//! | 0    | sensor id                                      |
//! | 1-2  | distance in cm, u16 little-endian (0xFFFF = no echo) |
//! | 3    | battery in percent 0..=100 (0xFF = unknown)    |

use std::fmt;

/// Size of one packet in bytes.
pub const PACKET_LEN: usize = 4;

/// Distance value sent by the firmware when the sensor got no echo.
pub const NO_ECHO: u16 = 0xFFFF;

/// Battery value sent by the firmware when the level is unknown.
pub const BATTERY_UNKNOWN: u8 = 0xFF;

/// Which sensor produced the reading.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SensorId {
    CaneFront,
    VestLeft,
    VestCenter,
    VestRight,
}

impl SensorId {
    pub fn from_u8(value: u8) -> Option<Self> {
        match value {
            0x01 => Some(Self::CaneFront),
            0x02 => Some(Self::VestLeft),
            0x03 => Some(Self::VestCenter),
            0x04 => Some(Self::VestRight),
            _ => None,
        }
    }

    pub fn as_u8(self) -> u8 {
        match self {
            Self::CaneFront => 0x01,
            Self::VestLeft => 0x02,
            Self::VestCenter => 0x03,
            Self::VestRight => 0x04,
        }
    }

    /// Vest sensors watch chest/head level, which the cane cannot see.
    pub fn is_vest(self) -> bool {
        !matches!(self, Self::CaneFront)
    }
}

/// A distance measurement.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Distance {
    /// Obstacle at this distance, in centimetres.
    Cm(u16),
    /// The sensor got no echo: nothing in range (or a bad measurement).
    NoEcho,
}

/// Battery level of the device that sent the packet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Battery {
    Percent(u8),
    Unknown,
}

/// One decoded sensor reading.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Reading {
    pub sensor: SensorId,
    pub distance: Distance,
    pub battery: Battery,
}

/// Why a packet could not be decoded.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PacketError {
    /// `parse` needs exactly 4 bytes.
    WrongLength { got: usize },
    /// `parse_many` needs a non-empty multiple of 4 bytes.
    BadMultiLength { got: usize },
    /// The first byte is not a known sensor id.
    UnknownSensor(u8),
    /// Battery must be 0..=100 or 0xFF.
    InvalidBattery(u8),
}

impl fmt::Display for PacketError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::WrongLength { got } => {
                write!(f, "packet must be {PACKET_LEN} bytes, got {got}")
            }
            Self::BadMultiLength { got } => {
                write!(f, "data must be a non-empty multiple of {PACKET_LEN} bytes, got {got}")
            }
            Self::UnknownSensor(id) => write!(f, "unknown sensor id 0x{id:02X}"),
            Self::InvalidBattery(b) => write!(f, "invalid battery value {b}"),
        }
    }
}

impl std::error::Error for PacketError {}

impl Reading {
    /// Decode exactly one 4-byte packet.
    pub fn parse(bytes: &[u8]) -> Result<Self, PacketError> {
        if bytes.len() != PACKET_LEN {
            return Err(PacketError::WrongLength { got: bytes.len() });
        }

        let sensor = SensorId::from_u8(bytes[0]).ok_or(PacketError::UnknownSensor(bytes[0]))?;

        let raw_distance = u16::from_le_bytes([bytes[1], bytes[2]]);
        let distance = if raw_distance == NO_ECHO {
            Distance::NoEcho
        } else {
            Distance::Cm(raw_distance)
        };

        let battery = match bytes[3] {
            BATTERY_UNKNOWN => Battery::Unknown,
            p @ 0..=100 => Battery::Percent(p),
            other => return Err(PacketError::InvalidBattery(other)),
        };

        Ok(Self { sensor, distance, battery })
    }

    /// Decode a notification that holds several packets back to back
    /// (the vest sends its 3 sensors in one 12-byte notification).
    pub fn parse_many(bytes: &[u8]) -> Result<Vec<Self>, PacketError> {
        if bytes.is_empty() || bytes.len() % PACKET_LEN != 0 {
            return Err(PacketError::BadMultiLength { got: bytes.len() });
        }
        bytes.chunks_exact(PACKET_LEN).map(Self::parse).collect()
    }

    /// Encode back to bytes. Used by tests and by a PC simulator.
    pub fn to_bytes(&self) -> [u8; PACKET_LEN] {
        let raw_distance = match self.distance {
            Distance::Cm(cm) => cm,
            Distance::NoEcho => NO_ECHO,
        };
        let battery = match self.battery {
            Battery::Percent(p) => p,
            Battery::Unknown => BATTERY_UNKNOWN,
        };
        let d = raw_distance.to_le_bytes();
        [self.sensor.as_u8(), d[0], d[1], battery]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_a_cane_packet() {
        // sensor 0x01, 100 cm = 0x0064, battery 80 %
        let r = Reading::parse(&[0x01, 0x64, 0x00, 80]).unwrap();
        assert_eq!(r.sensor, SensorId::CaneFront);
        assert_eq!(r.distance, Distance::Cm(100));
        assert_eq!(r.battery, Battery::Percent(80));
    }

    #[test]
    fn distance_is_little_endian() {
        // 300 cm = 0x012C -> bytes 0x2C, 0x01
        let r = Reading::parse(&[0x03, 0x2C, 0x01, 100]).unwrap();
        assert_eq!(r.distance, Distance::Cm(300));
    }

    #[test]
    fn no_echo_and_unknown_battery() {
        let r = Reading::parse(&[0x03, 0xFF, 0xFF, 0xFF]).unwrap();
        assert_eq!(r.sensor, SensorId::VestCenter);
        assert_eq!(r.distance, Distance::NoEcho);
        assert_eq!(r.battery, Battery::Unknown);
    }

    #[test]
    fn zero_distance_is_a_real_reading() {
        let r = Reading::parse(&[0x01, 0x00, 0x00, 50]).unwrap();
        assert_eq!(r.distance, Distance::Cm(0));
    }

    #[test]
    fn rejects_wrong_length() {
        assert_eq!(Reading::parse(&[0x01, 0x64, 0x00]), Err(PacketError::WrongLength { got: 3 }));
        assert_eq!(
            Reading::parse(&[0x01, 0x64, 0x00, 80, 0]),
            Err(PacketError::WrongLength { got: 5 })
        );
        assert_eq!(Reading::parse(&[]), Err(PacketError::WrongLength { got: 0 }));
    }

    #[test]
    fn rejects_unknown_sensor() {
        assert_eq!(
            Reading::parse(&[0x99, 0x64, 0x00, 80]),
            Err(PacketError::UnknownSensor(0x99))
        );
    }

    #[test]
    fn rejects_invalid_battery() {
        assert_eq!(
            Reading::parse(&[0x01, 0x64, 0x00, 101]),
            Err(PacketError::InvalidBattery(101))
        );
        // 100 % is valid
        assert!(Reading::parse(&[0x01, 0x64, 0x00, 100]).is_ok());
    }

    #[test]
    fn parses_three_vest_sensors_in_one_notification() {
        let data = [
            0x02, 0x96, 0x00, 70, // left, 150 cm
            0x03, 0x32, 0x00, 70, // center, 50 cm
            0x04, 0xFF, 0xFF, 70, // right, no echo
        ];
        let readings = Reading::parse_many(&data).unwrap();
        assert_eq!(readings.len(), 3);
        assert_eq!(readings[0].sensor, SensorId::VestLeft);
        assert_eq!(readings[0].distance, Distance::Cm(150));
        assert_eq!(readings[1].distance, Distance::Cm(50));
        assert_eq!(readings[2].distance, Distance::NoEcho);
    }

    #[test]
    fn parse_many_rejects_bad_lengths() {
        assert_eq!(Reading::parse_many(&[]), Err(PacketError::BadMultiLength { got: 0 }));
        assert_eq!(
            Reading::parse_many(&[0x01, 0x64, 0x00, 80, 0x02, 0x64]),
            Err(PacketError::BadMultiLength { got: 6 })
        );
    }

    #[test]
    fn parse_many_fails_if_one_packet_is_bad() {
        let data = [0x01, 0x64, 0x00, 80, 0x99, 0x64, 0x00, 80];
        assert_eq!(Reading::parse_many(&data), Err(PacketError::UnknownSensor(0x99)));
    }

    #[test]
    fn encode_then_parse_gives_the_same_reading() {
        let original = Reading {
            sensor: SensorId::VestRight,
            distance: Distance::Cm(1234),
            battery: Battery::Percent(42),
        };
        assert_eq!(Reading::parse(&original.to_bytes()), Ok(original));

        let no_echo = Reading {
            sensor: SensorId::CaneFront,
            distance: Distance::NoEcho,
            battery: Battery::Unknown,
        };
        assert_eq!(Reading::parse(&no_echo.to_bytes()), Ok(no_echo));
    }

    #[test]
    fn only_the_cane_is_not_a_vest_sensor() {
        assert!(!SensorId::CaneFront.is_vest());
        assert!(SensorId::VestLeft.is_vest());
        assert!(SensorId::VestCenter.is_vest());
        assert!(SensorId::VestRight.is_vest());
    }

    #[test]
    fn sensor_id_roundtrip() {
        for id in [SensorId::CaneFront, SensorId::VestLeft, SensorId::VestCenter, SensorId::VestRight] {
            assert_eq!(SensorId::from_u8(id.as_u8()), Some(id));
        }
    }
}
