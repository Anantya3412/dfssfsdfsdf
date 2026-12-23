# RecXMCAuth

Native Paper dialog authentication plugin for Paper 1.21.11 / Java 21.

## Features
- First-time registration and later login through the native Minecraft dialog.
- SQLite account storage with BCrypt password hashes.
- Optional same-IP remembered sessions.
- Configurable authentication location.
- `/recxmcauth setlocation` saves your current position as the login location.
- `/recxmcauth reload` reloads the config.
- While unauthenticated, the player's inventory contents and armor are temporarily hidden and restored after successful authentication. Inventory screens and item interactions are blocked.
- The player's original logout location is restored after successful authentication.

## Commands
- `/recxmcauth setlocation` — set the authentication location to your current position.
- `/recxmcauth reload` — reload `config.yml`.

Both commands require `recxmcauth.admin` (default: operators).

## Configure manually
Edit `plugins/RecXMCAuth/config.yml` under `login-location`:

```yaml
login-location:
  enabled: true
  world: world
  x: 0.5
  y: 80.0
  z: 0.5
  yaw: 0.0
  pitch: 0.0
```

Then run `/recxmcauth reload` or restart the server.

## Build
Run `mvn clean package` with Java 21. The output JAR is `target/recxmc-auth-1.1.0.jar`.

## Important limitations
- Paper plugins cannot disable the client-side F3 debug screen. That requires a client-side mod.
- Native dialog password fields are not masked by vanilla Minecraft.
- This starter plugin does not itself verify premium ownership. Use online-mode authentication or a properly configured trusted authentication solution; do not expose an offline-mode backend directly to the internet.
- Test on a staging server and take a full backup before using on a live server.


## Dedicated authentication world (v1.2.0)

RecXMCAuth creates a separate empty void world named `recxmc_auth` using End-dimension effects. This is not the server's real End. Unauthenticated players are moved there, protected from void damage, and returned to their saved location in the configured official world after authentication. If no valid saved location exists, they are sent to the official world's spawn.

Configure `auth-world.name`, `auth-world.spawn`, and `official-world` in `config.yml`. To change the login point in-game, run `/recxmcauth gotoauth` to enter it, then use `/recxmcauth setlocation` to save your current position.
