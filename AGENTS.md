# Intel Renewed

Declutters the campaign intel screen: hide kinds of entries, categories and single entries, mute
their popups, search the list. These instructions apply to this repository, including when it is
opened without the parent mod workspace. The workspace `AGENTS.md` one folder up governs releases,
packaging, Git identity and communication.

## Venolio

Tasks, history and test lists: the **Intel Renewed board** in the author's Venolio app (space Local
files, page Starsector mods), database `02fe8ac7-5d1f-4c58-b6a6-0f687f0c8039`. Working rules and
game API notes, including "Game API: the intel screen": **Claude Information** (database
`403b0ef6-5c01-4432-a3d3-5e6384ec98c2`), starting with "Start here: working on Starsector mods
through Venolio". Read the board before working, give every task a ticket (ticket ids start with IR)
and keep it current. Venolio shows no ticket numbers yet, so find a ticket by its title. Notion is
no longer used (since 2026-12-08). The Venolio tools (`mcp__venolio__*`) are deferred: load them
with ToolSearch first.

Update the board during the work, not only at release time. Before changing files, put the message
on its ticket: a new request gets a new ticket (In progress), and a problem the author reports on
Needs Human Test work moves that ticket to Changes Requested with the notes quoted. Before ending
the turn, update the ticket's body (What was done, How, Commits, Test list) and its Status, Version
and End date. Read the board with `query_database` on the database id above, and open a ticket with
`fetch` or `get_page`. The workspace `AGENTS.md` has the full routine.

## Essentials

- id `intel_renewed`, package `intelrenewed`, Kotlin and Gradle, LazyLib and LunaLib.
- Build: `./gradlew jar` (runs `checkNoForbiddenApis`). Package: `python package.py` stages
  `IntelRenewed/` and writes `Intel-Renewed.zip`.
- Never touch other mods' intel objects (no `removeIntel`, no `setHidden`). Hide on screen only.
- The staging folder ignore rule is root anchored (`/IntelRenewed/`): keep it that way.

## Update metadata

Keep `mod_info.json`, `intel_renewed.version` and `data/config/version/version_files.csv`
consistent. Forum topic 35978.

- updateCheckURL and masterVersionFile:
  `https://raw.githubusercontent.com/andrzejsokolowski/starsector-intel-renewed/main/intel_renewed.version`
- directDownloadURL, asset `Intel-Renewed.zip`:
  `https://github.com/andrzejsokolowski/starsector-intel-renewed/releases/latest/download/Intel-Renewed.zip`
