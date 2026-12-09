//! A15-F27: the sequence transcript keeps every source's words where clips on several audio tracks play at once.
//!
//! The engine's word list let the top track claim a time range and dropped the words of every other source under it:
//! the music's sung words hid the dialogue, one speaker hid the other, and the second microphone of a camera file (its
//! other audio stream) had no words of its own. These tests drive the bridge only through its JSON commands, as the
//! app does (they need `KLIPP_TEST_MEDIA` with klipp_a.mp4, klipp_b.mp4, klipp_c.mp4 and three.mov – see tests.rs).

use super::*;

fn media(name: &str) -> String {
    let dir = std::env::var("KLIPP_TEST_MEDIA").expect("set KLIPP_TEST_MEDIA to the folder with the test clips");
    format!("{dir}/{name}")
}

fn ok(b: &mut Bridge, id: &str, p: Value) -> Value {
    let r: Value = serde_json::from_str(&b.execute(id, &p.to_string())).unwrap();
    assert_eq!(r["ok"], true, "{id} {p}: {r}");
    r["result"].clone()
}

fn snap(b: &Bridge) -> Value {
    serde_json::from_str(&b.snapshot()).unwrap()
}

fn tick(s: f64) -> i64 {
    (s * filmcraft_engine::time::TICKS_PER_SECOND as f64).round() as i64
}

fn secs_of(v: &Value) -> f64 {
    v.as_i64().unwrap() as f64 / filmcraft_engine::time::TICKS_PER_SECOND as f64
}

/// A transcript for `item` (with `stream`: of that audio stream, as the app stores it since F27).
fn set_words(b: &mut Bridge, item: u64, stream: Option<u64>, words: &[(&str, f64, f64)]) {
    let w: Vec<Value> = words.iter().map(|(t, a, e)| json!({"text": t, "start": tick(*a), "end": tick(*e)})).collect();
    let mut p = json!({"item": item, "transcript": {"language": "en", "source": "whisper", "speakers": [], "words": w}});
    if let Some(s) = stream {
        p["stream"] = json!(s);
    }
    ok(b, "transcript.set", p);
}

fn inspect(b: &mut Bridge) -> Vec<Value> {
    ok(b, "transcript.inspect", json!({}))["words"].as_array().unwrap().clone()
}

/// The words heard on audio track `track` (index), as text.
fn texts_on(words: &[Value], track: u64) -> Vec<String> {
    words.iter().filter(|w| w["track"].as_u64() == Some(track)).map(|w| w["text"].as_str().unwrap().to_string()).collect()
}

/// (track, text, index) of every word – a word's identity in these tests.
fn ids(words: &[Value]) -> std::collections::BTreeSet<(u64, String, u64)> {
    words.iter().map(|w| (w["track"].as_u64().unwrap_or(99), w["text"].as_str().unwrap().to_string(), w["index"].as_u64().unwrap_or(99))).collect()
}

/// The clips on audio track `track`: (id, start s, end s).
fn clips_on(b: &Bridge, track: usize) -> Vec<(u64, f64, f64)> {
    let s = snap(b);
    s["sequence"]["audio"][track]["clips"].as_array().map(|a| a.iter().map(|c| {
        let st = c["start"].as_f64().unwrap();
        (c["id"].as_u64().unwrap(), st, st + c["duration"].as_f64().unwrap())
    }).collect()).unwrap_or_default()
}

/// Three files' sound, audio only, on A1–A3 from 0 s (25 fps): (music, first speaker, second speaker) items.
fn three_sources(b: &mut Bridge) -> (u64, u64, u64) {
    ok(b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("klipp_b.mp4"), media("klipp_c.mp4")]}));
    ok(b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let s = snap(b);
    let have = s["sequence"]["audio"].as_array().map(|a| a.len()).unwrap_or(0);
    if have < 3 {
        ok(b, "sequence.addTracks", json!({"video": 0, "audio": 3 - have, "audioAfter": "last"}));
    }
    let items: Vec<(u64, String)> = s["media"].as_array().unwrap().iter().map(|m| (m["id"].as_u64().unwrap(), m["name"].as_str().unwrap_or("").to_string())).collect();
    let find = |n: &str| items.iter().find(|(_, name)| name.contains(n)).unwrap().0;
    let (music, one, two) = (find("klipp_a"), find("klipp_b"), find("klipp_c"));
    for (item, track) in [(music, "A1"), (one, "A2"), (two, "A3")] {
        ok(b, "timeline.place", json!({"item": item, "track": track, "seconds": 0.0, "insert": false, "video": false}));
    }
    for t in 0..3 {
        assert_eq!(clips_on(b, t).len(), 1, "a clip on A{}", t + 1);
    }
    (music, one, two)
}

/// Music with sung words on A1 and two speakers on A2 and A3, all at once: every source keeps its words, each word with
/// the clip, track, media item and stream it is heard in; words of three sources at the very same times are all there,
/// in track order.
#[test]
fn f27_overlapping_sources_all_keep_their_words() {
    let mut b = Bridge::new();
    let (music, one, two) = three_sources(&mut b);
    set_words(&mut b, music, None, &[("la", 1.0, 1.4), ("la", 1.5, 1.9), ("love", 6.0, 6.8)]);
    set_words(&mut b, one, None, &[("Hello", 1.0, 1.4), ("there", 2.0, 2.4), ("friend.", 3.0, 3.5)]);
    set_words(&mut b, two, None, &[("Goodbye", 1.0, 1.4), ("now", 2.6, 2.9), ("pal.", 6.2, 6.6)]);
    let w = inspect(&mut b);
    assert_eq!(w.len(), 9, "every source's words: {w:?}");
    assert_eq!(texts_on(&w, 0), ["la", "la", "love"]);
    assert_eq!(texts_on(&w, 1), ["Hello", "there", "friend."]);
    assert_eq!(texts_on(&w, 2), ["Goodbye", "now", "pal."]);
    let s = snap(&b);
    for x in &w {
        let t = x["track"].as_u64().expect("the word's audio track") as usize;
        let track = &s["sequence"]["audio"][t];
        assert_eq!(x["trackId"], track["id"], "{x}");
        let clip = track["clips"].as_array().unwrap().iter().find(|c| c["id"] == x["clip"]).unwrap_or_else(|| panic!("the word's clip is on its track: {x}"));
        assert_eq!(x["item"], clip["item"], "{x}");
        assert_eq!(x["stream"], 0, "{x}");
        assert_eq!(x["channels"], json!([]), "{x}");
        assert_eq!(x["reversed"], false, "{x}");
        assert!(x["index"].is_u64(), "{x}");
    }
    // three words start at 1.0 s: all listed, in track order (the list is sorted by time, then track)
    let at1: Vec<(u64, &str)> = w.iter().filter(|x| x["start"] == tick(1.0)).map(|x| (x["track"].as_u64().unwrap(), x["text"].as_str().unwrap())).collect();
    assert_eq!(at1, [(0, "la"), (1, "Hello"), (2, "Goodbye")]);
    let starts: Vec<i64> = w.iter().map(|x| x["start"].as_i64().unwrap()).collect();
    assert!(starts.windows(2).all(|p| p[0] <= p[1]), "time order: {starts:?}");
}

/// A word selection names its words by identity (clip + index in the clip's transcript), not by time: of two words that
/// start together the one picked sets the range. The cut is what the transcript view says before it: the words' range,
/// widened to whole frames, is ripple-deleted on the tracks that are cut (here A2 and A3; A1 is locked), so every word on
/// those tracks whose middle lies in the range goes – the other speaker's too – and the locked track keeps its words.
/// Undo brings all of them back, Redo cuts the same again.
#[test]
fn f27_a_text_cut_by_word_identity_removes_what_the_view_says() {
    let mut b = Bridge::new();
    let (music, one, two) = three_sources(&mut b);
    set_words(&mut b, music, None, &[("la", 1.0, 1.2), ("love", 6.0, 6.8)]);
    // "Hello" and "Goodbye" start together; "Goodbye" is longer (and ends between frames)
    set_words(&mut b, one, None, &[("Hello", 1.0, 1.4), ("there", 2.0, 2.4), ("friend.", 3.0, 3.5)]);
    set_words(&mut b, two, None, &[("Goodbye", 1.0, 1.79), ("now", 2.6, 2.9), ("pal.", 6.2, 6.6)]);
    ok(&mut b, "timeline.setTrack", json!({"track": "A1", "locked": true}));
    let before = inspect(&mut b);
    let goodbye = before.iter().find(|w| w["text"] == "Goodbye").unwrap().clone();
    let d0 = snap(&b)["sequence"]["duration"].as_f64().unwrap();
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": goodbye["clip"], "index": goodbye["index"]}]}));
    // the range: 1.0 s to 1.79 s widened to whole frames (25 fps) = 1.0–1.8 s
    assert_eq!(r["start"], tick(1.0), "{r}");
    assert_eq!(r["end"], tick(1.8), "{r}");
    let after = inspect(&mut b);
    let gone: Vec<_> = ids(&before).difference(&ids(&after)).cloned().collect();
    // the words whose middle lies in 1.0–1.8 s on the cut tracks: "Hello" (A2) and "Goodbye" (A3); "la" on the locked A1 stays
    assert_eq!(gone, vec![(1, "Hello".to_string(), 0), (2, "Goodbye".to_string(), 0)], "after: {after:?}");
    assert_eq!(after.len(), before.len() - 2);
    // and the cut's own account of what it took is exactly that
    let said: Vec<_> = r["words"].as_array().unwrap().iter().map(|w| (w["track"].as_u64().unwrap(), w["text"].as_str().unwrap().to_string(), w["index"].as_u64().unwrap())).collect();
    assert_eq!(said, gone, "{r}");
    // what came after on the cut tracks moved 0.8 s earlier; the locked track's words stayed where they were
    let at = |w: &[Value], text: &str| secs_of(&w.iter().find(|x| x["text"] == text).unwrap()["start"]);
    assert!((at(&after, "there") - 1.2).abs() < 1e-6 && (at(&after, "pal.") - 5.4).abs() < 1e-6, "{after:?}");
    assert!((at(&after, "love") - 6.0).abs() < 1e-6);
    let d1 = snap(&b)["sequence"]["duration"].as_f64().unwrap();
    assert!((d0 - d1).abs() < 0.05, "the locked A1 still runs to the end: {d0} → {d1}");
    // the same with the shorter word that starts at the same time: its own range (1.0–1.4 s)
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(ids(&inspect(&mut b)), ids(&before), "undo brings every word back");
    ok(&mut b, "edit.redo", json!({}));
    assert_eq!(ids(&inspect(&mut b)), ids(&after), "redo cuts the same words");
    // saved and opened again: the same words, where they were
    let dir = std::env::temp_dir().join(format!("klipp-f27-cut-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let proj = dir.join("cut.fcproj");
    ok(&mut b, "file.save", json!({"path": proj.to_string_lossy()}));
    let mut b2 = Bridge::new();
    ok(&mut b2, "file.open", json!({"path": proj.to_string_lossy()}));
    let reopened = inspect(&mut b2);
    assert_eq!(reopened.iter().map(|w| (w["clip"].clone(), w["index"].clone(), w["start"].clone(), w["end"].clone())).collect::<Vec<_>>(),
        inspect(&mut b).iter().map(|w| (w["clip"].clone(), w["index"].clone(), w["start"].clone(), w["end"].clone())).collect::<Vec<_>>());
    std::fs::remove_dir_all(&dir).ok();
    ok(&mut b, "edit.undo", json!({}));
    let hello = before.iter().find(|w| w["text"] == "Hello").unwrap().clone();
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": hello["clip"], "index": hello["index"]}]}));
    assert_eq!((r["start"].as_i64().unwrap(), r["end"].as_i64().unwrap()), (tick(1.0), tick(1.4)), "{r}");
    let gone: Vec<_> = ids(&before).difference(&ids(&inspect(&mut b))).cloned().collect();
    // "Goodbye" (middle 1.395 s) lies in 1.0–1.4 s too: both go, as the view says
    assert_eq!(gone, vec![(1, "Hello".to_string(), 0), (2, "Goodbye".to_string(), 0)]);
    // a word that is no longer there is refused, not cut somewhere else
    let r: Value = serde_json::from_str(&b.execute("transcript.extract", &json!({"words": [{"clip": hello["clip"], "index": 0}]}).to_string())).unwrap();
    assert_eq!(r["ok"], false, "{r}");
}

/// Two clips of one camera file playing two of its audio streams (two microphones): each clip reads the transcript of
/// the stream it plays, with identical word times in both; the media item's own transcript (no stream named) is the
/// first stream's. Saved and opened again, every stream keeps its words.
#[test]
fn f27_two_streams_of_one_file_keep_their_own_words() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("three.mov")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let s = snap(&b);
    let streams: Vec<u64> = s["sequence"]["audio"].as_array().unwrap().iter().map(|t| t["clips"][0]["audioStream"].as_u64().unwrap_or(0)).collect();
    assert_eq!(streams, [0, 1, 2], "the file's three streams on A1–A3");
    set_words(&mut b, 1, Some(1), &[("Left", 1.0, 1.4), ("mic", 2.0, 2.4)]);
    set_words(&mut b, 1, Some(2), &[("Right", 1.0, 1.4), ("side", 2.0, 2.4)]);
    let check = |w: &[Value]| {
        assert_eq!(texts_on(w, 0), Vec::<String>::new(), "the first stream has no transcript yet: {w:?}");
        assert_eq!(texts_on(w, 1), ["Left", "mic"], "{w:?}");
        assert_eq!(texts_on(w, 2), ["Right", "side"], "{w:?}");
        for x in w {
            assert_eq!(x["stream"], x["track"], "{x}");
            assert_eq!(x["item"], 1, "{x}");
        }
    };
    check(&inspect(&mut b));
    let of = |b: &mut Bridge, stream: u64| -> Vec<String> {
        ok(b, "klipp.transcriptOf", json!({"item": 1, "stream": stream}))["words"].as_array().unwrap().iter().map(|w| w["text"].as_str().unwrap().to_string()).collect()
    };
    assert_eq!(of(&mut b, 1), ["Left", "mic"]);
    assert_eq!(of(&mut b, 2), ["Right", "side"]);
    // the first stream's transcript leaves the others alone
    set_words(&mut b, 1, Some(0), &[("Room", 1.0, 1.4)]);
    let w = inspect(&mut b);
    assert_eq!(texts_on(&w, 0), ["Room"]);
    assert_eq!(texts_on(&w, 1), ["Left", "mic"]);
    // saved and opened again
    let dir = std::env::temp_dir().join(format!("klipp-f27-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let proj = dir.join("streams.fcproj");
    ok(&mut b, "file.save", json!({"path": proj.to_string_lossy()}));
    let mut b2 = Bridge::new();
    ok(&mut b2, "file.open", json!({"path": proj.to_string_lossy()}));
    assert_eq!(ids(&inspect(&mut b2)), ids(&w), "reopened");
    assert_eq!(of(&mut b2, 2), ["Right", "side"]);
    // deleting one stream's transcript leaves the others
    ok(&mut b2, "transcript.delete", json!({"items": [1], "stream": 1}));
    let w = inspect(&mut b2);
    assert_eq!(texts_on(&w, 1), Vec::<String>::new());
    assert_eq!(texts_on(&w, 2), ["Right", "side"]);
    assert_eq!(texts_on(&w, 0), ["Room"]);
    // a transcript stored without a stream is the item's one transcript again, for every clip
    set_words(&mut b2, 1, None, &[("All", 1.0, 1.4)]);
    let w = inspect(&mut b2);
    for t in 0..3 {
        assert_eq!(texts_on(&w, t), ["All"]);
    }
    std::fs::remove_dir_all(&dir).ok();
}

/// The dialogue under the music keeps its words, each tied to its media word (index) and to the clip it plays in now,
/// through a split, a move, a trim, a speed change and a reverse.
#[test]
fn f27_source_identity_survives_split_move_trim_speed_and_reverse() {
    let mut b = Bridge::new();
    let (music, talk, _) = three_sources(&mut b);
    set_words(&mut b, music, None, &[("oh", 0.5, 9.5)]);
    let said: Vec<(String, f64, f64)> = (0..8).map(|k| (format!("w{k}"), 1.0 + k as f64, 1.4 + k as f64)).collect();
    let said_ref: Vec<(&str, f64, f64)> = said.iter().map(|(t, a, e)| (t.as_str(), *a, *e)).collect();
    set_words(&mut b, talk, None, &said_ref);
    // the words of A2: (text, index, clip, start s, end s, reversed)
    let talk_words = |b: &mut Bridge| -> Vec<(String, u64, u64, f64, f64, bool)> {
        let w = inspect(b);
        assert!(w.iter().any(|x| x["text"] == "oh" && x["track"] == 0), "the music keeps its word: {w:?}");
        w.iter().filter(|x| x["track"] == 1).map(|x| {
            assert_eq!(x["item"], talk, "{x}");
            assert_eq!(x["stream"], 0, "{x}");
            (x["text"].as_str().unwrap().to_string(), x["index"].as_u64().unwrap(), x["clip"].as_u64().unwrap(), secs_of(&x["start"]), secs_of(&x["end"]), x["reversed"].as_bool().unwrap())
        }).collect()
    };
    let w = talk_words(&mut b);
    assert_eq!(w.len(), 8, "{w:?}");
    let c = clips_on(&b, 1)[0].0;
    // split at 4.7 s: w0–w3 stay in the first piece, w4–w7 are heard in the new one
    ok(&mut b, "timeline.razor", json!({"time": tick(4.8), "clip": c}));
    let pieces = clips_on(&b, 1);
    assert_eq!(pieces.len(), 2);
    let c2 = pieces[1].0;
    let w = talk_words(&mut b);
    assert_eq!(w.iter().map(|x| (x.1, x.2)).collect::<Vec<_>>(), (0..8).map(|k| (k, if k < 4 { c } else { c2 })).collect::<Vec<_>>());
    // the second piece moved 1 s later: its words with it
    let a2 = snap(&b)["sequence"]["audio"][1]["id"].as_u64().unwrap();
    ok(&mut b, "timeline.move", json!({"moves": [{"clip": c2, "track": a2, "time": tick(5.8)}], "insert": false}));
    let w = talk_words(&mut b);
    assert_eq!(w.len(), 8);
    assert!((w[4].3 - 6.0).abs() < 1e-6, "{w:?}");
    // the first piece trimmed at its start by 0.5 s: its words stay where they are
    ok(&mut b, "timeline.trim", json!({"clip": c, "edge": "in", "delta": tick(0.5), "mode": "regular"}));
    let w = talk_words(&mut b);
    assert_eq!(w.len(), 8);
    assert!((w[0].3 - 1.0).abs() < 1e-6, "{w:?}");
    // the first piece at 200 %: its words come twice as fast from its start (0.5 s)
    ok(&mut b, "clip.speedDuration", json!({"clips": [c], "speed": 200}));
    let w = talk_words(&mut b);
    let first: Vec<_> = w.iter().filter(|x| x.2 == c).collect();
    assert_eq!(first.iter().map(|x| x.1).collect::<Vec<_>>(), [0, 1, 2, 3], "{w:?}");
    assert!((first[0].3 - 0.75).abs() < 1e-6 && (first[1].3 - 1.25).abs() < 1e-6, "{w:?}");
    // the second piece reversed: its words are still its words – heard backwards, last first
    ok(&mut b, "clip.speedDuration", json!({"clips": [c2], "speed": 100, "reverse": true}));
    let w = talk_words(&mut b);
    let second: Vec<_> = w.iter().filter(|x| x.2 == c2).collect();
    assert_eq!(second.iter().map(|x| x.1).collect::<Vec<_>>(), [7, 6, 5, 4], "{w:?}");
    assert!(second.iter().all(|x| x.5), "{w:?}");
    // undone, the words are as they were before the reverse
    ok(&mut b, "edit.undo", json!({}));
    let w = talk_words(&mut b);
    assert_eq!(w.iter().filter(|x| x.2 == c2).map(|x| x.1).collect::<Vec<_>>(), [4, 5, 6, 7]);
    assert!(w.iter().all(|x| !x.5));
}

/// "Remove filler words" and "Remove pauses" never cut into the words of another source: a filler that the other speaker
/// talks over stays, and a pause of one speaker is only removed where the other is silent too.
#[test]
fn f27_bulk_removals_never_cut_another_sources_words() {
    let mut b = Bridge::new();
    let (_, one, two) = three_sources(&mut b);
    set_words(&mut b, one, None, &[("Well", 0.5, 0.9), ("um", 1.0, 1.3), ("then", 1.4, 1.8), ("go.", 6.0, 6.4)]);
    set_words(&mut b, two, None, &[("Right", 1.1, 1.5), ("sure.", 4.0, 4.4)]);
    let before = inspect(&mut b);
    assert_eq!(before.len(), 6, "{before:?}");
    let r = ok(&mut b, "transcript.removeFillers", json!({"fillers": ["um"]}));
    assert_eq!(r["removed"], 0, "the other speaker says \"Right\" over the \"um\": {r}");
    let r = ok(&mut b, "klipp.removePauses", json!({"minSeconds": 0.8, "keepSeconds": 0.15}));
    // 1.8–6.0 s is a pause of the first speaker, but the second says "sure." at 4.0–4.4: two pieces go, around it
    // (1.95–3.85 s and 4.55–5.85 s, each narrowed to whole frames: 1.96–3.84 and 4.56–5.84)
    assert_eq!(r["removed"], 2, "{r}");
    assert!((r["seconds"].as_f64().unwrap() - (1.88 + 1.28)).abs() < 0.01, "{r}");
    let after = inspect(&mut b);
    assert_eq!(ids(&after), ids(&before), "no word was cut: {after:?}");
    let len = |w: &[Value], t: &str| { let x = w.iter().find(|x| x["text"] == t).unwrap(); secs_of(&x["end"]) - secs_of(&x["start"]) };
    for t in ["Right", "sure.", "then", "go."] {
        assert!((len(&after, t) - len(&before, t)).abs() < 1e-6, "{t} kept whole");
    }
}

/// A project saved before sources were told apart (one transcript per media item, no stream) opens with its words: they
/// are read for every clip of the item, whatever stream it plays, as they were; the file carries no new fields until a
/// stream's transcript is stored.
#[test]
fn f27_an_old_project_without_sources_opens_with_its_words() {
    let dir = std::env::temp_dir().join(format!("klipp-f27-old-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let proj = dir.join("old.fcproj");
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("three.mov")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    set_words(&mut b, 1, None, &[("Old", 1.0, 1.4), ("words.", 2.0, 2.4)]);
    ok(&mut b, "file.save", json!({"path": proj.to_string_lossy()}));
    // the file as an older Klipp wrote it: a transcript per item, nothing about streams
    let mut doc: Value = serde_json::from_str(&std::fs::read_to_string(&proj).unwrap()).unwrap();
    let tr = doc["project"]["transcripts"].as_object_mut().expect("the item's transcript is in the file");
    for (_, t) in tr.iter_mut() {
        t.as_object_mut().unwrap().remove("sound");
    }
    doc["project"].as_object_mut().unwrap().remove("sound_transcripts");
    std::fs::write(&proj, doc.to_string()).unwrap();
    let mut b2 = Bridge::new();
    ok(&mut b2, "file.open", json!({"path": proj.to_string_lossy()}));
    let w = inspect(&mut b2);
    for t in 0..3 {
        assert_eq!(texts_on(&w, t), ["Old", "words."], "A{} reads the item's transcript: {w:?}", t + 1);
    }
    assert_eq!(ok(&mut b2, "klipp.transcriptOf", json!({"item": 1}))["words"].as_array().unwrap().len(), 2);
    std::fs::remove_dir_all(&dir).ok();
}

// ---- final review of A15-F27: the edge cases end to end ----

/// A transcript for `item`'s sound named by `stream` / `channels` (as transcript.set takes them).
fn set_sound_words(b: &mut Bridge, item: u64, sound: Value, words: &[(&str, f64, f64)]) {
    let w: Vec<Value> = words.iter().map(|(t, a, e)| json!({"text": t, "start": tick(*a), "end": tick(*e)})).collect();
    let mut p = json!({"item": item, "transcript": {"language": "en", "source": "whisper", "speakers": [], "words": w}});
    for k in ["stream", "channels"] {
        if let Some(v) = sound.get(k) {
            p[k] = v.clone();
        }
    }
    ok(b, "transcript.set", p);
}

/// Every word with all it says about where it is heard: (clip, index, item, track, trackId, stream, channels, start, end,
/// reversed, text).
fn full(words: &[Value]) -> Vec<Value> {
    words.iter().map(|w| json!([w["clip"], w["index"], w["item"], w["track"], w["trackId"], w["stream"], w["channels"], w["start"], w["end"], w["reversed"], w["text"]])).collect()
}

/// The words a cut says it took, as (clip, index).
fn keys_of(r: &Value) -> std::collections::BTreeSet<(u64, u64)> {
    r["words"].as_array().unwrap().iter().map(|w| (w["clip"].as_u64().unwrap(), w["index"].as_u64().unwrap())).collect()
}

/// Where a word is heard, without its clip: track, item, stream, channels and index. (A cut that splits a clip hands the
/// words after it to the new piece – another clip – so the words a cut took are told apart by this, and counted: one
/// file twice on a track has every word twice.)
fn heard(w: &Value) -> String {
    json!([w["track"], w["item"], w["stream"], w["channels"], w["index"]]).to_string()
}

/// The words of `before` that are not in `after` ([heard], counted), sorted.
fn gone(before: &[Value], after: &[Value]) -> Vec<String> {
    let mut left: Vec<String> = after.iter().map(heard).collect();
    let mut out = Vec::new();
    for w in before {
        let h = heard(w);
        match left.iter().position(|x| *x == h) {
            Some(i) => {
                left.swap_remove(i);
            }
            None => out.push(h),
        }
    }
    out.sort();
    out
}

/// The words a cut says it took ([heard], found by clip and index in the list before it), sorted.
fn listed(r: &Value, before: &[Value]) -> Vec<String> {
    let mut out: Vec<String> = r["words"].as_array().unwrap().iter()
        .map(|x| heard(before.iter().find(|w| w["clip"] == x["clip"] && w["index"] == x["index"]).expect("a word the cut lists was in the list before it")))
        .collect();
    out.sort();
    out
}

/// Eight words of 0.4 s, `w0`–`w7`, one a second from 1 s.
fn eight() -> Vec<(String, f64, f64)> {
    (0..8).map(|k| (format!("w{k}"), 1.0 + k as f64, 1.4 + k as f64)).collect()
}

fn refs(w: &[(String, f64, f64)]) -> Vec<(&str, f64, f64)> {
    w.iter().map(|(t, a, e)| (t.as_str(), *a, *e)).collect()
}

/// One file placed twice on the same track (two clips of one media item, end to end): both clips list the item's words,
/// each with its own clip and the same indices; a word picked in the second clip cuts the second clip's range only – the
/// first clip's word with the same index stays where it was – and the words after it in that clip move up.
#[test]
fn f27_one_file_twice_on_one_track_a_cut_takes_the_picked_clips_word() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_b.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let item = snap(&b)["media"][0]["id"].as_u64().unwrap();
    ok(&mut b, "timeline.place", json!({"item": item, "track": "A1", "seconds": 0.0, "insert": false, "video": false}));
    let at = clips_on(&b, 0)[0].2;
    ok(&mut b, "timeline.place", json!({"item": item, "track": "A1", "seconds": at, "insert": false, "video": false}));
    let cs = clips_on(&b, 0);
    assert_eq!(cs.len(), 2, "{cs:?}");
    set_words(&mut b, item, None, &refs(&eight()));
    let before = inspect(&mut b);
    assert_eq!(before.len(), 16, "{before:?}");
    for &(c, s0, _) in &cs {
        let mine: Vec<&Value> = before.iter().filter(|x| x["clip"] == c).collect();
        assert_eq!(mine.iter().map(|x| x["index"].as_u64().unwrap()).collect::<Vec<_>>(), (0..8).collect::<Vec<_>>(), "{before:?}");
        assert!(mine.iter().all(|x| x["track"] == 0 && x["item"] == item), "{mine:?}");
        for (k, x) in mine.iter().enumerate() {
            assert!((secs_of(&x["start"]) - (s0 + 1.0 + k as f64)).abs() < 1e-6, "{x}");
        }
    }
    // the second clip's w3 (the first clip has a w3 with the same index): only the second clip's range goes
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": cs[1].0, "index": 3}]}));
    assert_eq!((r["start"].as_i64().unwrap(), r["end"].as_i64().unwrap()), (tick(at + 4.0), tick(at + 4.4)), "{r}");
    assert_eq!(keys_of(&r), [(cs[1].0, 3)].into_iter().collect(), "{r}");
    let after = inspect(&mut b);
    assert_eq!(gone(&before, &after), listed(&r, &before));
    // the first clip's words as they were
    let first = |w: &[Value]| -> Vec<Value> { full(&w.iter().filter(|x| x["clip"] == cs[0].0).cloned().collect::<Vec<_>>()) };
    assert_eq!(first(&after), first(&before));
    // the second clip's w4–w7 (now in the piece after the cut) 0.4 s earlier, with their indices
    let late: Vec<(u64, f64)> = after.iter().filter(|x| x["clip"] != cs[0].0 && x["index"].as_u64().unwrap() >= 4)
        .map(|x| (x["index"].as_u64().unwrap(), secs_of(&x["start"]))).collect();
    assert_eq!(late.len(), 4, "{after:?}");
    for (k, s) in late {
        assert!((s - (at + 1.0 + k as f64 - 0.4)).abs() < 1e-6, "w{k} at {s}");
    }
}

/// Two clips of one file that play different channels of it (Modify ▸ Audio Channels on a clip): each reads the
/// transcript of its own sound, and a cut picked in one of them names that clip's word.
#[test]
fn f27_two_clips_with_their_own_channels_read_their_own_words() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_b.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let item = snap(&b)["media"][0]["id"].as_u64().unwrap();
    let have = snap(&b)["sequence"]["audio"].as_array().map(|a| a.len()).unwrap_or(0);
    if have < 2 {
        ok(&mut b, "sequence.addTracks", json!({"video": 0, "audio": 2 - have, "audioAfter": "last"}));
    }
    for t in ["A1", "A2"] {
        ok(&mut b, "timeline.place", json!({"item": item, "track": t, "seconds": 0.0, "insert": false, "video": false}));
    }
    let a2 = clips_on(&b, 1)[0].0;
    ok(&mut b, "timeline.select", json!({"clips": [a2], "linked": false}));
    ok(&mut b, "clip.audioChannels", json!({"clips": [a2], "channels": [0]}));
    assert_eq!(snap(&b)["sequence"]["audio"][1]["clips"][0]["sourceChannels"], json!([0]));
    set_sound_words(&mut b, item, json!({"stream": 0}), &[("Room", 1.0, 1.4), ("tone", 2.0, 2.4)]);
    set_sound_words(&mut b, item, json!({"channels": [0]}), &[("Left", 1.0, 1.4), ("only", 2.0, 2.4)]);
    let w = inspect(&mut b);
    assert_eq!(texts_on(&w, 0), ["Room", "tone"], "{w:?}");
    assert_eq!(texts_on(&w, 1), ["Left", "only"], "{w:?}");
    assert!(w.iter().filter(|x| x["track"] == 1).all(|x| x["channels"] == json!([0]) && x["stream"] == 0), "{w:?}");
    assert!(w.iter().filter(|x| x["track"] == 0).all(|x| x["channels"] == json!([])), "{w:?}");
    let of = |b: &mut Bridge, p: Value| -> Vec<String> {
        ok(b, "klipp.transcriptOf", p)["words"].as_array().unwrap().iter().map(|w| w["text"].as_str().unwrap().to_string()).collect()
    };
    assert_eq!(of(&mut b, json!({"item": item, "channels": [0]})), ["Left", "only"]);
    assert_eq!(of(&mut b, json!({"item": item})), ["Room", "tone"]);
    // A1 locked; A2's "only" picked: that word goes, A1's "tone" at the same time stays
    ok(&mut b, "timeline.setTrack", json!({"track": "A1", "locked": true}));
    let only = w.iter().find(|x| x["text"] == "only").unwrap();
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": only["clip"], "index": only["index"]}]}));
    assert_eq!(keys_of(&r), [(a2, 1)].into_iter().collect(), "{r}");
    let after = inspect(&mut b);
    assert_eq!(texts_on(&after, 0), ["Room", "tone"]);
    assert_eq!(texts_on(&after, 1), ["Left"]);
}

/// The same word at the very same time from several sources – three files, and two microphones of one file with
/// identical transcripts: each is listed with its own identity, and a cut picked by identity takes exactly the words on
/// the tracks it cuts (the locked track's twin stays), however alike they are.
#[test]
fn f27_identical_words_at_identical_times_are_told_apart_by_identity() {
    let mut b = Bridge::new();
    let (music, one, two) = three_sources(&mut b);
    for i in [music, one, two] {
        set_words(&mut b, i, None, &[("Hello", 1.0, 1.4), ("again", 2.0, 2.4)]);
    }
    let before = inspect(&mut b);
    let hellos: Vec<&Value> = before.iter().filter(|x| x["text"] == "Hello").collect();
    assert_eq!(hellos.iter().map(|x| (x["track"].as_u64().unwrap(), x["item"].as_u64().unwrap())).collect::<Vec<_>>(), [(0, music), (1, one), (2, two)]);
    assert_eq!(hellos.iter().map(|x| x["clip"].as_u64().unwrap()).collect::<std::collections::BTreeSet<_>>().len(), 3, "three clips");
    assert!(hellos.iter().all(|x| x["start"] == hellos[0]["start"] && x["end"] == hellos[0]["end"] && x["index"] == 0));
    // A2 locked, A3's picked: A1's and A3's go (A1 is sync-locked), A2's stays
    ok(&mut b, "timeline.setTrack", json!({"track": "A2", "locked": true}));
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": hellos[2]["clip"], "index": 0}]}));
    let after = inspect(&mut b);
    let want: std::collections::BTreeSet<(u64, u64)> = [hellos[0], hellos[2]].iter().map(|x| (x["clip"].as_u64().unwrap(), 0)).collect();
    assert_eq!(keys_of(&r), want, "{r}");
    assert_eq!(gone(&before, &after), listed(&r, &before));
    assert_eq!(texts_on(&after, 1), ["Hello", "again"]);
    // two microphones of one file that heard the same words at the same times
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("three.mov")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    for s in [1, 2] {
        set_sound_words(&mut b, 1, json!({"stream": s}), &[("Hello", 1.0, 1.4), ("again", 2.0, 2.4)]);
    }
    let before = inspect(&mut b);
    let hellos: Vec<&Value> = before.iter().filter(|x| x["text"] == "Hello").collect();
    assert_eq!(hellos.iter().map(|x| (x["track"].as_u64().unwrap(), x["stream"].as_u64().unwrap())).collect::<Vec<_>>(), [(1, 1), (2, 2)], "{before:?}");
    ok(&mut b, "timeline.setTrack", json!({"track": "A2", "locked": true}));
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": hellos[1]["clip"], "index": 0}]}));
    let after = inspect(&mut b);
    assert_eq!(keys_of(&r), [(hellos[1]["clip"].as_u64().unwrap(), 0)].into_iter().collect(), "{r}");
    assert_eq!(gone(&before, &after), listed(&r, &before));
    assert_eq!(texts_on(&after, 1), ["Hello", "again"]);
    assert_eq!(texts_on(&after, 2), ["again"]);
}

/// A split inside a word gives the word to the piece that holds its middle – once, never to both or neither – also at a
/// speed that doesn't divide evenly; a cut picked there names the piece's word.
#[test]
fn f27_a_split_inside_a_word_gives_it_to_one_piece() {
    let mut b = Bridge::new();
    let (_, talk, _) = three_sources(&mut b);
    set_words(&mut b, talk, None, &refs(&eight()));
    let c = clips_on(&b, 1)[0].0;
    // w2 is 3.0–3.4 s: split at 3.2 s (its middle) – the second piece holds it; at 4.12 s (inside w3, middle 4.2) too
    ok(&mut b, "timeline.razor", json!({"time": tick(3.2), "clip": c}));
    let c2 = clips_on(&b, 1).iter().find(|x| (x.1 - 3.2).abs() < 1e-6).unwrap().0;
    ok(&mut b, "timeline.razor", json!({"time": tick(4.12), "clip": c2}));
    let pieces = clips_on(&b, 1);
    assert_eq!(pieces.len(), 3, "{pieces:?}");
    let w: Vec<(u64, u64)> = inspect(&mut b).iter().filter(|x| x["track"] == 1).map(|x| (x["index"].as_u64().unwrap(), x["clip"].as_u64().unwrap())).collect();
    let want: Vec<(u64, u64)> = (0..8).map(|k| (k, match k { 0 | 1 => pieces[0].0, 2 => pieces[1].0, _ => pieces[2].0 })).collect();
    assert_eq!(w, want);
    // the last piece at 150 %: each word once, in order, still its own index
    ok(&mut b, "clip.speedDuration", json!({"clips": [pieces[2].0], "speed": 150}));
    let w: Vec<u64> = inspect(&mut b).iter().filter(|x| x["track"] == 1).map(|x| x["index"].as_u64().unwrap()).collect();
    assert_eq!(w, (0..8).collect::<Vec<_>>());
    // w3 picked: the third piece's word, its range clamped to that piece (from the split at 4.12 s)
    let before = inspect(&mut b);
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": pieces[2].0, "index": 3}]}));
    assert_eq!(r["start"].as_i64().unwrap(), tick(4.12), "{r}");
    assert!(keys_of(&r).contains(&(pieces[2].0, 3)), "{r}");
    assert!(keys_of(&r).iter().all(|k| k.0 != pieces[0].0 && k.0 != pieces[1].0), "the other pieces' words stay: {r}");
    assert_eq!(gone(&before, &inspect(&mut b)), listed(&r, &before));
}

/// A text cut made as the app makes it (one undo group) and undone, redone, saved and opened again: every word comes back
/// with exactly the identity it had – clip, index, item, track, sound, times, reversed – including the sounds' own
/// transcripts of a file with several microphones, a split clip and a reversed one.
#[test]
fn f27_undo_redo_and_reopen_restore_word_identities_exactly() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("three.mov")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    set_sound_words(&mut b, 1, json!({"stream": 0}), &[("Room", 1.0, 1.4), ("noise", 5.0, 5.4)]);
    set_sound_words(&mut b, 1, json!({"stream": 1}), &refs(&eight()));
    set_sound_words(&mut b, 1, json!({"stream": 2}), &[("Other", 1.2, 1.6), ("mic", 6.0, 6.4)]);
    let a2 = clips_on(&b, 1)[0].0;
    ok(&mut b, "timeline.razor", json!({"time": tick(4.8), "clip": a2}));
    let a3 = clips_on(&b, 2)[0].0;
    ok(&mut b, "clip.speedDuration", json!({"clips": [a3], "speed": 100, "reverse": true}));
    let before = full(&inspect(&mut b));
    assert!(before.iter().any(|w| w[9] == true), "a reversed word: {before:?}");
    let transcripts = (b.session.project.transcripts.clone(), b.session.project.transcript_sounds.clone());
    let w5 = inspect(&mut b).into_iter().find(|w| w["text"] == "w5").unwrap();
    ok(&mut b, "klipp.beginGroup", json!({}));
    let r = ok(&mut b, "transcript.extract", json!({"words": [{"clip": w5["clip"], "index": w5["index"]}]}));
    ok(&mut b, "klipp.endGroup", json!({"label": "Delete text"}));
    let after = full(&inspect(&mut b));
    assert_ne!(after, before);
    assert!(!keys_of(&r).is_empty());
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(full(&inspect(&mut b)), before, "undo");
    ok(&mut b, "edit.redo", json!({}));
    assert_eq!(full(&inspect(&mut b)), after, "redo");
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(full(&inspect(&mut b)), before, "undo again");
    let dir = std::env::temp_dir().join(format!("klipp-f27-ids-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let proj = dir.join("ids.fcproj");
    ok(&mut b, "file.save", json!({"path": proj.to_string_lossy()}));
    let mut b2 = Bridge::new();
    ok(&mut b2, "file.open", json!({"path": proj.to_string_lossy()}));
    assert_eq!(full(&inspect(&mut b2)), before, "reopened");
    assert_eq!((b2.session.project.transcripts.clone(), b2.session.project.transcript_sounds.clone()), transcripts, "every sound's transcript kept");
    // the cut made again in the reopened project takes the same words
    let r2 = ok(&mut b2, "transcript.extract", json!({"words": [{"clip": w5["clip"], "index": w5["index"]}]}));
    assert_eq!(keys_of(&r2), keys_of(&r));
    std::fs::remove_dir_all(&dir).ok();
}

/// The parts of the bridge's snapshot that the transcript view's summary reads (the app parses them with its own
/// Snapshot.parse): the tracks with their locks and clips, the caption tracks and captions, the targeted tracks.
fn summary_state(b: &Bridge) -> Value {
    let s = snap(b);
    let q = &s["sequence"];
    let pick = |v: &Value, keys: &[&str]| -> Value {
        Value::Object(keys.iter().filter_map(|k| v.get(*k).map(|x| (k.to_string(), x.clone()))).collect())
    };
    let tracks = |k: &str| -> Value {
        q[k].as_array().unwrap().iter().map(|t| {
            let mut o = pick(t, &["id", "name", "locked", "syncLock", "enabled", "muted", "solo"]);
            o["clips"] = t["clips"].as_array().unwrap().iter()
                .map(|c| pick(c, &["id", "item", "name", "start", "duration", "sourceIn", "speed", "reverse", "enabled", "link", "audioStream", "sourceChannels"]))
                .collect();
            o
        }).collect()
    };
    let mut seq = pick(q, &["duration", "videoTarget", "audioTarget", "targeted", "captions", "hiddenCaptions"]);
    seq["video"] = tracks("video");
    seq["audio"] = tracks("audio");
    seq["captionTracks"] = q["captionTracks"].as_array().unwrap().iter().map(|t| pick(t, &["id", "name", "enabled", "count", "captionIds", "locked", "syncLock"])).collect();
    json!({"fps": s["fps"], "sequence": seq})
}

/// A text cut as the app makes it, with everything its summary is checked against: the state and words before, the
/// picked words (by identity), the cut's own account, the state and words after.
fn cut_case(b: &mut Bridge, name: &str, picked: &[(u64, u64)]) -> Value {
    let before = summary_state(b);
    let words = inspect(b);
    let p: Vec<Value> = picked.iter().map(|(c, i)| json!({"clip": c, "index": i})).collect();
    let r = ok(b, "transcript.extract", json!({"words": p}));
    json!({"name": name, "before": before, "words": words, "picked": p, "result": r, "after": summary_state(b), "wordsAfter": inspect(b)})
}

/// Captions on a new caption track: (start s, duration s, text). Returns the track id.
fn captions(b: &mut Bridge, list: &[(f64, f64, &str)]) -> u64 {
    let t = ok(b, "captions.newTrack", json!({"format": "Subtitle"}))["track"].as_u64().unwrap();
    for (s, d, text) in list {
        ok(b, "captions.add", json!({"track": t, "seconds": s, "durationSeconds": d, "text": text}));
    }
    t
}

/// The transcript view says what a text cut does before it is made (TranscriptCut.kt); these cuts are what it is checked
/// against. Each case – the engine's state before, every word, the picked words, the cut's own account and the state after
/// – is kept in app/src/test/resources/f27_text_cuts.json, where the app's TranscriptCutEngineTest builds the summary from
/// the state before, as the view does, and compares it with what the cut did: the range, every word that went (by
/// identity), the picked words that stayed, the tracks cut, and the captions that went, were shortened or stayed.
/// This test fails when the engine cuts differently from the file: write it again (KLIPP_WRITE_FIXTURES=1) and run the
/// app test.
#[test]
fn f27_text_cuts_as_the_summary_says_them() {
    let mut cases = Vec::new();
    let speakers = |b: &mut Bridge| -> (u64, u64, u64) {
        let (music, one, two) = three_sources(b);
        // the music file's picture on V1 too (what a text cut does to the video track)
        ok(b, "timeline.place", json!({"item": music, "track": "V1", "seconds": 0.0, "insert": false, "audio": false}));
        set_words(b, music, None, &[("la", 1.0, 1.2), ("love", 6.0, 6.8)]);
        set_words(b, one, None, &[("Hello", 1.0, 1.4), ("there", 2.0, 2.4), ("friend.", 3.0, 3.5)]);
        set_words(b, two, None, &[("Goodbye", 1.0, 1.79), ("now", 2.6, 2.9), ("pal.", 6.2, 6.6)]);
        (music, one, two)
    };
    let key = |b: &mut Bridge, text: &str| -> (u64, u64) {
        let w = inspect(b).into_iter().find(|w| w["text"] == text).unwrap();
        (w["clip"].as_u64().unwrap(), w["index"].as_u64().unwrap())
    };
    // 1. the music track locked; the other speaker's word goes with the picked one. Captions: one wholly in the range
    //    (goes), one across its end (shortened), one after (moves), one before; a hidden caption track's caption in the range
    {
        let mut b = Bridge::new();
        speakers(&mut b);
        ok(&mut b, "timeline.setTrack", json!({"track": "A1", "locked": true}));
        captions(&mut b, &[(0.2, 0.6, "Before"), (1.08, 0.48, "Goodbye"), (1.6, 0.8, "Hello there"), (3.0, 1.0, "Later")]);
        let hidden = captions(&mut b, &[(1.2, 0.4, "Hidden")]);
        ok(&mut b, "captions.setTrack", json!({"track": hidden, "enabled": false}));
        let k = key(&mut b, "Goodbye");
        cases.push(cut_case(&mut b, "music locked, a hidden caption track", &[k]));
    }
    // 2. the picked word's own track locked: its range is cut on the others, the picked word stays; a locked caption track
    //    keeps its caption in the range
    {
        let mut b = Bridge::new();
        speakers(&mut b);
        ok(&mut b, "timeline.setTrack", json!({"track": "A3", "locked": true}));
        let locked = captions(&mut b, &[(1.2, 0.4, "Kept")]);
        ok(&mut b, "captions.setTrack", json!({"track": locked, "locked": true}));
        let k = key(&mut b, "Goodbye");
        cases.push(cut_case(&mut b, "the picked word's track locked", &[k]));
    }
    // 3. the picked word's track neither targeted nor sync-locked: left as it is; two words of one speaker picked
    {
        let mut b = Bridge::new();
        speakers(&mut b);
        ok(&mut b, "timeline.setTargeting", json!({"track": "A2", "targeted": false}));
        ok(&mut b, "timeline.setTrack", json!({"track": "A2", "syncLock": false}));
        let (h, t) = (key(&mut b, "Hello"), key(&mut b, "there"));
        cases.push(cut_case(&mut b, "the picked words' track not cut", &[h, t]));
    }
    // 4. one file twice on one track, a word of the second clip picked; and words of two sources picked at once
    {
        let mut b = Bridge::new();
        ok(&mut b, "file.import", json!({"paths": [media("klipp_b.mp4")]}));
        ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
        let item = snap(&b)["media"][0]["id"].as_u64().unwrap();
        ok(&mut b, "timeline.place", json!({"item": item, "track": "A1", "seconds": 0.0, "insert": false, "video": false}));
        let at = clips_on(&b, 0)[0].2;
        ok(&mut b, "timeline.place", json!({"item": item, "track": "A1", "seconds": at, "insert": false, "video": false}));
        set_words(&mut b, item, None, &refs(&eight()));
        let second = clips_on(&b, 0)[1].0;
        cases.push(cut_case(&mut b, "one file twice on a track", &[(second, 3)]));
        let mut b = Bridge::new();
        speakers(&mut b);
        let (g, f) = (key(&mut b, "now"), key(&mut b, "friend."));
        cases.push(cut_case(&mut b, "words of two speakers picked", &[g, f]));
    }
    // 5. two microphones (streams 1 and 2 of one camera file on A2 and A3, its first stream on A1) that heard the same
    //    words at the same times: the view shows each word once (A2's) – the word picked there. Both tracks cut: both
    //    microphones' words go; the second microphone's track locked: its word stays. (The app's TwoMicrophonesTest also
    //    reads these words for the track chips and the ducking.)
    for locked in [false, true] {
        let mut b = Bridge::new();
        ok(&mut b, "file.import", json!({"paths": [media("three.mov")]}));
        ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "source.insert", json!({}));
        for s in [1, 2] {
            set_sound_words(&mut b, 1, json!({"stream": s}), &[("Hello", 1.0, 1.4), ("again", 2.0, 2.4), ("friend.", 5.0, 5.4)]);
        }
        let w = inspect(&mut b);
        assert_eq!(w.iter().filter(|x| x["text"] == "Hello").map(|x| (x["track"].as_u64().unwrap(), x["stream"].as_u64().unwrap())).collect::<Vec<_>>(), [(1, 1), (2, 2)], "{w:?}");
        if locked {
            ok(&mut b, "timeline.setTrack", json!({"track": "A3", "locked": true}));
        }
        let k = key(&mut b, "Hello");
        cases.push(cut_case(&mut b, if locked { "two microphones, the second one's track locked" } else { "two microphones, the same words" }, &[k]));
    }
    // (each cut also did what its words say: every word it lists is gone, no other)
    for c in &cases {
        let words = c["words"].as_array().unwrap();
        assert_eq!(gone(words, c["wordsAfter"].as_array().unwrap()), listed(&c["result"], words), "{}", c["name"]);
    }
    let doc = json!({"cases": cases});
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../app/src/test/resources/f27_text_cuts.json");
    if std::env::var_os("KLIPP_WRITE_FIXTURES").is_some() {
        std::fs::write(&path, serde_json::to_string_pretty(&doc).unwrap() + "\n").unwrap();
    }
    let kept: Value = serde_json::from_str(&std::fs::read_to_string(&path).expect("app/src/test/resources/f27_text_cuts.json (write it with KLIPP_WRITE_FIXTURES=1)")).unwrap();
    assert!(kept == doc, "the engine's text cuts differ from app/src/test/resources/f27_text_cuts.json: write it again with KLIPP_WRITE_FIXTURES=1 and run the app's TranscriptCutEngineTest");
}
