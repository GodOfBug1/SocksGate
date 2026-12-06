# OpenVPN SOCKS5

An Android OpenVPN client that exposes the VPN tunnel as a local **SOCKS5 proxy** (RFC 1928), with optional **Aether WARP MASQUE** chaining (`CluvexStudio/Aether`) and an optional **Proxy Mode / VPN Mode** toggle.

Designed so you can keep **Proxy Mode** enabled without creating an Android `VpnService`—allowing another VPN app (such as v2rayNG, NekoBox, or Clash) to hold Android's single VPN slot and chain into this app's local SOCKS5 proxy.

---

## Features

- **OpenVPN Core (`schwabe/ics-openvpn` v0.7.69)**: Uses the official OpenVPN 2.6 native binaries (`libovpnexec.so` + `libopenvpn.so`) with management-socket IPC and Unix socketpair bridging so diverse `.ovpn` configs (TLS-auth/TLS-crypt, compression, custom ciphers, TCP/UDP, certificates) work reliably.
- **Local SOCKS5 Proxy (Proxy Mode)**: Exposes the OpenVPN tunnel via an in-process userspace IPv4/TCP/UDP-DNS stack (`UserspaceNetStack`) and RFC 1928 SOCKS5 server without acquiring Android's `VpnService`.
- **Optional VPN Mode**: Switch between **Proxy Mode (Chainable SOCKS5)** and **VPN Mode (Device-wide)** directly from the Home screen.
- **Aether Core Chaining (`CluvexStudio/Aether` v2.4.0)**: Optionally chain Cloudflare WARP (MASQUE over HTTP/2 or HTTP/3, `--mim`, `--gool`, `--wg`) on top of the OpenVPN tunnel (`OpenVPN → Aether → SOCKS5`). Default scan mode is `turbo` with MASQUE SNI `check-host.net`.
- **Aether Settings & WARP Keypair Generator**: Dedicated drawer page to generate ECDSA P-256 WARP MASQUE keys, register a WARP device identity, and configure Aether flags (`--scan`, `--noize`, `--masque-sni`, `--peer`, `--ech`, `--fragment`, `--api-address`, `--api-host`, etc.).
- **Profile Management**: Import `.ovpn` files, edit config parameters (name, host, port, protocol, cipher, or raw config), delete with confirmation prompt, prompt for username/password with an option to save credentials, and inspect live logs from the bottom menu item.
- **Connection Latency Check**: Probe connectivity through the active SOCKS5 proxy (default `https://cp.cloudflare.com`, customizable in Settings) and display round-trip latency in `ms`.

---

## Architecture

### Proxy Mode (Default — No `VpnService`)
```text
Other VPN App / Client ──▶ Socks5ProxyServer (127.0.0.1:1080)
                                 │
                    ┌────────────┴────────────┐
                    │ (Aether OFF)            │ (Aether ON)
                    ▼                         ▼
           UserspaceNetStack        Aether Core (WARP MASQUE)
                    │                         │
                    │               Internal SOCKS5 (127.0.0.1:ephemeral)
                    │                         │
                    └────────────┬────────────┘
                                 ▼
                       OpenVPN Client Tunnel
```

### VPN Mode (Device-wide)
```text
Device Apps ──▶ TunnelVpnService (VpnService + Tun2SocksBridge) ──▶ Local SOCKS5 Proxy ──▶ OpenVPN (→ Aether)
```

---

## Project Structure

- `app/src/main/kotlin/com/example/firstandroidapp/`
  - `MainActivity.kt` & `Navigation.kt` — App entry point, Material 3 `ModalNavigationDrawer` menu, and permission handling
  - `data/` — `AppModels.kt`, `OvpnParser.kt`, `ConfigRepository.kt`, `LogStore.kt`, `WarpKeyGenerator.kt`
  - `ui/` — `MainViewModel.kt`, `main/HomeScreen.kt`, `aether/AetherSettingsScreen.kt`, `logs/LogsScreen.kt`, `settings/SettingsScreen.kt`
  - `vpn/` — `OpenVpnSocksService.kt`, `IcsOpenVpnEngine.kt`, `UserspaceNetStack.kt`, `Socks5ProxyServer.kt`, `AetherProcessManager.kt`, `ConnectivityChecker.kt`, `TunnelVpnService.kt`, `Tun2SocksBridge.kt`
- `app/src/main/jniLibs/` — Bundled `libovpnexec.so`, `libopenvpn.so` (`schwabe/ics-openvpn` v0.7.69), and `libaether.so` (`CluvexStudio/Aether` v2.4.0) for `arm64-v8a` & `x86_64`

---

## Building & Running

### Prerequisites
- JDK 17+ (built and tested with Temurin JDK 21)
- Android SDK (compileSdk 37 / build-tools 36.0.0)
- Android device or emulator (`adb devices`)

### Build & Unit Tests
```powershell
.\gradlew.bat assembleDebug testDebugUnitTest
```

### Deploy to Device / Emulator
```powershell
cd app
android run
```

---

## Credits

- [CluvexStudio/Aether](https://github.com/CluvexStudio/Aether) — Rust userspace WARP core (MASQUE over HTTP/3 & HTTP/2)
- [schwabe/ics-openvpn](https://github.com/schwabe/ics-openvpn) — OpenVPN for Android
