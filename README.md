i# Herzen PvP

Fabric mod for Minecraft **1.21.11** (Java 21).

## Build
Run `gradle build`; output JARs are in `build/libs/`.

Every push also starts GitHub Actions. Download the artifact from **Actions → successful workflow run → Artifacts**.

## Server configuration
On first start, the mod creates `config/herzenpvp.json`. Player heart counts are stored separately in `config/herzenpvp_players.json`.

## Commands
- `/herzen get <player>`
- `/herzen set <player> <hearts>`
- `/herzen add <player> <amount>`
- `/herzen reset <player>`

Requires permission level 2.

##Workimprogrres