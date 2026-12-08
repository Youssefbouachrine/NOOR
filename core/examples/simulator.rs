//! Interactive PC simulator for the NOOR Rust core.
//!
//! Run from `core/` with:
//!     cargo run --example simulator
//!
//! Lets you test filtering, hysteresis, vest priority, 1-second timeouts,
//! and low-battery warnings in the terminal without hardware or a phone.

use std::io::{self, Write};

use noor_core::alert::AlertLevel;
use noor_core::config::Config;
use noor_core::connection::{ConnectionEvent, Device};
use noor_core::engine::{NoorEngine, TickOutput, UpdateOutput};
use noor_core::packet::{Battery, Distance, Reading, SensorId};

fn main() {
    let mut engine = NoorEngine::new(Config::default());
    let mut now_ms: u64 = 0;
    let mut cane_bat: u8 = 80;
    let mut vest_bat: u8 = 80;

    print_help();

    let stdin = io::stdin();
    loop {
        print!("\n[t={}ms] > ", now_ms);
        io::stdout().flush().ok();

        let mut line = String::new();
        if stdin.read_line(&mut line).unwrap_or(0) == 0 {
            break;
        }
        let parts: Vec<&str> = line.split_whitespace().collect();
        if parts.is_empty() {
            continue;
        }

        match parts[0].to_ascii_lowercase().as_str() {
            "q" | "quit" | "exit" => break,
            "h" | "help" => print_help(),
            "reset" => {
                engine.reset();
                now_ms = 0;
                println!("Engine reset.");
            }
            "wait" | "tick" => {
                let ms: u64 = parts.get(1).and_then(|s| s.parse().ok()).unwrap_or(100);
                now_ms = now_ms.saturating_add(ms);
                print_tick(engine.tick(now_ms));
            }
            "bat" => {
                if parts.len() < 3 {
                    println!("Usage: bat <cane|vest> <0..100>");
                    continue;
                }
                let Ok(pct) = parts[2].parse::<u8>() else {
                    println!("Battery must be 0..=100");
                    continue;
                };
                if pct > 100 {
                    println!("Battery must be 0..=100");
                    continue;
                }
                match parts[1].to_ascii_lowercase().as_str() {
                    "cane" => cane_bat = pct,
                    "vest" => vest_bat = pct,
                    _ => println!("Unknown device '{}', use cane or vest", parts[1]),
                }
                println!("Battery set: cane={cane_bat}%, vest={vest_bat}%");
            }
            "cane" => {
                let Some(dist) = parts.get(1).and_then(|s| parse_distance(s)) else {
                    println!("Usage: cane <cm|none>");
                    continue;
                };
                let pkt = Reading {
                    sensor: SensorId::CaneFront,
                    distance: dist,
                    battery: Battery::Percent(cane_bat),
                }
                .to_bytes();
                now_ms = now_ms.saturating_add(100);
                println!("TX bytes (NOOR-CANE): {:02X?}", pkt);
                match engine.on_bytes(&pkt, now_ms) {
                    Ok(out) => print_update(out),
                    Err(e) => println!("Error: {e}"),
                }
                print_tick(engine.tick(now_ms));
            }
            "vest" => {
                if parts.len() < 4 {
                    println!("Usage: vest <left_cm|none> <center_cm|none> <right_cm|none>");
                    continue;
                }
                let (Some(l), Some(c), Some(r)) = (
                    parse_distance(parts[1]),
                    parse_distance(parts[2]),
                    parse_distance(parts[3]),
                ) else {
                    println!("Invalid distance. Use a number in cm or 'none'.");
                    continue;
                };
                let mut buf = Vec::with_capacity(12);
                for (sensor, distance) in [
                    (SensorId::VestLeft, l),
                    (SensorId::VestCenter, c),
                    (SensorId::VestRight, r),
                ] {
                    buf.extend_from_slice(
                        &Reading {
                            sensor,
                            distance,
                            battery: Battery::Percent(vest_bat),
                        }
                        .to_bytes(),
                    );
                }
                now_ms = now_ms.saturating_add(100);
                println!("TX bytes (NOOR-VEST): {:02X?}", buf);
                match engine.on_bytes(&buf, now_ms) {
                    Ok(out) => print_update(out),
                    Err(e) => println!("Error: {e}"),
                }
                print_tick(engine.tick(now_ms));
            }
            "hex" => {
                let bytes: Result<Vec<u8>, _> =
                    parts[1..].iter().map(|h| u8::from_str_radix(h, 16)).collect();
                match bytes {
                    Ok(buf) => {
                        now_ms = now_ms.saturating_add(100);
                        match engine.on_bytes(&buf, now_ms) {
                            Ok(out) => print_update(out),
                            Err(e) => println!("Packet error: {e}"),
                        }
                        print_tick(engine.tick(now_ms));
                    }
                    Err(_) => println!("Usage: hex 01 64 00 50"),
                }
            }
            other => println!("Unknown command '{other}'. Type 'help' for commands."),
        }
    }
}

fn parse_distance(s: &str) -> Option<Distance> {
    if s.eq_ignore_ascii_case("none") || s.eq_ignore_ascii_case("no") {
        Some(Distance::NoEcho)
    } else {
        s.parse::<u16>().ok().map(Distance::Cm)
    }
}

fn print_update(out: UpdateOutput) {
    print_events(&out.events);
    let level_num = out.decision.cane_alert.as_u8();
    let label = match out.decision.cane_alert {
        AlertLevel::None => "off",
        AlertLevel::Info => "soft pulse",
        AlertLevel::Warning => "medium pulse",
        AlertLevel::Urgent => "STRONG FAST pulse",
    };
    println!("  -> Cane vibration: {level_num} ({label})");
    if let Some(speech) = out.decision.speech {
        println!(
            "  -> SPEAK: {:?} ({:?}) at {} cm",
            speech.sensor, speech.level, speech.distance_cm
        );
    }
}

fn print_tick(tick: TickOutput) {
    if !tick.events.is_empty() {
        print_events(&tick.events);
        println!("  -> Cane vibration after timeout: {}", tick.cane_alert.as_u8());
    }
}

fn print_events(events: &[ConnectionEvent]) {
    for ev in events {
        match ev {
            ConnectionEvent::Connected(d) => println!("  [EVENT] {} connected", device_name(*d)),
            ConnectionEvent::Disconnected(d) => {
                println!("  [EVENT] {} DISCONNECTED (timeout)", device_name(*d))
            }
            ConnectionEvent::LowBattery { device, percent } => {
                println!("  [EVENT] {} low battery: {}%", device_name(*device), percent)
            }
        }
    }
}

fn device_name(d: Device) -> &'static str {
    match d {
        Device::Cane => "Cane",
        Device::Vest => "Vest",
    }
}

fn print_help() {
    println!("NOOR Core PC Simulator");
    println!("Commands:");
    println!("  cane <cm|none>               Send cane packet (+100ms)");
    println!("  vest <L> <C> <R>             Send 3 vest sensors in cm or 'none' (+100ms)");
    println!("  hex <b0> <b1> ...            Send raw hex bytes (+100ms)");
    println!("  bat <cane|vest> <0..100>     Set simulated battery %");
    println!("  wait <ms>                    Advance clock without packets (test 1000ms timeout)");
    println!("  reset | help | quit");
}
