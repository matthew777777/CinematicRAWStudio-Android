# Historical renderer handoff — 2026-11-10

> **Historical handoff note — 2026-11-10.** This records the state of the renderer replacement at that date. It is not a current setup checklist. Start from the current source and the [RapidRAW engine guide](rapidraw-engine.md); the [history removal record](rcd-history-removal-2026-11-10.md) explains what was retired.


The November 10 implementation used
`RapidMhcSource` with the pinned coherent MHC reference, `RapidComputeSession`
and the RapidRAW host for editor, project monitoring and export. The old
RawLens renderer, wrappers, native backend, shader payloads and sync script
have been removed. Do not restore them from old branches, objects or backups.

See `rapidraw-engine.md`, `../README.md`, and `rcd-history-removal-2026-11-10.md`
for current architecture, validation limits and the history cleanup record.
Continue from current source and independently verified public references.
