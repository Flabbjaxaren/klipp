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

### Every source keeps its words (Klipp's review finding A15-F27)

The sequence transcript let the top audio track's transcribed clips claim their time range and dropped every other
source's words there: music with sung words on A1 hid the dialogue under it, one speaker hid the other, and a camera
file's second microphone (another audio stream of the same media item) had no transcript of its own.

- `project/src/transcript.rs`, `project/src/lib.rs`: a transcript can be stored for one **sound** of a media item
  (`Sound`: audio stream and channels, as a clip's `audio_stream` / `source_channels`). New field
  `Project::transcript_sounds` (item → `TranscriptSounds`: the sound of the item's main transcript in
  `Project::transcripts`, and the other sounds' transcripts). `Project::transcript_for(item, sound)`,
  `set_transcript`, `remove_transcripts`, `all_transcripts`, `has_transcripts`, `transcripts_mut`. An item without an
  entry (every project from before, and a transcript stored without a sound) has its one transcript read for every
  clip, as before. `max_id` counts the new map. No schema step: files without the field load unchanged, a file
  without sounds is written byte for byte as before, and older builds reading a newer file see each item's main
  transcript. `Transcript` itself is unchanged (crates that build it with a struct literal still compile).
- `edit/src/transcript.rs`: `sequence_words` keeps the words of every source, sorted by time, then track (then clip
  and index), and reads each clip's transcript through `TranscriptLookup` (the project: by item and sound; the old
  per-item map still works). `SeqWord` gains `track_id`, `sound`, `reversed` (and `Default`, `mid`, `key`, `source`).
  A reversed clip's words are listed where they are heard, last word first, flagged (they used to be dropped); disabled
  clips and frame holds still give none. New: `find_keys` / `selection_range` (a selection by word identity – clip and
  index – from the earliest start to the latest end, widened to frames), `words_cut` (what a cut of a range on the cut
  tracks takes: every word whose middle lies in it), `by_source`, `source_filler_ranges` (fillers matched within one
  source, never where another source's word that isn't removed too is spoken), `pause_without` (one source's pause
  split around other sources' words). `find_pauses` counts the latest end so far (a long word of another source spans
  the words after it); `word_at` finds a word under a longer one; `word_range` runs to the latest end. The coverage
  claim (`Coverage`) is gone.
- `engine/src/transcript.rs`: `transcript.inspect` lists every source's words with `index`, `track`, `trackId`,
  `stream`, `channels`, `reversed`, and every stored transcript (with its sound) in `items`. `transcript.set` and
  `transcript.delete` take `stream` / `channels` (that sound only). `transcript.select` / `extract` / `lift` take
  `words: [{clip, index}]` (picked by identity) besides `from` / `to`; extract and lift return the words they cut
  (`words`). `transcript.removeFillers` takes `tracks` (audio track ids to look through) and never cuts into another
  source's word. Generate stores a transcript without a sound (the item's, for every clip); automatic transcription
  also skips items with sound transcripts; rename speaker covers every sound's transcript.
- `engine/src/project_tools.rs`: a project subset keeps its items' sound transcripts.
- `engine/src/transcript.rs` (2026-12-09): `transcript.forget {items}` – the items' transcripts were heard in a file
  that has since been replaced by other content: they go from the project and from every undo and redo snapshot, with
  no step of their own (an Undo or Redo never brings the old file's words back; the redo steps stay). Test: the
  bridge's `forgotten_words_never_come_back_through_undo_or_redo` in `rust/src/tests.rs`.

Tests: `project` (sounds and old files), `edit` (several sources, two streams, identity selections, fillers, pauses;
the test that asserted the claim now asserts that both tracks keep their words) – both run on their own
(`cargo test` in `third_party/filmcraft/project` or `edit`) – and the bridge's `rust/src/transcript_tests.rs`.

### A sound stream no reader knows gets no clip (Klipp issue #20)

An iPhone 16 MOV recorded with spatial audio holds a second sound track in Apple's APAC codec ('apac' sample entry)
beside the stereo AAC one. The MP4 reader keeps it as an audio stream with the codec `"unknown"`, and placing the item
put one audio clip per stream – a linked clip on the next track that only ever played silence.

- `engine/src/commands.rs`: `media_audio_placement_specs(clips, streams)` – `audio_placement_specs` for an item's own
  streams, leaving out a further stream (k ≥ 1) that `placeable_stream` refuses: one whose codec is `"unknown"`. The
  streams that are placed keep their numbers; the tracks below close up. Stream 0 is always placed. `place_item` and
  `placement_lanes` use it.
- `engine/src/clip_ops/file.rs`: New Sequence From Clip counts the audio tracks the same way.

Test: the bridge's `a_second_sound_stream_no_reader_knows_gets_no_clip` in `rust/src/tests.rs` (`three.mov` with its
second sound track's entry renamed to `apac`; before the change it placed stream 1 on A2).

### Synchronize by sound never acts on a guess (trial finding F0459)

`clip.synchronize` with `method: "audio"` moved clips to the correlation's best offset even when the match was not
reliable (two unrelated sounds), and cut every clip with a sub-frame offset by a frame.

- `engine/src/multicam.rs`: any unreliable match changes nothing – the result has `moved: 0` and the clips' names in
  `unreliable`. The sub-frame rest is taken from the media around the clip (nearest frame first, linked clips together,
  never over another clip); a clip without that media is still cut by a frame and named in `trimmed`. An offset within
  two analysis samples counts as in sync, and a shift away from the sequence start is whole frames.
- A clip without room where the sound puts it changes nothing: what it would cover is named in `covers` (it was cut by
  up to a frame, or more). Fades and transitions of the moved clips are put back at their new edges (`delete_items`
  dropped them), never longer than the clip (`edit::keep_transitions_of`, new). A clip playing backwards is named in `reversed` and nothing changes: the analysis reads forwards.

Tests: `engine/src/multicam_tests.rs` (`unrelated_sounds_are_neither_moved_nor_trimmed` and the eight after it).

## Updating FilmCraft

Moving the bridge to another FilmCraft commit means copying these crates again from that commit and doing the changes
listed above once more (or dropping a crate from the patch when upstream has the change).

### Import into a selected caption track

- `engine/src/captions.rs` accepts an optional track id in `captions.import` as `target`.
  Generated captions replace only the cues of this unlocked track in one edit. Ordinary file
  imports still create a track. The bridge regression test is in `rust/src/tests.rs`.
