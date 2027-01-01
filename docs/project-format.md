# Klipp project compatibility

A project consists of a FilmCraft timeline (`.fcproj`) and Klipp metadata
(`.media.json`). The existing `pair.fcproj` digest identifies the timeline
generation. Keep it independent of format compatibility.

* The engine owns `schema_version`. Raise it before introducing timeline
  data older engines would discard, including newly interpreted graphic
  effects. Check the version before decoding unsupported data.
* Klipp writes the positive integer `minReader` at the metadata root.
  Missing means legacy level 1. Before storing incompatible metadata, raise
  the required level and define how to read every previous level. Mark
  the first incompatible save, including copies and portable backups.
  Readers must reject higher or invalid levels before editing or saving.
  An older APK predating this guard ignores the field. For those builds,
  incompatible changes also need a timeline schema they reject.
* When the engine reports migration, preserve the original pair under
  `versions/<id>/original-v<schema>-<timeline SHA256>-<side SHA256>`.
  The last token is `none` for a project without metadata. The two
  extensions remain unchanged. These are local recovery files, outside
  normal version rotation. Deleting the project also deletes these files.
  For manual recovery, verify both digests, copy the matching files to a
  fresh project ID and retain the original media. Never mix generations.
  A metadata-only migration must also call this preservation step before
  changing any data. There is no metadata-only migration at level 1.

## Regression fixtures

The synthetic landscape and portrait projects in
`app/src/test/resources/projects/alpha17` use the alpha 17 engine at
schema 17. Their JSON files are fixed bridge snapshots. The bridge test
also simulates schema 16 on marker-free copies. The only change from
16 to 17 was marker URLs. Keep the fixtures unchanged and add real 1.0
projects separately when that release exists.

Run `cargo test --locked --test project_format` from `rust` and
`tools/dev.sh test '*ProjectFormat*' '*ProjectFilesTest' '*VersionFilesTest'`
from the repository root. Compare rendered frames on Android before
shipping a change to the renderer or timeline format.
