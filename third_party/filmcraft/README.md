# FilmCraft crates – Klipp's version

Three crates of the FilmCraft engine (MIT OR Apache-2.0, © ArtCraft Team and the FilmCraft contributors,
https://github.com/storytold/filmcraft), copied from the commit the bridge is pinned to:

- upstream commit `72831a4dc2ad79f43235bf0c175c9a58afdd67f0` (the `rev` in `rust/Cargo.toml`)
- `project/` = `crates/project`, `edit/` = `crates/edit`, `engine/` = `crates/engine`, each with the repository's
  `LICENSE-MIT`, `LICENSE-APACHE` and `NOTICE` beside it

`rust/Cargo.toml` puts them in place of the git crates with
`[patch."https://github.com/storytold/filmcraft"]`, so every FilmCraft crate that uses them (render, export, format …)
gets these; `cargo tree -d` lists no second copy. The other FilmCraft crates still come from the pinned commit.

## Changes

- `Cargo.toml` of each crate: the workspace keys (`version.workspace`, `{ workspace = true }`, `[lints] workspace`)
  are written out – the same versions, edition, license and lints; the vendored crates are path dependencies of
  each other, the other FilmCraft crates git dependencies at the same commit.

No source file is changed.

## Updating FilmCraft

Moving the bridge to another FilmCraft commit means copying these crates again from that commit and doing the changes
listed above once more (or dropping a crate from the patch when upstream has the change).
