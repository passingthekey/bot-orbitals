# HomebaseBotOrbitals

External add-on for **Homebase 2.2** that lets Homebase's bots use orbital rods in fights. No Homebase jar changes — it hooks Homebase at runtime. It **auto-updates itself from this repository's GitHub Releases**.

- Minecraft / Paper: **1.21.11** (Java 21)
- Requires: **Homebase** (2.2) and **HomebaseAddons** (`/addons` menu integration and central auto-updater)

## Features

- Bots carrying an orbital rod use it on their fight target: **Wither orbital by default**.
- **Any orbital in a bot's inventory grants the ability to fire it** — place one by hand, with `/botorbitals give`, `/bot spawn ... <orbital>`, or a kit (Orbital Nuke `orbital_strike`, Orbital Stab `stabshot`, `wither_orbital`, `creaking_orbital`, `warden_orbital`).
- Auto-supply gives only **Wither orbitals** to **commander** bots (Null X/Y/Z/W commanders and custom-kingdom Commanders). Writing a different orbital into a bot's inventory (or gifting it) replaces the default and re-enables use.
- Tactical checks: bots must be in combat/hunting/war for 30 seconds, only fire when it's a good idea (target type, health, safe distance), and bot-vs-bot fights are supported.
- Limits: one orbital per bot, one use per item (removed from inventory on use), global 40-second cooldown between bot orbitals, one active activation at a time.
- The bot holds out the rod and activates it before it fires; explosions are credited to the bot in kill messages.
- Optional **Orbitals** saved bot kit for Homebase's Spawn page.
- **Auto-updates are managed by HomebaseAddons** (see below).

## Install

1. Put `Homebase.jar` (2.2), `HomebaseAddons.jar` and `HomebaseBotOrbitals-1.0.0.jar` in `plugins/`.
2. Restart the server. Log: `Hooked Homebase bots and orbitals (Homebase 2.2).`
3. Put orbitals in bot inventories (or spawn commander bots to get Wither orbitals automatically).

## Commands

`/botorbitals` (alias `/boto`), permission `homebase.admin`:

| Command | What it does |
| --- | --- |
| `/botorbitals reload` | Reload config |
| `/botorbitals fire <bot\|all> <orbital> [targetPlayer]` | Force a bot to hold out and fire its orbital |
| `/botorbitals give <bot\|all> <orbital> [count]` | Put an orbital in a bot's inventory (replaces its old orbital) |
| `/botorbitals list` | List Homebase bots |
| `/botorbitals kit [player]` | Add the "Orbitals" bot kit to a player's Spawn kit list |

`/bot spawn ... <orbital>` also grants an orbital to newly spawned bots (e.g. `/bot spawn stacked 1 orbital_strike`, `/bot spawn 3 fighter normal orbitals`).

## Auto-update (managed by HomebaseAddons)

This plugin no longer runs its own updater. HomebaseAddons (`/addons`) scans add-on jars for the `homebase-addons:` block in `config.yml`:

```yaml
homebase-addons:
  enabled: true
  id: bot-orbitals
  title: "Bot Orbitals"
  description: "Lets Homebase bots use orbital rods in fights (Wither orbital by default)."
  icon: FIRE_CHARGE
  github: "https://github.com/passingthekey/bot-orbitals"
  update-url: "https://github.com/passingthekey/bot-orbitals/releases/latest/download/update.json"
  auto-update: true
```

(`update-url` is optional: if omitted, HomebaseAddons derives `<github>/releases/latest/download/update.json`.)

HomebaseAddons checks every 10 minutes (and on `/addons update`), compares the manifest `version` with the jar's `plugin.yml` version, downloads the newer jar into `plugins/update/HomebaseBotOrbitals.jar` after verifying `sha256`, and restarts the server automatically. All of this is silent on the console (status is handled by HomebaseAddons, no admin chat messages).

### Release workflow (how updates are published)

Push a tag like `v1.0.1` (matching `version` in `pom.xml` and `plugin.yml`). `.github/workflows/build.yml` builds the jar with Maven, computes its SHA-256, writes `update.json`, and creates a GitHub Release with `HomebaseBotOrbitals-1.0.1.jar` and `update.json` attached. HomebaseAddons picks it up from:

```
https://github.com/passingthekey/bot-orbitals/releases/latest/download/update.json
```

## Build

```bash
mvn -B package
# -> target/HomebaseBotOrbitals-1.0.0.jar
```

Or use `build.ps1` / `build.sh` in the development workspace (`homebase/addon/`), which compile against a local paper-api jar.

## License

MIT — see [LICENSE](LICENSE).
