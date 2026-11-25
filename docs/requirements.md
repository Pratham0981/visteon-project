# Instrument Cluster: Requirements

**Project name:** TBD (optional, a good name is encouraged)
**Team:** up to 3 members
**Target:** generic bench demo (sensor inputs simulated, e.g. with potentiometers)

---

## 1. Objective

Design and build a digital instrument cluster that shows vehicle data on a 5 inch display and talks to a phone app over Bluetooth LE.

## 2. Platform

Brief allows: Raspberry Pi, ESP32, STM32 kit, or an equivalent kit.

**Selected:** Waveshare `ESP32-S3-Touch-LCD-5` (`Rev 1.1`) — verified from actual board photos (`ESP32-S3-WROOM-1` `MCN16R8`).

| Item | Detail |
|------|--------|
| MCU | ESP32-S3 (`ESP32-S3-WROOM-1`, `MCN16R8`), dual-core LX7, 240 MHz |
| Wireless | WiFi + Bluetooth 5 (LE only, no classic Bluetooth) |
| Display | 5 inch RGB interface, 800×480 |
| Memory | 16MB Flash, 8MB PSRAM (per `MCN16R8` module marking on board) |
| Onboard | CAN (`120R` termination switch), RS485 (`120R` termination switch), I2C (`SDA`/`SCL` terminals, `3V3`/`5V` selector), isolated `DI0`/`DI1` & `DO0`/`DO1`, TF/SD card slot, USB-C, RTC backup coin-cell holder, battery header + charger + switch |
| External ADC (FR-2) | `7Semi ADS1115` 16-bit 4-Channel ADC Board with PGA (I2C via `SDA`/`SCL`) |

Touch is not used or required.

## 3. Minimum Functional Requirements

| ID | Requirement |
|----|-------------|
| FR-1 | Support a 5 inch display |
| FR-2 | Support 2 analog inputs: battery and fuel monitoring |
| FR-3 | Support Bluetooth LE |
| FR-4 | Connect to a phone app |
| FR-5 | Show turn-by-turn navigation from the phone, using a GATT profile |
| FR-6 | Show fuel level |

## 4. Additional Features

The brief asks the team to add features beyond the minimum, using their own creativity.

**Status:** to be defined by the team.

## 5. Required Project Documentation

1. Problem Statement
2. System Requirements
3. System Architecture, with block diagram
4. Hardware Design, including hardware selection rationale
5. Software Architecture
6. Test Plan
7. Results
8. Project Photo

## 6. Open Items

| # | Item | Status |
|---|------|--------|
| 1 | Hardware platform | Decided: Waveshare `ESP32-S3-Touch-LCD-5` `Rev 1.1` (`800×480`, `ESP32-S3-WROOM-1` `MCN16R8`: 16MB Flash, 8MB PSRAM; touch unused) |
| 1a | 2 analog inputs for battery and fuel monitoring (FR-2) | Decided: External `7Semi ADS1115` 16-bit 4-Channel I2C ADC connected to onboard `SDA`/`SCL` |
| 2 | Phone app OS (Android, iOS or both) | Decided: Android only |
| 3 | How the phone app gets turn-by-turn data (own navigation logic or a third-party maps source) | Not specified in the brief |
| 4 | Project name | TBD |
| 5 | Team members | TBD |
| 6 | Additional features | TBD |
| 7 | Any challenges with the expectations above, to be reported back as the brief requests | None recorded yet |
