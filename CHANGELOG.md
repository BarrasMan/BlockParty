# Changelog

## 1.2.1

### Fixed
- Join signs could get stuck showing an old state (for example "1/8" with nobody in the arena) after leaving or finishing a game. A sign in an unloaded chunk couldn't be rewritten; now it is refreshed as soon as its chunk loads again, and every 10 seconds all signs in loaded chunks are checked against the real state (only changed signs are rewritten).
- A player teleported far away while in a game (`/spawn`, `/tp`, another plugin, or staff with the command bypass) stayed counted in the arena, so the sign kept showing them. Now they leave the game properly (their things are given back) and then go where they were teleported.

## 1.2.0

### Added
- **Sudden death**: if several players are still alive after the last round (`rondas.maximo`), the game goes on. Every extra round has less music and less time to reach the color (`rondas.muerte-subita`), until only one player is left. A safety limit of extra rounds ends the game if nobody ever falls.
- **Ties replay**: if everyone left falls in the same round, nobody wins yet and they all go back onto the floor for another round (`rondas.empate-otra-ronda`, on by default).

### Fixed
- `/bp help` now also lists commands added in newer versions (`/bp setmemory`, `/bp event`) when the server's messages file comes from an older version.

## 1.1.1

### Added
- **`/bp event <arena>`** (admin): puts every online player in the arena's waiting room, up to its maximum, and announces the event to the whole server. The countdown starts as usual. Players already in a game (BlockParty, MobArena or TNTRun) or with the new `blockparty.event.exempt` permission are left out, and the admin gets a summary of who joined and who didn't.

## 1.1.0

### Added
- **Four new power-ups** (nine in total):
  - **Freeze**: everyone else can't move or jump for 2 seconds (`segundos-congelar`).
  - **Teleport**: when the color is called, you are teleported onto the nearest cell of that color.
  - **Push stick**: for 10 seconds (`segundos-empuje`), hitting another player pushes them far away, with no damage (`fuerza-empuje`). It works even in worlds or regions with PvP off.
  - **Repaint**: when the color is called, the cells around you turn that color (`radio-repintar`: 1 = 3x3).
- **Memory rounds**: the floor is shown for a few seconds and then everything turns grey; players must remember where the color was. Chance per arena with `/bp setmemory <arena> <0-100|default>`, or for every arena in `rondas.memoria` (first round, seconds shown, grey block).
- **Four new melodies**: Für Elise, Can-Can, In the Hall of the Mountain King and La Cucaracha (eight in total).
- New sounds for the memory round and the new power-ups (`sonidos`).
- **Automatic config update**: the new settings are added to an existing `config.yml` on the first start (`config-version: 2`), keeping every value you changed.

### Changed
- `/bp help` lists `/bp setmemory` for admins.

## 1.0.0
- First release.