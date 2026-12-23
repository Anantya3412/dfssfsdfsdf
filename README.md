# RecXMCAuth

Paper 1.21.11 / Java 21 native Dialog authentication starter.

## Build
Run `mvn clean package`, or push this repository to GitHub and use Actions. Download the `RecXMCAuth` artifact and place the JAR in `plugins/`.

## Important security / deployment notes
- The native Minecraft Dialog API is supported by clients on Minecraft 1.21.6+; no client mod is required. Text dialog inputs are not password-masked by the vanilla API.
- This plugin provides local UUID/password registration for offline/cracked identities. It does **not** establish whether an account owns Minecraft. For premium-name protection and automatic premium login, configure a trusted authentication proxy such as FastLogin correctly. Do not run an offline-mode backend directly exposed to the internet.
- IP auto-session is enabled by default for convenience. Shared/NAT IPs make IP-only sessions weaker; disable `ip-session.enabled` for stricter security.
- This source is a starter implementation. Test on a staging server before production. The dialog API and Paper snapshots can change.
