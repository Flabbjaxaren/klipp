//! Klipp's bridge to the FilmCraft engine.
//!
//! Kotlin edits through one call: `execute(command, json) -> json`, just as FilmCraft itself does between its UI and
//! the engine; `snapshot()` returns the timeline and media pool in a compact JSON format that the UI draws from. The
//! other exports below are for what runs beside the edit: tracking, optical flow, faces, the audio effects' DSP and
//! the rendered sound effects.

use filmcraft_engine::Session;
use filmcraft_engine::project::{BinEntry, Project, Sequence, TrackItem};
use filmcraft_engine::time::Tick;
use serde_json::{Value, json};
use std::sync::Arc;

mod audio;
mod face;
mod flow;
mod fds;
mod offline;
#[cfg(test)]
mod render;
mod track;

pub struct Bridge {
    pub session: Session,
    /// Length of the undo stack when the outermost group began (see `klipp.beginGroup`).
    group: Option<usize>,
    /// How many `klipp.beginGroup` calls are waiting for their `klipp.endGroup` (nested groups merge into the outermost).
    depth: usize,
    /// The history limit before the group (raised while a group is open, so no steps drop off in the middle of it).
    saved_limit: Option<usize>,
    /// The engine crashed (caught panic) in the middle of a command: the session may be half-modified, so everything except
    /// `file.open`/`file.newProject` is refused until a project has been opened or created anew.
    tainted: bool,
    /// One id per step in the engine's undo stack (same order) and in the redo stack. Kotlin places its own steps
    /// (color changes) between the engine's using them: a new engine step always gets a new, larger id.
    undo_ids: Vec<u64>,
    redo_ids: Vec<u64>,
    next_step: u64,
    /// Increments on every new edit in the engine (not undo/redo): Klipp's own redo steps no longer apply then.
    edit_serial: u64,
}

fn secs(t: Tick) -> f64 {
    t.seconds()
}

impl Bridge {
    pub fn new() -> Self {
        Bridge {
            // files from Android given as /proc/self/fd/N are read from their open handles (see fds.rs)
            session: Session::new(Arc::new(fds::KlippServices)),
            group: None,
            depth: 0,
            saved_limit: None,
            tainted: false,
            undo_ids: Vec::new(),
            redo_ids: Vec::new(),
            next_step: 1,
            edit_serial: 0,
        }
    }

    /// Runs an engine command. Response: `{"ok":true,"result":…}` or `{"ok":false,"error":"…"}`.
    ///
    /// Klipp's own: `klipp.beginGroup` / `klipp.endGroup {label}` merge everything in between into one
    /// undo step (e.g. a speed ramp = several splits and speeds).
    pub fn execute(&mut self, id: &str, params: &str) -> String {
        let resets = matches!(id, "file.open" | "file.newProject");
        if self.tainted && !resets {
            return json!({"ok": false, "error": "the engine crashed earlier – open the project again"}).to_string();
        }
        let before = self.undo_ptrs();
        let redo_before = self.session.history.redo.len();
        let out = match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| self.execute_inner(id, params, resets))) {
            Ok(out) => out,
            Err(_) => {
                self.tainted = true;
                json!({"ok": false, "error": format!("the engine crashed in `{id}`")}).to_string()
            }
        };
        self.sync_step_ids(id, &before, redo_before);
        out
    }

    fn undo_ptrs(&self) -> Vec<usize> {
        self.session.history.undo.iter().map(|u| Arc::as_ptr(&u.1) as usize).collect()
    }

    /// Keeps [undo_ids]/[redo_ids] in step with the engine's stacks after a command. Steps are recognized by their
    /// project object (the engine keeps the same object through undo and redo); a step that didn't exist before is new.
    fn sync_step_ids(&mut self, cmd: &str, before: &[usize], redo_before: usize) {
        let after = self.undo_ptrs();
        let redo_after = self.session.history.redo.len();
        let n = before.len();
        if cmd == "edit.undo" && after.len() + 1 == n && after[..] == before[..n - 1] && redo_after == redo_before + 1 {
            let id = self.undo_ids.pop().unwrap_or(0);
            self.redo_ids.push(id);
            return;
        }
        if cmd == "edit.redo" && after.len() == n + 1 && after[..n] == before[..] && redo_after + 1 == redo_before {
            let id = match self.redo_ids.pop() {
                Some(id) if id != 0 => id,
                _ => self.fresh_step(),
            };
            self.undo_ids.push(id);
            return;
        }
        // everything else: steps that remain keep their id (even when the oldest drops off or a group is
        // merged), new steps get new ones
        let old: std::collections::HashMap<usize, u64> = before.iter().copied().zip(self.undo_ids.iter().copied()).collect();
        let mut fresh = false;
        let mut ids = Vec::with_capacity(after.len());
        for p in &after {
            match old.get(p) {
                Some(&id) => ids.push(id),
                None => {
                    ids.push(self.fresh_step());
                    fresh = true;
                }
            }
        }
        self.undo_ids = ids;
        if redo_after == 0 {
            if redo_before > 0 {
                fresh = true;
            }
            self.redo_ids.clear();
        } else if redo_after != self.redo_ids.len() {
            // (doesn't happen: only undo/redo changes the redo stack without clearing it)
            self.redo_ids.resize(redo_after, 0);
        }
        if fresh {
            self.edit_serial += 1;
        }
    }

    fn fresh_step(&mut self) -> u64 {
        let id = self.next_step;
        self.next_step += 1;
        id
    }

    fn execute_inner(&mut self, id: &str, params: &str, resets: bool) -> String {
        let params: Value = if params.trim().is_empty() {
            json!({})
        } else {
            match serde_json::from_str(params) {
                Ok(v) => v,
                Err(e) => return json!({"ok": false, "error": format!("invalid JSON: {e}")}).to_string(),
            }
        };
        match id {
            "klipp.beginGroup" => {
                if self.depth == 0 {
                    // withLast: the group takes in the step just made too (the app's follow-up to an edit – a new clip
                    // scaled to fill the frame – is undone with it, as one step)
                    let len = self.session.history.undo.len();
                    let with_last = params["withLast"].as_bool().unwrap_or(false) && len > 0;
                    self.group = Some(if with_last { len - 1 } else { len });
                    // full history (200 steps): otherwise the engine removes the oldest step on every new one, the length
                    // stays put and the group couldn't be merged – as FilmCraft itself does in its groups
                    let h = &mut self.session.history;
                    if self.saved_limit.is_none() {
                        self.saved_limit = Some(h.limit);
                    }
                    h.limit = usize::MAX;
                }
                self.depth += 1;
                return json!({"ok": true, "result": null}).to_string();
            }
            "klipp.renameBin" => {
                // the engine only renames media items – folders (bins) are renamed here, as an undo step
                let (Some(id), Some(name)) = (params["bin"].as_u64(), params["name"].as_str()) else {
                    return json!({"ok": false, "error": "needs bin and name"}).to_string();
                };
                let name = name.to_string();
                let r = self.session.edit("Rename Bin", |pr, _| {
                    let b = pr.root.find_bin_mut(filmcraft_engine::project::BinId(id))
                        .ok_or_else(|| filmcraft_engine::EngineError::BadParams { cmd: "klipp.renameBin".into(), msg: format!("no folder {id}") })?;
                    b.name = name;
                    Ok(())
                });
                return match r {
                    Ok(()) => json!({"ok": true, "result": null}).to_string(),
                    Err(e) => json!({"ok": false, "error": e.to_string()}).to_string(),
                };
            }
            "klipp.transcriptOf" => {
                // one media item's transcript (the engine only lists the sequence's): words with media times – of the
                // sound `stream` / `channels` (a clip's audio stream and channels; none = the first stream as clips play
                // it), as a clip playing that sound reads it
                let Some(id) = params["item"].as_u64() else {
                    return json!({"ok": false, "error": "needs item"}).to_string();
                };
                let named = params.get("stream").is_some() || params.get("channels").is_some();
                let sound = filmcraft_engine::project::Sound::new(
                    params["stream"].as_u64().unwrap_or(0) as usize,
                    params["channels"].as_array().map(|a| a.iter().filter_map(|c| c.as_u64().and_then(|c| u16::try_from(c).ok())).collect()).unwrap_or_default(),
                );
                let item = filmcraft_engine::project::ItemId(id);
                let p = &self.session.project;
                // (no sound named – the source view: the first stream's, else the item's main transcript, whichever
                // sound that one was heard in)
                let t = p.transcript_for(item, &sound).or_else(|| if named { None } else { p.transcripts.get(&item) });
                let words: Vec<Value> = t.map(|t| t.words.iter().map(|w| json!({"text": w.text, "start": w.start.0, "end": w.end.0})).collect()).unwrap_or_default();
                let language = t.map(|t| t.language.clone());
                return json!({"ok": true, "result": {"words": words, "language": language}}).to_string();
            }
            "klipp.setLabel" => {
                // the clips' color label (an undo step); null = back to the label of the clip's media item (no label in
                // the app, which only offers labels the engine never gives new items)
                let Some(ids) = params["clips"].as_array().map(|a| a.iter().filter_map(Value::as_u64).collect::<Vec<_>>()) else {
                    return json!({"ok": false, "error": "needs clips"}).to_string();
                };
                let label = match params["label"].as_str() {
                    Some(n) => match filmcraft_engine::project::Label::from_name(n) {
                        Some(l) => Some(l),
                        None => return json!({"ok": false, "error": format!("unknown label {n}")}).to_string(),
                    },
                    None => None,
                };
                let Some(seq) = self.session.state.active_sequence else {
                    return json!({"ok": false, "error": "no sequence"}).to_string();
                };
                let r = self.session.edit("Label", |pr, _| {
                    use filmcraft_engine::project::ClipId;
                    let items: Vec<(u64, Option<filmcraft_engine::project::Label>)> = {
                        let q = pr.sequence(seq);
                        ids.iter().map(|&c| {
                            let item = q.and_then(|q| q.all_tracks().flat_map(|t| t.items.iter()).find(|it| it.id == ClipId(c))).map(|it| it.item);
                            (c, item.and_then(|i| pr.item(i)).map(|i| i.label))
                        }).collect()
                    };
                    let q = pr.sequence_mut(seq)
                        .ok_or_else(|| filmcraft_engine::EngineError::BadParams { cmd: "klipp.setLabel".into(), msg: "no sequence".into() })?;
                    for (c, own) in items {
                        if let Some((_, it)) = q.find_item_mut(ClipId(c)) {
                            it.label = label.or(own).unwrap_or(it.label);
                        }
                    }
                    Ok(())
                });
                return match r {
                    Ok(()) => json!({"ok": true, "result": null}).to_string(),
                    Err(e) => json!({"ok": false, "error": e.to_string()}).to_string(),
                };
            }
            "klipp.fadeAtCut" => {
                // A fade on one side of a clip edge – to or from nothing – also where another clip touches that edge.
                // The engine's own command dissolves into the neighbour whenever there is one; this is the one-sided
                // fade the fade handle gives when dragged into its own clip (as in other editing programs: dragged
                // away from the cut, a fade; across the cut, a crossfade). Same parameters as
                // sequence.applyVideoTransition / applyAudioTransition: clip, edge ("in"/"out"), frames, effect,
                // plus "audio": bool. One undo step.
                // With "cross": true it is the engine's own plan instead – a crossfade centred on the cut when a clip
                // touches that edge, else a fade to or from nothing – put in place of whatever is on that side of the
                // clip, still as one edit: the app used to remove the old transition and apply the new one as two
                // engine edits, so one gesture took two Undos (the first leaving no transition at all) and a refused
                // apply had already removed the old one. A transition already on that edge lends its look (effect,
                // its settings, reverse) to the new one: changing a length never turns a dip into a plain dissolve.
                use filmcraft_engine::project::{TrackKind, TransitionAlign, TransitionId};
                let Some(clip) = params["clip"].as_u64() else {
                    return json!({"ok": false, "error": "needs clip"}).to_string();
                };
                let edge_in = params["edge"].as_str() == Some("in");
                let kind = if params["audio"].as_bool().unwrap_or(false) { TrackKind::Audio } else { TrackKind::Video };
                let frames = params["frames"].as_i64().unwrap_or(1).max(1);
                let cross = params["cross"].as_bool().unwrap_or(false);
                let (track, mut tr) = match filmcraft_engine::commands::preview_transition(&self.session, &params, kind) {
                    Ok(x) => x,
                    Err(e) => return json!({"ok": false, "error": e.to_string()}).to_string(),
                };
                let rate = self.session.sequence_rate();
                // the clip's own length is the room (the engine's plan halved it for a crossfade)
                let Some((cs, ce)) = self.session.active_sequence().and_then(|q| q.track(track))
                    .and_then(|t| t.item(filmcraft_engine::project::ClipId(clip))).map(|it| (it.start, it.end())) else {
                    return json!({"ok": false, "error": "no such clip"}).to_string();
                };
                let want = rate.tick_of(frames);
                if cross {
                    // the engine's plan as it is (placed and clamped as applyVideo/AudioTransition would)
                } else if edge_in {
                    let dur = want.min(ce - cs);
                    tr.from = None;
                    tr.start = cs;
                    tr.duration = dur;
                    tr.align = TransitionAlign::StartAtCut;
                } else {
                    let dur = want.min(ce - cs);
                    tr.to = None;
                    tr.start = rate.snap(ce - dur);
                    tr.duration = ce - tr.start;
                    tr.align = TransitionAlign::EndAtCut;
                }
                if tr.duration < rate.tick_of(1) {
                    return json!({"ok": false, "error": "no room for a fade: the clip is shorter than a frame"}).to_string();
                }
                let r = self.session.edit_sequence("Apply Fade", |q, ctx, _| {
                    let t = q.track_mut(track).ok_or_else(|| filmcraft_engine::EngineError::Other("no track".into()))?;
                    if t.locked {
                        return Err(filmcraft_engine::EngineError::Other("the track is locked".into()));
                    }
                    tr.id = TransitionId(ctx.alloc());
                    // the transition on that side of the clip is replaced (a crossfade into the neighbour, an earlier fade)
                    let c = filmcraft_engine::project::ClipId(clip);
                    let on_edge = |x: &filmcraft_engine::project::Transition| if edge_in { x.to == Some(c) } else { x.from == Some(c) };
                    if cross && let Some(old) = t.transitions.iter().find(|x| on_edge(x)) {
                        tr.effect = old.effect.clone();
                        tr.reverse = old.reverse;
                    }
                    t.transitions.retain(|x| !on_edge(x));
                    if cross {
                        // and, as the engine's add_transition does, one at the same place: the neighbour's fade that
                        // ends (or starts) at the shared cut would otherwise lie under the crossfade
                        let r = tr.range();
                        t.transitions.retain(|x| !(x.range().overlaps(&r) && (x.from == tr.from || x.to == tr.to)));
                    }
                    let id = tr.id;
                    t.transitions.push(tr);
                    t.sort();
                    Ok(id)
                });
                return match r {
                    Ok(id) => json!({"ok": true, "result": {"transition": id.0}}).to_string(),
                    Err(e) => json!({"ok": false, "error": e.to_string()}).to_string(),
                };
            }
            "klipp.removePauses" => {
                // The pauses within a take: between two words heard through the same clip, or through pieces of the
                // same file that lie end to end on a track (a take already cut by text). The engine's own command takes
                // every stretch without words for a pause – the pictures between two interviews, the montage before the
                // first line – and removed them with the silence.
                // Several sources at once (A15-F27): each source's takes are looked through on their own (`tracks`:
                // only those audio tracks' sources), and a pause goes only where every other source is silent too –
                // split around another speaker's words, never cutting into them.
                use filmcraft_edit::transcript as tx;
                let min = filmcraft_engine::time::Tick::from_seconds_f64(params["minSeconds"].as_f64().unwrap_or(1.0));
                let keep = filmcraft_engine::time::Tick::from_seconds_f64(params["keepSeconds"].as_f64().unwrap_or(0.15));
                let shown: Option<Vec<u64>> = params["tracks"].as_array().map(|a| a.iter().filter_map(Value::as_u64).collect());
                let words = filmcraft_engine::transcript::sequence_words(&self.session);
                let rate = self.session.sequence_rate();
                let frame = rate.frame_duration();
                let mut ranges = Vec::new();
                if let Some(q) = self.session.active_sequence() {
                    let span = |w: &tx::SeqWord| q.audio_tracks.get(w.track).and_then(|t| t.items.iter().find(|it| it.id == w.clip)).map(|it| (it.start, it.end()));
                    for group in tx::by_source(&words) {
                        if shown.as_ref().is_some_and(|ids| !ids.contains(&words[group[0]].track_id.0)) {
                            continue;
                        }
                        let others: Vec<&tx::SeqWord> = {
                            let mine: std::collections::HashSet<usize> = group.iter().copied().collect();
                            words.iter().enumerate().filter(|(i, _)| !mine.contains(i)).map(|(_, w)| w).collect()
                        };
                        for pair in group.windows(2) {
                            let (a, w) = (&words[pair[0]], &words[pair[1]]);
                            let same_take = a.clip == w.clip || match (span(a), span(w)) {
                                (Some((_, end)), Some((start, _))) => start >= end && start - end < frame,
                                _ => false,
                            };
                            if same_take && w.start > a.end {
                                let gap = filmcraft_engine::time::TimeRange::from_bounds(a.end, w.start);
                                ranges.extend(tx::pause_without(gap, others.iter().copied(), min, keep, rate));
                            }
                        }
                    }
                }
                // (the same pause found in two sources – a clip heard on two tracks – is one)
                let ranges = tx::merge_ranges(ranges);
                let n = ranges.len();
                if n == 0 {
                    return json!({"ok": true, "result": {"removed": 0, "seconds": 0.0}}).to_string();
                }
                let r = self.session.edit_sequence("Remove Pauses", |q, ctx, _| Ok(tx::ripple_delete_ranges(q, ranges, ctx)));
                return match r {
                    Ok(total) => json!({"ok": true, "result": {"removed": n, "seconds": total.0 as f64 / filmcraft_engine::time::TICKS_PER_SECOND as f64}}).to_string(),
                    Err(e) => json!({"ok": false, "error": e.to_string()}).to_string(),
                };
            }
            "klipp.clearRedo" => {
                // a change outside the engine (color) after an undo: the engine's redo steps no longer apply
                self.session.history.redo.clear();
                self.redo_ids.clear();
                return json!({"ok": true, "result": null}).to_string();
            }
            "klipp.endGroup" => {
                let steps = self.end_group(params["label"].as_str());
                return json!({"ok": true, "result": {"merged": steps}}).to_string();
            }
            _ => {}
        }
        match self.session.execute(id, params) {
            Ok(mut v) => {
                // Return each accepted file with its id. A second JNI call to read
                // the whole project can fail after file.import has committed.
                if id == "file.import" && let Some(ids) = v["items"].as_array() {
                    let paths = ids.iter().map(|id| {
                        let key = filmcraft_engine::project::ItemId(id.as_u64()?);
                        let item = self.session.project.items.get(&key)?;
                        let filmcraft_engine::project::ItemKind::Media(clip) = &item.kind else { return None };
                        match &clip.media {
                            filmcraft_engine::project::MediaRef::File { path } => Some(path),
                            _ => None,
                        }
                    }).collect::<Vec<_>>();
                    v["itemPaths"] = json!(paths);
                }
                if resets {
                    // new/opened project: new undo history, no half-open groups or crashes left over
                    self.tainted = false;
                    self.group = None;
                    self.depth = 0;
                    if let Some(l) = self.saved_limit.take() {
                        self.session.history.limit = l;
                    }
                }
                json!({"ok": true, "result": v}).to_string()
            }
            Err(e) => json!({"ok": false, "error": e.to_string()}).to_string(),
        }
    }

    /// Ends an undo group: the steps after the group's start become one (the state before the group is kept).
    /// Nested groups: only the outermost `klipp.endGroup` merges.
    fn end_group(&mut self, label: Option<&str>) -> usize {
        if self.depth == 0 {
            self.group = None;
            return 0;
        }
        self.depth -= 1;
        if self.depth > 0 {
            return 0;
        }
        let group = self.group.take();
        let h = &mut self.session.history;
        let limit = self.saved_limit.take().unwrap_or(h.limit);
        h.limit = limit;
        h.merge_key = None;
        let mut steps = 0;
        // the stack may have shrunk during the group (undo) – then there is nothing safe to merge
        if let Some(n) = group {
            let len = h.undo.len();
            if len > n {
                steps = len - n;
                if steps > 1 {
                    h.undo.truncate(n + 1);
                }
                if let (Some(l), Some(last)) = (label, h.undo.last_mut()) {
                    last.0 = l.to_string();
                }
            }
        }
        // the limit applies again: the oldest steps go first
        if h.undo.len() > limit {
            let extra = h.undo.len() - limit;
            h.undo.drain(..extra);
        }
        steps
    }

    /// The audio effect chain for a clip (None if the clip has no DSP effects).
    pub fn fx_chain(&self, clip: u64) -> Option<audio::FxChain> {
        let q = self.session.active_sequence()?;
        let it = q.all_tracks().flat_map(|t| t.items.iter()).find(|i| i.id.0 == clip)?;
        audio::FxChain::new(audio::active_effects(&it.effects))
    }

    /// Timeline + media pool in seconds, for the UI.
    pub fn snapshot(&self) -> String {
        let s = &self.session;
        let mut media = Vec::new();
        let mut bins = Vec::new();
        collect_items(&s.project, &s.project.root.children, &mut media, s, None, &mut bins);
        let mut seq = s.active_sequence().map(|q| seq_json(q)).unwrap_or(Value::Null);
        if let Some(q) = s.active_sequence() {
            let t = s.targeting();
            let name_of = |id: Option<filmcraft_engine::project::TrackId>| {
                id.and_then(|id| q.all_tracks().find(|tr| tr.id == id)).map(|tr| tr.id.0)
            };
            seq["videoTarget"] = json!(name_of(t.video_dest));
            seq["audioTarget"] = json!(name_of(t.audio_dest));
            seq["targeted"] = json!(t.targeted.iter().map(|i| i.0).collect::<Vec<_>>());
            // the transcript's words on the timeline, only when a caption track marks the spoken word
            if q.caption_tracks.iter().any(|t| t.name.contains(";klipp:word=")) {
                // (a word heard through two clips at once – one file on two tracks, or its streams reading one
                // transcript – is one word on screen)
                let mut seen = std::collections::HashSet::new();
                seq["words"] = json!(filmcraft_engine::transcript::sequence_words(s).iter()
                    .filter(|w| seen.insert((w.item, w.index, w.start, w.end)))
                    .map(|w| json!({"text": w.text, "start": secs(w.start), "end": secs(w.end)})).collect::<Vec<_>>());
            }
            // nested sequences that the clips point to (for playback, which flattens them)
            let mut nests = serde_json::Map::new();
            let mut todo: Vec<u64> = q.all_tracks().flat_map(|t| t.items.iter().map(|i| i.item.0)).collect();
            let mut depth = 0;
            while !todo.is_empty() && depth < 4 {
                let mut next = Vec::new();
                for id in todo {
                    let key = id.to_string();
                    if nests.contains_key(&key) { continue }
                    if let Some(n) = s.project.sequence(filmcraft_engine::project::ItemId(id)) {
                        next.extend(n.all_tracks().flat_map(|t| t.items.iter().map(|i| i.item.0)));
                        nests.insert(key, seq_json(n));
                    }
                }
                todo = next;
                depth += 1;
            }
            if !nests.is_empty() {
                seq["nests"] = Value::Object(nests);
            }
        }
        json!({
            "playhead": secs(s.playhead()),
            "fps": s.active_sequence().map(|q| q.settings.frame_rate.as_f64()).unwrap_or(25.0),
            "canUndo": !s.history.undo.is_empty(),
            "canRedo": !s.history.redo.is_empty(),
            "undoIds": self.undo_ids,
            "redoCount": s.history.redo.len(),
            "redoIds": self.redo_ids,
            "editSerial": self.edit_serial,
            "linkedSelection": s.state.linked_selection,
            "media": media,
            "bins": bins,
            "sequence": seq,
        })
        .to_string()
    }
}

impl Default for Bridge {
    fn default() -> Self {
        Self::new()
    }
}

fn num(v: f64) -> Value {
    if v.is_finite() { json!(v) } else { Value::Null }
}

/// The clip's properties (Effect Controls) – the value at the clip's start; Klipp sets no keyframes.
fn clip_json(c: &TrackItem) -> Value {
    use filmcraft_engine::project::ParamValue;
    let t0 = Tick::ZERO;
    let mut v = json!({
        "id": c.id.0,
        "item": c.item.0,
        "name": c.name,
        "start": secs(c.start),
        "duration": secs(c.duration),
        "sourceIn": secs(c.source_in),
        "speed": c.speed,
        "link": c.link,
        // compound clip (as in other editing programs): the clips are selected, moved and colored together in the app
        "group": c.group,
        "reverse": c.reverse,
        // disabled clip (as in other editing programs): stays in place but is not seen/heard
        "enabled": c.enabled,
        // freeze frame: the source time shown for the whole clip
        "hold": c.frame_hold.map(secs),
        // color label (as in other editing programs)
        "label": c.label.name(),
    });
    // audio clips of a file with several audio streams or channels: which stream (0 = the first) and which of its
    // channels the clip plays (empty = the first two) – the app's player picks them (engine/AudioChannels.kt)
    if c.audio_stream != 0 {
        v["audioStream"] = json!(c.audio_stream);
    }
    if !c.source_channels.is_empty() {
        v["sourceChannels"] = json!(c.source_channels);
    }
    if let Some(m) = c.effect("motion") {
        let pos = m.param("position").map(|p| p.vec2_at(t0));
        v["x"] = pos.map(|p| num(p.x)).unwrap_or(Value::Null);
        v["y"] = pos.map(|p| num(p.y)).unwrap_or(Value::Null);
        v["scale"] = num(m.f64_at("scale", t0));
        v["rotation"] = num(m.f64_at("rotation", t0));
    }
    if let Some(o) = c.effect("opacity") {
        v["opacity"] = num(o.f64_at("opacity", t0));
    }
    if let Some(a) = c.effect("volume") {
        v["levelDb"] = num(a.f64_at("level", t0));
    }
    // keyframes (Effect Controls): time as media time in ticks (exact, for engine commands) and timeline time in seconds
    let mut kf = serde_json::Map::new();
    for (eff, param, key) in [("motion", "position", "position"), ("motion", "scale", "scale"), ("motion", "rotation", "rotation"), ("opacity", "opacity", "opacity"), ("volume", "level", "level")] {
        let Some(prm) = c.effect(eff).and_then(|e| e.param(param)) else { continue };
        if prm.keyframes.is_empty() { continue }
        let list: Vec<Value> = prm.keyframes.iter().map(|k| {
            // the inverse of the engine's moving source time (effects animate through a frame hold; a reversed clip
            // counts down from its source out point)
            let sp = if c.speed.abs() > 1e-9 { c.speed.abs() } else { 1.0 };
            let tl = if c.reverse {
                secs(c.start) + (secs(c.source_in) + secs(c.duration) * sp - secs(k.time)) / sp
            } else {
                secs(c.start) + (secs(k.time) - secs(c.source_in)) / sp
            };
            let v = match &k.value {
                ParamValue::Float(f) => json!([num(*f)]),
                ParamValue::Vec2(p) => json!([num(p.x), num(p.y)]),
                _ => json!([]),
            };
            json!({"mt": k.time.0, "t": tl, "v": v, "interp": format!("{:?}", k.interp), "inInf": k.in_influence, "outInf": k.out_influence})
        }).collect();
        kf.insert(key.into(), Value::Array(list));
    }
    if !kf.is_empty() {
        v["kf"] = Value::Object(kf);
    }
    // audio effects with DSP (index = position in the clip's rack, for effects.setParam/remove)
    let afx = afx_json(&c.effects);
    if !afx.is_empty() {
        v["afx"] = Value::Array(afx);
    }
    if let Some(l) = c.graphic_layers().find(|e| e.effect == filmcraft_engine::project::graphic::TEXT_LAYER) {
        let text = match l.param("text").map(|p| &p.value) {
            Some(ParamValue::Text(t)) => t.clone(),
            _ => String::new(),
        };
        let color = match l.param("fill_color").map(|p| &p.value) {
            Some(ParamValue::Color(c)) => *c,
            _ => [1.0, 1.0, 1.0, 1.0],
        };
        let pos = l.vec2_at("position", t0);
        let name = match l.param("name").map(|p| &p.value) {
            Some(ParamValue::Text(t)) => t.clone(),
            _ => String::new(),
        };
        v["text"] = json!({"text": text, "size": l.f64_at("size", t0), "x": num(pos.x), "y": num(pos.y), "color": color, "name": name});
    }
    v
}

/// Audio effects with DSP as the snapshot's `afx` list: `i` = position in the rack (a clip's effects or a track's inserts).
fn afx_json(effects: &[filmcraft_engine::project::EffectInstance]) -> Vec<Value> {
    effects
        .iter()
        .enumerate()
        .filter(|(_, e)| !e.def().is_some_and(|d| d.intrinsic) && filmcraft_engine::render::audio_fx::supported(&e.effect))
        .map(|(i, e)| {
            let mut p = serde_json::Map::new();
            for (k, prm) in &e.params {
                let x = prm.keyframes.first().map(|k| &k.value).unwrap_or(&prm.value);
                if let Some(f) = x.as_f64() {
                    p.insert(k.clone(), num(f));
                }
            }
            json!({"i": i, "id": e.effect, "on": e.enabled, "p": p})
        })
        .collect()
}

/// The sequence's channel layout by the names `file.newSequence` takes as its `mix`.
fn mix_name(c: filmcraft_engine::project::AudioChannels) -> &'static str {
    use filmcraft_engine::project::AudioChannels;
    match c {
        AudioChannels::Mono => "Mono",
        AudioChannels::Stereo => "Stereo",
        AudioChannels::Surround51 => "5.1",
        AudioChannels::Adaptive => "Adaptive",
    }
}

fn seq_json(q: &Sequence) -> Value {
    let tracks = |ts: &Vec<filmcraft_engine::project::Track>| -> Value {
        ts.iter()
            .map(|t| {
                json!({
                    "id": t.id.0, "name": t.name, "locked": t.locked, "muted": t.muted, "solo": t.solo,
                    "enabled": t.enabled, "volumeDb": t.volume_db, "pan": t.pan,
                    "syncLock": t.sync_lock,
                    "autoMode": format!("{:?}", t.mixer.mode),
                    // volume automation (the track's keyframes, sequence time): [[s, dB], …]
                    "volKf": t.mixer.lanes.get("volume").map(|l| l.keyframes.iter().map(|k| json!([secs(k.time), num(k.value.as_f64().unwrap_or(0.0))])).collect::<Vec<_>>()).unwrap_or_default(),
                    // the track's own effects (the mixer's inserts), played after each clip's own
                    "afx": afx_json(&t.effects),
                    "clips": t.items.iter().map(clip_json).collect::<Vec<_>>(),
                    "transitions": t.transitions.iter().map(|x| json!({
                        "id": x.id.0, "effect": x.effect.effect, "start": secs(x.start), "duration": secs(x.duration),
                        "from": x.from.map(|c| c.0), "to": x.to.map(|c| c.0), "reverse": x.reverse,
                    })).collect::<Vec<_>>(),
                })
            })
            .collect()
    };
    json!({
        "width": q.settings.width,
        "height": q.settings.height,
        "sampleRate": q.settings.sample_rate,
        // the project's channel layout (the new-project dialog's Stereo/Mono, kept with the project): the app plays and
        // exports a Mono project as mono – the engine's own player plays every layout as stereo
        "mix": mix_name(q.settings.audio_master),
        "duration": secs(q.duration()),
        "markIn": q.mark_in.map(secs),
        "markOut": q.mark_out.map(secs),
        "markers": q.markers.iter().map(|m| json!({"id": m.id.0, "time": secs(m.start), "duration": secs(m.duration), "name": m.name, "color": format!("{:?}", m.color)})).collect::<Vec<_>>(),
        "video": tracks(&q.video_tracks),
        "audio": tracks(&q.audio_tracks),
        "captionTracks": q.caption_tracks.iter().map(|t| {
            let st = &t.style;
            let hex = |c: [u8; 4]| format!("#{:02x}{:02x}{:02x}{:02x}", c[0], c[1], c[2], c[3]);
            json!({"id": t.id.0, "name": t.name, "enabled": t.enabled, "count": t.captions.len(),
                // (a text cut – an extract – shortens and removes the captions of the unlocked, sync-locked caption tracks)
                "locked": t.locked, "syncLock": t.sync_lock,
                "captionIds": t.captions.iter().map(|c| c.id.0).collect::<Vec<_>>(),
                "style": {"font": st.font, "size": st.size, "color": hex(st.color), "background": st.background,
                    "backgroundColor": hex(st.background_color), "align": format!("{:?}", st.align).to_lowercase(),
                    "anchor": format!("{:?}", st.anchor).to_lowercase(), "margin": st.margin, "lineSpacing": st.line_spacing,
                    "outline": st.outline, "outlineColor": hex(st.outline_color)}})
        }).collect::<Vec<_>>(),
        // what shows in the program monitor: all enabled caption tracks (with the track, for the style)
        "captions": q.caption_tracks.iter().filter(|t| t.enabled).flat_map(|t| t.captions.iter().map(move |c| (t.id.0, c)))
            .map(|(tid, c)| json!({"id": c.id.0, "track": tid, "start": secs(c.start), "duration": secs(c.duration), "text": c.text}))
            .collect::<Vec<_>>(),
        // captions on disabled tracks: not shown, but drawn gray in the timeline (so the track can be turned back on)
        "hiddenCaptions": q.caption_tracks.iter().filter(|t| !t.enabled).flat_map(|t| t.captions.iter().map(move |c| (t.id.0, c)))
            .map(|(tid, c)| json!({"id": c.id.0, "track": tid, "start": secs(c.start), "duration": secs(c.duration), "text": c.text}))
            .collect::<Vec<_>>(),
    })
}

/// The media in the project panel, with the folder (bin) it is in (null = top level). The folders are collected in `bins`.
fn collect_items(p: &Project, entries: &[BinEntry], out: &mut Vec<Value>, s: &Session, bin: Option<u64>, bins: &mut Vec<Value>) {
    for e in entries {
        match e {
            BinEntry::Bin(b) => {
                bins.push(json!({"id": b.id.0, "name": b.name, "parent": bin}));
                collect_items(p, &b.children, out, s, Some(b.id.0), bins)
            }
            BinEntry::Item(id) => {
                if let Some(it) = p.items.get(id) {
                    let filmcraft_engine::project::ItemKind::Media(mc) = &it.kind else { continue };
                    let dur = filmcraft_engine::media_duration(p, &s.media, *id).map(secs);
                    let path = match &mc.media {
                        filmcraft_engine::project::MediaRef::File { path } => Some(path.clone()),
                        _ => None,
                    };
                    out.push(json!({
                        "id": id.0,
                        "name": it.name,
                        "path": path,
                        "duration": dur,
                        "hasVideo": mc.info.video.is_some(),
                        "width": mc.info.video.as_ref().map(|v| v.width),
                        "height": mc.info.video.as_ref().map(|v| v.height),
                        "fps": mc.info.video.as_ref().map(|v| v.frame_rate.as_f64()),
                        "codec": mc.info.video.as_ref().map(|v| v.codec.clone()),
                        "hasAudio": !mc.info.audio_streams.is_empty(),
                        // what the file is (the media panel's filter and list): movie, audio, still …
                        "kind": match mc.info.kind {
                            filmcraft_media::MediaKind::Movie => "movie",
                            filmcraft_media::MediaKind::AudioOnly => "audio",
                            filmcraft_media::MediaKind::Still => "still",
                            filmcraft_media::MediaKind::ImageSequence => "sequence",
                            filmcraft_media::MediaKind::Synthetic => "synthetic",
                        },
                        "container": mc.info.container,
                        "fileSize": mc.info.file_size,
                        "bitrate": mc.info.video.as_ref().and_then(|v| v.bitrate),
                        "audioCodec": mc.info.audio_streams.first().map(|a| a.codec.clone()),
                        "sampleRate": mc.info.audio_streams.first().map(|a| a.sample_rate),
                        "channels": mc.info.audio_streams.first().map(|a| a.channels),
                        "markIn": mc.mark_in.map(secs),
                        "markOut": mc.mark_out.map(secs),
                        "bin": bin,
                        "offline": mc.offline,
                        // words in the item's transcript (0 = none) – the media library shows which files have text
                        // (all of its sounds' transcripts: a camera file's second microphone too)
                        "words": p.all_transcripts().filter(|(i, _, _)| i == id).map(|(_, _, t)| t.words.len()).sum::<usize>(),
                    }));
                }
            }
        }
    }
}

// ---------------------------------------------------------------- JNI

mod jni_api {
    use super::Bridge;
    use jni::JNIEnv;
    use jni::objects::{JClass, JString};
    use jni::sys::{jlong, jstring};
    use std::panic::{AssertUnwindSafe, catch_unwind};

    fn get(env: &mut JNIEnv, s: &JString) -> String {
        env.get_string(s).map(|s| s.into()).unwrap_or_default()
    }

    /// The string as a Java string. If that fails, a fixed error response is tried; null only if even that fails
    /// (or if a Java exception is already pending – it is then thrown in Kotlin).
    pub(super) fn ret(env: &mut JNIEnv, s: String) -> jstring {
        if let Ok(j) = env.new_string(s) {
            return j.into_raw();
        }
        if env.exception_check().unwrap_or(true) {
            return std::ptr::null_mut();
        }
        env.new_string("{\"ok\":false,\"error\":\"JNI error: could not create the response\"}")
            .map(|j| j.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    /// Writes panic messages to logcat (tag "Klipp"); the default hook runs too.
    pub(super) fn install_panic_hook() {
        static ONCE: std::sync::Once = std::sync::Once::new();
        ONCE.call_once(|| {
            let prev = std::panic::take_hook();
            std::panic::set_hook(Box::new(move |info: &std::panic::PanicHookInfo<'_>| {
                log_panic(&info.to_string());
                prev(info);
            }));
        });
    }

    #[cfg(target_os = "android")]
    fn log_panic(msg: &str) {
        use std::ffi::{CString, c_char};
        #[link(name = "log")]
        unsafe extern "C" {
            fn __android_log_write(prio: i32, tag: *const c_char, text: *const c_char) -> i32;
        }
        let text = CString::new(msg.replace('\0', " ")).unwrap_or_default();
        // 6 = ANDROID_LOG_ERROR
        // SAFETY: both pointers are valid, NUL-terminated C strings for the duration of the call.
        unsafe {
            __android_log_write(6, c"Klipp".as_ptr(), text.as_ptr());
        }
    }

    #[cfg(not(target_os = "android"))]
    fn log_panic(msg: &str) {
        eprintln!("klipp-bridge: {msg}");
    }

    /// 0 = the engine could not be created.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeNew(_env: JNIEnv, _c: JClass) -> jlong {
        install_panic_hook();
        catch_unwind(|| Box::into_raw(Box::new(Bridge::new())) as jlong).unwrap_or(0)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFree(_env: JNIEnv, _c: JClass, h: jlong) {
        if h == 0 {
            return;
        }
        // SAFETY: h comes from nativeNew and is freed only once (Kotlin zeroes the handle).
        let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(h as *mut Bridge) })));
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeExecute<'a>(
        mut env: JNIEnv<'a>,
        _c: JClass<'a>,
        h: jlong,
        id: JString<'a>,
        params: JString<'a>,
    ) -> jstring {
        let out = catch_unwind(AssertUnwindSafe(|| {
            if h == 0 {
                return serde_json::json!({"ok": false, "error": "the engine is closed"}).to_string();
            }
            // SAFETY: the handle lives as long as the Engine object in Kotlin; calls come from one thread at a time.
            let b = unsafe { &mut *(h as *mut Bridge) };
            let id = get(&mut env, &id);
            let params = get(&mut env, &params);
            b.execute(&id, &params)
        }))
        .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"the engine crashed\"}".to_string());
        ret(&mut env, out)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeSnapshot<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, h: jlong) -> jstring {
        let out = if h == 0 {
            "{\"error\":\"the engine is closed\"}".to_string()
        } else {
            // SAFETY: see nativeExecute.
            let b = unsafe { &*(h as *mut Bridge) };
            catch_unwind(AssertUnwindSafe(|| b.snapshot())).unwrap_or_else(|_| "{\"error\":\"snapshot crashed\"}".to_string())
        };
        ret(&mut env, out)
    }
}

// ---------------------------------------------------------------- JNI: audio

mod jni_audio {
    use super::audio;
    use jni::JNIEnv;
    use jni::objects::{JClass, JFloatArray, JString};
    use jni::sys::{jboolean, jdouble, jint, jlong, jstring};

    fn string(env: &mut JNIEnv, s: &JString) -> String {
        env.get_string(s).map(|s| s.into()).unwrap_or_default()
    }

    /// Renders a rack prefix (`json`, the snapshot's `afx` form) over raw 16-bit PCM into a 16-bit WAV file.
    /// null = done, otherwise the error. Progress under `job`: nativeAfxProgress.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeAfxRender<'a>(
        mut env: JNIEnv<'a>, _c: JClass<'a>, json: JString<'a>, raw: JString<'a>, rate: jint, channels: jint, out: JString<'a>, job: jlong,
    ) -> jstring {
        super::jni_api::install_panic_hook();
        let (j, r, o) = (string(&mut env, &json), string(&mut env, &raw), string(&mut env, &out));
        let res = std::panic::catch_unwind(|| {
            let v: serde_json::Value = serde_json::from_str(&j).map_err(|e| e.to_string())?;
            super::offline::render_raw(&v, &r, rate.max(1) as u32, channels.max(1) as usize, &o, job)
        })
        .unwrap_or_else(|_| Err("crashed".into()));
        super::offline::forget(job);
        match res {
            Ok(()) => std::ptr::null_mut(),
            Err(e) => env.new_string(e).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut()),
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeAfxProgress(_env: JNIEnv, _c: JClass, job: jlong) -> jni::sys::jfloat {
        super::offline::progress_of(job)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeAfxVersion(_env: JNIEnv, _c: JClass) -> jint {
        super::offline::VERSION as jint
    }

    /// An effect chain from the snapshot's `afx` list (JSON). 0 = no effects.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxNew<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, json: JString<'a>) -> jlong {
        super::jni_api::install_panic_hook();
        let s = string(&mut env, &json);
        std::panic::catch_unwind(|| {
            let v: serde_json::Value = serde_json::from_str(&s).ok()?;
            audio::FxChain::from_json(&v).map(audio::chain_new)
        })
        .ok()
        .flatten()
        .unwrap_or(0) as jlong
    }

    /// A continuous chain (F68): like nativeFxNew, but an effect that learns warms up on a fixed hold of first frames,
    /// so the output doesn't depend on the calls' block sizes. Never reset between pieces by its user.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxNewContinuous<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, json: JString<'a>) -> jlong {
        super::jni_api::install_panic_hook();
        let s = string(&mut env, &json);
        // strict: every effect asked for, or no chain (0) – never a chain with some of them left out
        std::panic::catch_unwind(|| {
            let v: serde_json::Value = serde_json::from_str(&s).ok()?;
            audio::FxChain::from_json_strict(&v).ok().map(|c| audio::chain_new(c.continuous()))
        })
        .ok()
        .flatten()
        .unwrap_or(0) as jlong
    }

    /// How many of the chain's effects couldn't be built at `rate` (configures it); -1 for an unknown chain.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxMissing(_env: JNIEnv, _c: JClass, fx: jlong, rate: jint) -> jint {
        let Some(c) = audio::chain_get(fx as u64) else { return -1 };
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| c.lock().unwrap_or_else(|e| e.into_inner()).missing_at(rate.max(1) as u32) as jint)).unwrap_or(-1)
    }

    /// A parameter's value in the chain (rack index `index`); NaN if there is no such effect or parameter.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxGet<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, fx: jlong, index: jint, param: JString<'a>) -> jdouble {
        let p = string(&mut env, &param);
        let Some(c) = audio::chain_get(fx as u64) else { return f64::NAN };
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            c.lock().unwrap_or_else(|e| e.into_inner()).get_param(index.max(0) as usize, &p).unwrap_or(f64::NAN)
        }))
        .unwrap_or(f64::NAN)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxFree(_env: JNIEnv, _c: JClass, fx: jlong) {
        let _ = std::panic::catch_unwind(|| audio::chain_free(fx as u64));
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxCount(_env: JNIEnv, _c: JClass) -> jint {
        audio::chain_count() as jint
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxSet<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, fx: jlong, index: jint, param: JString<'a>, value: jdouble) -> jboolean {
        let p = string(&mut env, &param);
        let Some(c) = audio::chain_get(fx as u64) else { return 0 };
        // the new DSP is built without the lock (the audio thread must not wait for it); the lock is taken only to read/swap in
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let index = index as usize;
            let Some((pos, inst, rate)) = c.lock().unwrap_or_else(|e| e.into_inner()).prepare_param(index, &p, value) else {
                return false;
            };
            let fresh = audio::FxChain::configure_inst(&inst, rate);
            c.lock().unwrap_or_else(|e| e.into_inner()).apply_param(pos, index, &p, value, fresh, rate)
        }))
        .unwrap_or(false) as jboolean
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxLatency(_env: JNIEnv, _c: JClass, fx: jlong, rate: jint) -> jint {
        let Some(c) = audio::chain_get(fx as u64) else { return 0 };
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| c.lock().unwrap_or_else(|e| e.into_inner()).latency_at(rate.max(1) as u32))).unwrap_or(0) as jint
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxReset(_env: JNIEnv, _c: JClass, fx: jlong) {
        let _ = std::panic::catch_unwind(|| {
            if let Some(c) = audio::chain_get(fx as u64) {
                // a chain that crashed mid-processing is reset and becomes usable again
                c.lock().unwrap_or_else(|e| e.into_inner()).reset();
                c.clear_poison();
            }
        });
    }

    /// Processes `len` interleaved floats (`channels` channels) in place.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxProcess<'a>(env: JNIEnv<'a>, _c: JClass<'a>, fx: jlong, data: JFloatArray<'a>, len: jint, channels: jint, rate: jint) {
        let Some(c) = audio::chain_get(fx as u64) else { return };
        let n = len.max(0) as usize;
        let mut buf = vec![0f32; n];
        if env.get_float_array_region(&data, 0, &mut buf).is_err() {
            return;
        }
        // a poisoned chain (panic mid-processing) is skipped until nativeFxReset
        let ok = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| match c.lock() {
            Ok(mut g) => {
                g.process(&mut buf, channels.max(1) as usize, rate.max(1) as u32);
                true
            }
            Err(_) => false,
        }));
        if ok.unwrap_or(false) {
            let _ = env.set_float_array_region(&data, 0, &buf);
        }
    }

    /// Like nativeFxProcess, but directly in a direct ByteBuffer (PCM 16-bit or float) without copies via
    /// Java arrays – the audio thread avoids two copies and a per-sample loop in Kotlin.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxProcessDirect<'a>(
        env: JNIEnv<'a>, _c: JClass<'a>, fx: jlong, buf: jni::objects::JByteBuffer<'a>, offset: jint, frames: jint, channels: jint, float: jboolean, rate: jint,
    ) -> jboolean {
        let Some(c) = audio::chain_get(fx as u64) else { return 0 };
        let Ok(ptr) = env.get_direct_buffer_address(&buf) else { return 0 };
        let Ok(cap) = env.get_direct_buffer_capacity(&buf) else { return 0 };
        if ptr.is_null() || offset < 0 || frames < 0 || channels < 0 {
            return 0;
        }
        let ch = (channels as usize).max(1);
        let bps: usize = if float != 0 { 4 } else { 2 };
        let off = offset as usize;
        let Some(n) = (frames as usize).checked_mul(ch) else { return 0 };
        let Some(end) = n.checked_mul(bps).and_then(|len| off.checked_add(len)) else { return 0 };
        if end > cap {
            return 0;
        }
        // SAFETY: the address and capacity come from the JVM; the region lies within the buffer (checked above),
        // and the buffer is not used by anyone else during the call (the audio processor waits for the result).
        let bytes = unsafe { std::slice::from_raw_parts_mut(ptr.add(off), n * bps) };
        thread_local! { static TMP: std::cell::RefCell<Vec<f32>> = const { std::cell::RefCell::new(Vec::new()) }; }
        let ok = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            TMP.with(|t| {
                let mut v = t.borrow_mut();
                v.resize(n, 0.0);
                if bps == 4 {
                    for (i, x) in v.iter_mut().enumerate() { *x = f32::from_ne_bytes([bytes[i * 4], bytes[i * 4 + 1], bytes[i * 4 + 2], bytes[i * 4 + 3]]); }
                } else {
                    for (i, x) in v.iter_mut().enumerate() { *x = i16::from_ne_bytes([bytes[i * 2], bytes[i * 2 + 1]]) as f32 / 32768.0; }
                }
                // a poisoned chain (panic mid-processing) is skipped until nativeFxReset
                let Ok(mut g) = c.lock() else { return false };
                g.process(&mut v, ch, rate.max(1) as u32);
                drop(g);
                if bps == 4 {
                    for (i, x) in v.iter().enumerate() { bytes[i * 4..i * 4 + 4].copy_from_slice(&x.to_ne_bytes()); }
                } else {
                    for (i, x) in v.iter().enumerate() { bytes[i * 2..i * 2 + 2].copy_from_slice(&((x * 32768.0).round().clamp(-32768.0, 32767.0) as i16).to_ne_bytes()); }
                }
                true
            })
        }));
        ok.unwrap_or(false) as jboolean
    }

    /// Curve for a graphical effect editor (see `audio::curve`). null if the effect has none.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFxCurve<'a>(
        mut env: JNIEnv<'a>, _c: JClass<'a>, json: JString<'a>, kind: JString<'a>, xs: jni::objects::JDoubleArray<'a>,
    ) -> jni::sys::jdoubleArray {
        let j = string(&mut env, &json);
        let k = string(&mut env, &kind);
        let n = env.get_array_length(&xs).unwrap_or(0).max(0) as usize;
        let mut v = vec![0f64; n];
        if env.get_double_array_region(&xs, 0, &mut v).is_err() {
            return std::ptr::null_mut();
        }
        let out = std::panic::catch_unwind(|| serde_json::from_str::<serde_json::Value>(&j).ok().and_then(|e| audio::curve(&e, &k, &v))).ok().flatten();
        let Some(out) = out else { return std::ptr::null_mut() };
        let Ok(arr) = env.new_double_array(out.len() as i32) else { return std::ptr::null_mut() };
        if env.set_double_array_region(&arr, 0, &out).is_err() {
            return std::ptr::null_mut();
        }
        arr.into_raw()
    }

    /// Loudness of a WAV file: `{"lufs":…, "truePeak":…, "lra":…}` or `{"error":…}`.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeMeasureWav<'a>(mut env: JNIEnv<'a>, _c: JClass<'a>, path: JString<'a>) -> jstring {
        let p = string(&mut env, &path);
        let out = match std::panic::catch_unwind(|| audio::measure_wav(&p)) {
            Ok(Ok((i, tp, lra))) => serde_json::json!({"lufs": super::num(i), "truePeak": super::num(tp), "lra": super::num(lra)}),
            Ok(Err(e)) => serde_json::json!({"error": e}),
            Err(_) => serde_json::json!({"error": "the measurement crashed"}),
        };
        super::jni_api::ret(&mut env, out.to_string())
    }
}

// ---------------------------------------------------------------- JNI: Power Window tracking

mod jni_track {
    use super::track::{Roi, Tracker};
    use jni::JNIEnv;
    use jni::objects::{JByteBuffer, JClass};
    use jni::sys::{jboolean, jfloat, jfloatArray, jint, jlong};
    use std::panic::{AssertUnwindSafe, catch_unwind};

    /// Tracker that works in `w`×`h` (the luma plane is scaled down to that). 0 = invalid size or error.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeTrackNew(_env: JNIEnv, _c: JClass, w: jint, h: jint) -> jlong {
        super::jni_api::install_panic_hook();
        if !(16..=4096).contains(&w) || !(16..=4096).contains(&h) {
            return 0;
        }
        catch_unwind(|| Box::into_raw(Box::new(Tracker::new(w as usize, h as usize))) as jlong).unwrap_or(0)
    }

    /// Point cloud density (1 = normal … 4): set before the first frame.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeTrackDensity(_env: JNIEnv, _c: JClass, h: jlong, d: jfloat) {
        if h == 0 {
            return;
        }
        // SAFETY: h comes from nativeTrackNew and is alive (Kotlin frees it only once, after the last use).
        let _ = catch_unwind(AssertUnwindSafe(|| unsafe { &mut *(h as *mut Tracker) }.set_density(d)));
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeTrackFree(_env: JNIEnv, _c: JClass, h: jlong) {
        if h == 0 {
            return;
        }
        // SAFETY: h comes from nativeTrackNew and is freed only once (Kotlin zeroes the handle).
        let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(h as *mut Tracker) })));
    }

    /// Loads a luma plane (direct ByteBuffer from a MediaCodec Image) and tracks: `reset` = start over with the window
    /// (cx, cy, rx, ry normalized, shape 1 = ellipse, 2 = rectangle), otherwise one step (the window is ignored).
    /// Response `[dx, dy, scale, rotation, quality, points, x0, y0, x1, y1, …]` (the tracked points, normalized);
    /// null on invalid arguments or error.
    #[unsafe(no_mangle)]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeTrackFrame<'a>(
        env: JNIEnv<'a>, _c: JClass<'a>, h: jlong, buf: JByteBuffer<'a>, offset: jint, row_stride: jint, pixel_stride: jint, src_w: jint, src_h: jint,
        reset: jboolean, cx: jfloat, cy: jfloat, rx: jfloat, ry: jfloat, shape: jint,
    ) -> jfloatArray {
        let null = std::ptr::null_mut();
        if h == 0 || offset < 0 || row_stride <= 0 || pixel_stride <= 0 || src_w <= 0 || src_h <= 0 {
            return null;
        }
        let Ok(ptr) = env.get_direct_buffer_address(&buf) else { return null };
        let Ok(cap) = env.get_direct_buffer_capacity(&buf) else { return null };
        if ptr.is_null() {
            return null;
        }
        let (off, rs, ps, sw, sh) = (offset as usize, row_stride as usize, pixel_stride as usize, src_w as usize, src_h as usize);
        // last byte read: offset + (srcH−1)·rowStride + (srcW−1)·pixelStride < capacity
        let last = (sh - 1).checked_mul(rs).and_then(|a| (sw - 1).checked_mul(ps).and_then(|b| a.checked_add(b))).and_then(|a| a.checked_add(off));
        let Some(last) = last.filter(|&l| l < cap) else { return null };
        // SAFETY: the address and capacity come from the JVM and the region [off, last] lies within the buffer (checked
        // above); the buffer is not written during the call (the Image is held open until the result has come back).
        let bytes = unsafe { std::slice::from_raw_parts(ptr.add(off) as *const u8, last + 1 - off) };
        let out = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: the handle lives as long as the tracker in Kotlin; calls come from one thread at a time.
            let t = unsafe { &mut *(h as *mut Tracker) };
            t.load(bytes, rs, ps, sw, sh);
            let r = if reset != 0 { t.reset(Roi { cx, cy, rx, ry, shape }) } else { t.step() };
            let mut v = vec![r.dx, r.dy, r.scale, r.rotation, r.quality, r.points as f32];
            // then the points (x, y normalized) – to show the point cloud
            if t.is_active() {
                t.points_norm(&mut v);
            }
            v
        }));
        let Ok(out) = out else { return null };
        let Ok(arr) = env.new_float_array(out.len() as i32) else { return null };
        if env.set_float_array_region(&arr, 0, &out).is_err() {
            return null;
        }
        arr.into_raw()
    }

    /// Face following (see face.rs): a tracker for a `w`×`h` work image of frames stored turned `rotation` degrees.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFaceNew(_env: JNIEnv, _c: JClass, w: jint, h: jint, rotation: jint) -> jlong {
        super::jni_api::install_panic_hook();
        if !(16..=4096).contains(&w) || !(16..=4096).contains(&h) {
            return 0;
        }
        catch_unwind(|| Box::into_raw(Box::new(super::face::FaceTracker::new(w as usize, h as usize, rotation))) as jlong).unwrap_or(0)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFaceFree(_env: JNIEnv, _c: JClass, h: jlong) {
        if h == 0 {
            return;
        }
        // SAFETY: h comes from nativeFaceNew and is freed only once (Kotlin zeroes the handle).
        let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(h as *mut super::face::FaceTracker) })));
    }

    /// As nativeTrackFrame, for faces: `reset` picks the face under the window (cx, cy, rx, ry in buffer orientation).
    /// Response `[dx, dy, scale, rotation, quality, 5, landmarks…]` in DISPLAY orientation; quality 0 = face not found.
    #[unsafe(no_mangle)]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFaceFrame<'a>(
        env: JNIEnv<'a>, _c: JClass<'a>, h: jlong, buf: JByteBuffer<'a>, offset: jint, row_stride: jint, pixel_stride: jint, src_w: jint, src_h: jint,
        reset: jboolean, cx: jfloat, cy: jfloat, rx: jfloat, ry: jfloat,
    ) -> jfloatArray {
        let null = std::ptr::null_mut();
        if h == 0 || offset < 0 || row_stride <= 0 || pixel_stride <= 0 || src_w <= 0 || src_h <= 0 {
            return null;
        }
        let Ok(ptr) = env.get_direct_buffer_address(&buf) else { return null };
        let Ok(cap) = env.get_direct_buffer_capacity(&buf) else { return null };
        if ptr.is_null() {
            return null;
        }
        let (off, rs, ps, sw, sh) = (offset as usize, row_stride as usize, pixel_stride as usize, src_w as usize, src_h as usize);
        let last = (sh - 1).checked_mul(rs).and_then(|a| (sw - 1).checked_mul(ps).and_then(|b| a.checked_add(b))).and_then(|a| a.checked_add(off));
        let Some(last) = last.filter(|&l| l < cap) else { return null };
        // SAFETY: as in nativeTrackFrame – the region lies within the buffer and is not written during the call.
        let bytes = unsafe { std::slice::from_raw_parts(ptr.add(off) as *const u8, last + 1 - off) };
        let out = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: the handle lives as long as the tracker in Kotlin; calls come from one thread at a time.
            let t = unsafe { &mut *(h as *mut super::face::FaceTracker) };
            t.load(bytes, rs, ps, sw, sh);
            if reset != 0 { t.reset(cx, cy, rx, ry) } else { t.step() }
        }));
        let Ok(out) = out else { return null };
        let Ok(arr) = env.new_float_array(out.len() as i32) else { return null };
        if env.set_float_array_region(&arr, 0, &out).is_err() {
            return null;
        }
        arr.into_raw()
    }

    /// Dense optical flow (flow.rs) for motion blur: an estimator for a `w`×`h` work image.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFlowNew(_env: JNIEnv, _c: JClass, w: jint, h: jint) -> jlong {
        super::jni_api::install_panic_hook();
        if !(16..=4096).contains(&w) || !(16..=4096).contains(&h) {
            return 0;
        }
        catch_unwind(|| Box::into_raw(Box::new(super::flow::Flow::new(w as usize, h as usize))) as jlong).unwrap_or(0)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFlowFree(_env: JNIEnv, _c: JClass, h: jlong) {
        if h == 0 {
            return;
        }
        // SAFETY: h comes from nativeFlowNew and is freed only once (Kotlin zeroes the handle).
        let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(h as *mut super::flow::Flow) })));
    }

    /// Loads a luma plane; the response is the PREVIOUS frame's velocity on the flow grid (`[gw, gh, dx, dy, …]`, px per
    /// frame at the work size, buffer orientation), an empty array after the first frame, null on invalid arguments.
    #[unsafe(no_mangle)]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFlowFrame<'a>(
        env: JNIEnv<'a>, _c: JClass<'a>, h: jlong, buf: JByteBuffer<'a>, offset: jint, row_stride: jint, pixel_stride: jint, src_w: jint, src_h: jint,
    ) -> jfloatArray {
        let null = std::ptr::null_mut();
        if h == 0 || offset < 0 || row_stride <= 0 || pixel_stride <= 0 || src_w <= 0 || src_h <= 0 {
            return null;
        }
        let Ok(ptr) = env.get_direct_buffer_address(&buf) else { return null };
        let Ok(cap) = env.get_direct_buffer_capacity(&buf) else { return null };
        if ptr.is_null() {
            return null;
        }
        let (off, rs, ps, sw, sh) = (offset as usize, row_stride as usize, pixel_stride as usize, src_w as usize, src_h as usize);
        let last = (sh - 1).checked_mul(rs).and_then(|a| (sw - 1).checked_mul(ps).and_then(|b| a.checked_add(b))).and_then(|a| a.checked_add(off));
        let Some(last) = last.filter(|&l| l < cap) else { return null };
        // SAFETY: as in nativeTrackFrame – the region lies within the buffer and is not written during the call.
        let bytes = unsafe { std::slice::from_raw_parts(ptr.add(off) as *const u8, last + 1 - off) };
        let out = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: the handle lives as long as the estimator in Kotlin; calls come from one thread at a time.
            let f = unsafe { &mut *(h as *mut super::flow::Flow) };
            if !f.load(bytes, rs, ps, sw, sh) {
                return None;
            }
            let (gw, gh) = f.grid();
            Some(f.step().map(|g| [gw as f32, gh as f32].into_iter().chain(g).collect::<Vec<f32>>()).unwrap_or_default())
        }));
        let Ok(Some(out)) = out else { return null };
        let Ok(arr) = env.new_float_array(out.len() as i32) else { return null };
        if env.set_float_array_region(&arr, 0, &out).is_err() {
            return null;
        }
        arr.into_raw()
    }

    /// The last frame's velocity (as nativeFlowFrame's response), after the last frame; null if there is none.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeFlowFinish<'a>(env: JNIEnv<'a>, _c: JClass<'a>, h: jlong) -> jfloatArray {
        let null = std::ptr::null_mut();
        if h == 0 {
            return null;
        }
        let out = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: as in nativeFlowFrame.
            let f = unsafe { &mut *(h as *mut super::flow::Flow) };
            let (gw, gh) = f.grid();
            f.finish().map(|g| [gw as f32, gh as f32].into_iter().chain(g).collect::<Vec<f32>>())
        }));
        let Ok(Some(out)) = out else { return null };
        let Ok(arr) = env.new_float_array(out.len() as i32) else { return null };
        if env.set_float_array_region(&arr, 0, &out).is_err() {
            return null;
        }
        arr.into_raw()
    }

    /// Stabilization: loads a luma plane and estimates the whole frame's motion since the previous frame. Response `[a, b, tx, ty,
    /// quality, points]` (similarity transform in working pixels), empty array if no estimate (first frame, too little
    /// structure), null on invalid arguments.
    #[unsafe(no_mangle)]
    #[allow(clippy::too_many_arguments)]
    pub extern "system" fn Java_se_gendut_klipp_engine_Engine_nativeMotionFrame<'a>(
        env: JNIEnv<'a>, _c: JClass<'a>, h: jlong, buf: JByteBuffer<'a>, offset: jint, row_stride: jint, pixel_stride: jint, src_w: jint, src_h: jint,
    ) -> jfloatArray {
        let null = std::ptr::null_mut();
        if h == 0 || offset < 0 || row_stride <= 0 || pixel_stride <= 0 || src_w <= 0 || src_h <= 0 {
            return null;
        }
        let Ok(ptr) = env.get_direct_buffer_address(&buf) else { return null };
        let Ok(cap) = env.get_direct_buffer_capacity(&buf) else { return null };
        if ptr.is_null() {
            return null;
        }
        let (off, rs, ps, sw, sh) = (offset as usize, row_stride as usize, pixel_stride as usize, src_w as usize, src_h as usize);
        let last = (sh - 1).checked_mul(rs).and_then(|a| (sw - 1).checked_mul(ps).and_then(|b| a.checked_add(b))).and_then(|a| a.checked_add(off));
        let Some(last) = last.filter(|&l| l < cap) else { return null };
        // SAFETY: as in nativeTrackFrame – the region lies within the buffer and is not written during the call.
        let bytes = unsafe { std::slice::from_raw_parts(ptr.add(off) as *const u8, last + 1 - off) };
        let out = catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: the handle lives as long as the estimator in Kotlin; calls come from one thread at a time.
            let t = unsafe { &mut *(h as *mut Tracker) };
            t.load(bytes, rs, ps, sw, sh);
            t.global_step().map(|r| r.to_vec()).unwrap_or_default()
        }));
        let Ok(out) = out else { return null };
        let Ok(arr) = env.new_float_array(out.len() as i32) else { return null };
        if env.set_float_array_region(&arr, 0, &out).is_err() {
            return null;
        }
        arr.into_raw()
    }
}

#[cfg(test)]
mod tests;
#[cfg(test)]
mod transcript_tests;
