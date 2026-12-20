# Meshify

> Offline-first P2P messaging for Android - no servers, no internet, no compromises.

<p align="center">
  <img src="https://img.shields.io/badge/Kotlin-2.5.0-7F52FF.svg?logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/badge/Min%20SDK-26%20(Android%208.0)-brightgreen.svg" alt="Min SDK">
  <img src="https://img.shields.io/badge/Target%20SDK-37%20(Android%2017)-blue.svg" alt="Target SDK">
  <img src="https://img.shields.io/github/repo-size/Yussefgafer/Meshify?color=orange" alt="Repo Size">
  <img src="https://img.shields.io/badge/Version-1.1.5-purple.svg" alt="Version">
  <img src="https://img.shields.io/badge/Status-Active-brightgreen.svg" alt="Status">
</p>

<p align="center">
  <strong>Decentralized • Offline-Ready • Lightweight • Open Source</strong>
</p>

---

## 🤖 Full Slop Code

> This codebase was written and implemented using LLM.

---

<p align="center">
  <strong>Built for offline-first, decentralized communication.</strong>
</p>

## Overview

Meshify is a decentralized peer-to-peer messaging application that enables real-time communication between Android devices on the same local network - without requiring internet connectivity or central servers.

Built with Clean Architecture, Jetpack Compose, and Material 3, Meshify delivers a modern, performant, and privacy -respecting messaging experience.

### Core Philosophy

- Zero Infrastructure: No servers, no cloud, no accounts. Just direct device-to-device communication.
- Offline-First: Works entirely on local networks (WiFi / LAN). Internet is optional.
- Privacy: No telemetry, no analytics, no data collection.

**working on encryption rn**

Text messages are end-to-end encrypted (Tink hybrid encryption). Public keys are exchanged in the handshake over both LAN and BLE; a send that cannot be encrypted (no local cipher or no peer key) fails and keeps the draft instead of silently downgrading to plaintext.

Stored messages are encrypted at rest in a SQLCipher database whose passphrase is wrapped by an Android Keystore key. Media and file attachments remain unencrypted in this build.

---

## Key Features

### Rich Messaging

- 1-on-1 messaging with threaded replies
- File attachments - images, videos, documents
- Message reactions, delete, and forward
- Message status tracking - Queued, Sending, Sent, Delivered, Read, Failed
- Offline storage with Room database and pagination

### Peer Discovery & Transport

- mDNS/NSD automatic peer discovery on local networks
- BLE transport (Beta) (optional) - proximity-based messaging via Bluetooth Low Energy
- Real-time presence - instant online/offline status indicators
- TCP-based transport with connection pooling and keep-alive monitoring
- UUID-based peer identification (no phone numbers, no accounts)

### Modern UI/UX

- Material 3 Expressive (trying) design system with dynamic colors
- Light / Dark / System theme support + custom seed color picker
- Full Arabic & English localization with RTL layout support

---

### Usage

1. Connect two or more Android devices to the same WiFi network
2. Launch Meshify on each device
3. Grant required permissions on first launch
4. Peers appear automatically via mDNS discovery
5. Tap a peer to start messaging

> Note: Meshify operates on local networks only. No internet connection required - At least for now.
