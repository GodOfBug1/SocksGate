# SocksGate

**SocksGate** is an Android OpenVPN client that exposes your VPN tunnel through a local **SOCKS5 proxy** (RFC 1928), with optional **Aether WARP MASQUE** chaining (`CluvexStudio/Aether`) and an optional **Proxy Mode / VPN Mode** toggle.

Designed so you can keep **Proxy Mode** enabled without creating an Android `VpnService`—allowing another VPN or proxy app (such as v2rayNG, NekoBox, or Clash) to hold Android's single VPN slot and chain into SocksGate's local SOCKS5 proxy.

Repository: [https://github.com/GodOfBug1/SocksGate](https://github.com/GodOfBug1/SocksGate)

---

## Features

- **OpenVPN Core (`schwabe/ics-openvpn` v0.7.69)**: Uses native OpenVPN 2.7 binaries (`libovpnexec.so` + `libopenvpn.so`) with management-socket IPC and Unix socketpair bridging so diverse `.ovpn` configs (TLS-auth/TLS-crypt, custom ciphers, TCP/UDP, inline certificates) connect reliably.
- **Local SOCKS5 Proxy (Proxy Mode)**: Exposes the OpenVPN tunnel via a native `gVisor netstack` userspace TCP/UDP/DNS stack (`libnetstack.so`) with full RFC 1928 TCP `CONNECT` and UDP `UDP ASSOCIATE` support—allowing Aether HTTP/3 (QUIC) and UDP traffic over OpenVPN without acquiring Android's `VpnService`.
- **Optional VPN Mode**: Toggle between **Proxy Mode (Chainable SOCKS5)** and **VPN Mode (Device-wide)** in **Settings**.
- **Flexible Connection Modes**: Choose **OpenVPN only**, **Use Aether over OpenVPN** (`OpenVPN → Aether → SOCKS5`), or **Use Aether alone** (`Aether → SOCKS5` without OpenVPN) using `CluvexStudio/Aether` v2.5.0 (`masque`, `mim`, `gool`, `gool-classic`, `wg`) with Gool NAT64 outbound country selection (`NL`, `GB`, `FI`, `US` via `--nat64`), `--handshake-via`, `--opener`, `--exit-loc`, and built-in **Psiphon** (`--psiphon`, `--psiphon-reverse`, `--psiphon-only`). Default scan mode is `turbo` with MASQUE SNI `www.cloudflare.com`.
- **Dedicated Navigation Pages**:
  - **Home** — `SocksGate Engine` card with 3-state status (`Disconnected`, `Connecting`, `Connected`), stage indicator, active Connection & VPN Mode summary, Start/Stop button, connection latency check (`https://cp.cloudflare.com`, customizable in Settings), and active profile summary (or Aether summary in **Use Aether alone** mode). Pressing Back from any secondary page returns to Home.
  - **OpenVPN Configs** — Import `.ovpn` files, hold and drag to manually reorder configs, select active profile, edit config fields or raw `.ovpn` text, manage saved credentials, and delete with confirmation.
  - **Aether Settings** — Generate ECDSA P-256 WARP MASQUE keypairs, register a WARP device identity, and configure Aether v2.5+ & Psiphon CLI options (`--scan`, `--noize`, `--masque-sni`, `--peer`, `--ech`, `--fragment`, `--api-address`, `--api-host`, `--nat64`, `--gool-peer`, `--exit-loc`, `--handshake-via`, `--opener`, `--insecure`, `--psiphon`, `--psiphon-reverse`, `--psiphon-only`, `--psiphon-mode`, `--psiphon-region`, `--psiphon-http`, `--psiphon-config`, etc.) — all saved automatically as you edit.
  - **Settings** — Choose Proxy/VPN Mode, choose Connection Mode (**OpenVPN only**, **Use Aether over OpenVPN**, **Use Aether alone**), and configure SOCKS5 listen address, port (default `10810`), optional username/password authentication (RFC 1929), and connection check URL — all saved automatically.
  - **Split Tunneling** — Search installed apps by name or package name and choose whether to include only selected apps or exclude selected apps from Android `VpnService` (applies in **VPN Mode**).
  - **About** — App overview, GitHub link, open-source credits, AGPL-3.0 license info, and app version.
  - **Logs** — Live engine logs anchored at the bottom of the drawer with copy and clear actions.
- **Brand Theme**: Custom Navy (`#073364`) and Orange (`#FD8828`) Material 3 light & dark palette matching the SocksGate icon.

---

## Architecture

### Proxy Mode (Default — No `VpnService`)
```text
Other VPN App / Client ──▶ libnetstack.so (gVisor SOCKS5, 127.0.0.1:10810)
                                 │
                    ┌────────────┴────────────┐
                    │ (Aether OFF)            │ (Aether ON)
                    ▼                         ▼
           gVisor Userspace          Aether Core (WARP MASQUE / Psiphon)
            TCP/IP Stack                      │
                    │               Internal gVisor SOCKS5 (127.0.0.1:ephemeral)
                    │                         │
                    └────────────┬────────────┘
                                 ▼
                   OpenVPN Native Tunnel (socketpair)
```

### VPN Mode (Device-wide)
```text
Device Apps ──▶ TunnelVpnService (VpnService + Tun2SocksBridge) ──▶ Local SOCKS5 Proxy ──▶ OpenVPN (→ Aether)
```

---

## Project Structure

- `app/src/main/kotlin/com/socksgate/`
  - `MainActivity.kt` & `Navigation.kt` — App entry point, Material 3 `ModalNavigationDrawer` menu, and permission handling
  - `data/` — `AppModels.kt`, `OvpnParser.kt`, `ConfigRepository.kt`, `LogStore.kt`, `WarpKeyGenerator.kt`
  - `ui/` — `MainViewModel.kt`, `main/HomeScreen.kt`, `configs/OvpnConfigsScreen.kt`, `aether/AetherSettingsScreen.kt`, `settings/SettingsScreen.kt`, `about/AboutScreen.kt`, `logs/LogsScreen.kt`, `theme/`
  - `vpn/` — `OpenVpnSocksService.kt`, `IcsOpenVpnEngine.kt`, `NetstackProcessManager.kt`, `AetherProcessManager.kt`, `Socks5ProxyServer.kt`, `ConnectivityChecker.kt`, `TunnelVpnService.kt`, `Tun2SocksBridge.kt`, `UserspaceNetStack.kt`
- `netstack/` — Standalone Go SOCKS5 + `gVisor netstack` userspace TCP/IP engine compiled to `libnetstack.so`
- `app/src/main/jniLibs/` — Bundled `libovpnexec.so`, `libopenvpn.so` (`schwabe/ics-openvpn` v0.7.69), `libnetstack.so` (Go + `gVisor netstack`), `libaether.so` (`CluvexStudio/Aether` v2.5.0), and `libpsiphon.so` (`psiphon-tunnel-core`) for `arm64-v8a` & `x86_64`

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

### Production Release APKs (Per-Architecture)
1. Generate a release keystore (one-time, keep private and outside git):
```powershell
keytool -genkeypair -v -keystore socksgate-release.jks -alias socksgate -keyalg RSA -keysize 2048 -validity 10000
```
2. Copy `keystore.properties.example` to `keystore.properties` (git-ignored) and fill in your keystore path, alias, and passwords.
3. Build the split release APKs:
```powershell
.\gradlew.bat assembleRelease
```
Outputs in `app/build/outputs/apk/release/`:
- `app-arm64-v8a-release.apk`
- `app-x86_64-release.apk`
- `app-universal-release.apk`

### Deploy to Device / Emulator
```powershell
cd app
android run
```

---

## Open-Source Projects Used

- [schwabe/ics-openvpn](https://github.com/schwabe/ics-openvpn) — OpenVPN for Android (GPL-2.0)
- [CluvexStudio/Aether](https://github.com/CluvexStudio/Aether) — Rust userspace WARP core (MASQUE over HTTP/3 & HTTP/2)
- [google/gvisor](https://github.com/google/gvisor) — Userspace TCP/IP network stack (`gVisor netstack`, Apache-2.0)
- [OpenSSL](https://github.com/openssl/openssl) — TLS and cryptography library (Apache-2.0)
- [Jetpack Compose & Material 3](https://developer.android.com/jetpack/compose) — Android declarative UI toolkit (Apache-2.0)

---

## License

SocksGate is licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)**. See [LICENSE](LICENSE) for details.
