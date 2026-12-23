# RecXMCAuth v1.3.0

Paper 1.21.11 / Java 21 authentication plugin using Paper's native dialog API.

## Features
- Native registration and login dialogs; no `/login` or `/register` chat commands.
- SQLite account storage with BCrypt password hashes.
- Optional same-IP remembered sessions.
- Automatically creates a separate empty End-dimension void world (`recxmc_auth`), not the server's real End.
- Unauthenticated players are held at the auth-world spawn; movement, damage, chat, commands, interactions, inventory access, drops and pickups are blocked.
- Void damage is cancelled, and players are kept at the configured floating auth location.
- Inventory and armor are saved to a per-player YAML file and cleared during authentication, then restored after successful authentication.
- Previous logout location is saved and restored after successful authentication; otherwise the configured official world's spawn is used.
- Admin commands: `/recxmcauth setlocation`, `/recxmcauth gotoauth`, `/recxmcauth reload`.

## Configuration
`plugins/RecXMCAuth/config.yml`:

```yaml
ip-session:
  enabled: true
auth-world:
  name: recxmc_auth
  spawn:
    x: 0.5
    y: 100.0
    z: 0.5
    yaw: 0.0
    pitch: 0.0
official-world: world
security:
  max-attempts: 5
```

Set `official-world` to the exact name of your SMP world. Use `/recxmcauth gotoauth` then `/recxmcauth setlocation` to change the floating login position in-game. You can also edit the coordinates in the config and run `/recxmcauth reload`.

## Build
Use Java 21 and run `mvn -B clean package`. The JAR is `target/recxmc-auth-1.3.0.jar`.

## Important limitations / security
- Paper server plugins cannot disable the client-side F3 debug screen.
- Vanilla dialog text fields are not password-masked.
- This plugin does not verify Microsoft/Mojang premium ownership. A username alone is not proof of account ownership. Use secure online-mode authentication or a properly configured trusted authentication layer; never expose an offline-mode backend directly to the internet.
- Same-IP sessions can be unsafe when multiple players share an IP. Disable `ip-session` if that applies.
- Test on a staging server and take a full backup before installing on a live server.


## Authentication barrier platform (v1.4.0)

The plugin creates an invisible barrier floor beneath the configured authentication spawn in the dedicated `recxmc_auth_void` world. Configure its size in `config.yml` using `auth-world.platform.enabled`, `radius`, and `circular`. The platform is never placed in the official SMP world.
