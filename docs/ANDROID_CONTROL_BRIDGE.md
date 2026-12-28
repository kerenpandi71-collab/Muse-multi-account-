# Android Control Bridge — Security and Integration Plan

## Goal
Provide a controlled Android automation bridge for Muse Manager on the Redmi 12C. The bridge must not silently take over the user's primary screen.

## Connectivity
- Prefer an in-process Capacitor/native bridge when the Muse agent is running in the same Android app.
- For remote peers, use an authenticated HTTPS relay or a verified Tailscale-reachable HTTPS endpoint.
- Do not assume a cloud-hosted agent can route to a private Tailscale address.
- Never expose an unauthenticated HTTP control port to LAN or the internet.

## Authentication and authorization
- Pair devices explicitly; issue a high-entropy, revocable token.
- Store token material using Android Keystore-backed encryption.
- Require TLS for network transport and reject invalid certificates.
- Scope tokens to approved commands and rate-limit requests.
- Provide immediate STOP/revoke controls and an audit log that excludes secrets.

## Execution priority
1. App-specific APIs and in-process actions that do not manipulate the screen.
2. Isolated virtual-display automation only after verifying Android/ROM support and input routing.
3. Accessibility interaction on the primary display only as an explicit fallback, with a visible active-control indicator.
4. Never claim that SurfaceControl mirroring alone provides independent input or background control.

## Initial command contract
- `GET /v1/status`: bridge state, pairing state, active mode, and capabilities.
- `POST /v1/stop`: stop pending automation and revoke the active control session.
- Future commands must be allowlisted, schema-validated, bounded by timeouts, and logged.
- Destructive actions, permission changes, account changes, and purchases require direct user confirmation.

## Muse agent integration gate
The Muse web app is not this repository's source code. A working end-to-end integration requires a supported custom-tool/API connector in the Muse agent runtime. Until that is verified, this repository can provide the Android-side bridge but cannot claim that the Muse agent can invoke it.

## Acceptance tests
- No control request succeeds without a valid paired token.
- Invalid TLS certificates are rejected.
- STOP terminates active work promptly.
- App-specific operations do not steal the primary screen.
- Primary-display Accessibility fallback is clearly indicated and opt-in.
- Android 15 / Redmi 12C build succeeds; unsupported capabilities are reported rather than silently emulated.
