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

#[test]
fn import_receipt_identifies_each_accepted_file() {
    let dir = std::env::temp_dir().join(format!("klipp-import-{}", std::process::id()));
    std::fs::create_dir(&dir).unwrap();
    let alias = dir.join("å ä.mp4");
    #[cfg(unix)]
    std::os::unix::fs::symlink(std::fs::canonicalize(media("klipp_a.mp4")).unwrap(), &alias).unwrap();
    #[cfg(not(unix))]
    std::fs::copy(media("klipp_a.mp4"), &alias).unwrap();
    let mut b = Bridge::new();
    let second = media("klipp_b.mp4");
    let full = ok(&mut b, "file.import", json!({"paths": [alias, second]}));
    let partial = ok(&mut b, "file.import", json!({"paths": [dir.join("absent.mp4"), second, alias]}));
    std::fs::remove_file(&alias).unwrap();
    std::fs::remove_dir(dir).unwrap();
    assert_eq!(full["itemPaths"], json!([alias, second]));
    assert_eq!(partial["itemPaths"], json!([second, alias]));
    assert_eq!(partial["items"].as_array().unwrap().len(), 2);
    assert_eq!(partial["errors"].as_array().unwrap().len(), 1);
}

#[test]
fn import_mark_insert_overwrite_undo() {
    let mut b = Bridge::new();
    let r = ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("klipp_b.mp4")]}));
    println!("import -> {r}");
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    println!("media -> {}", snap["media"]);
    let items: Vec<u64> = snap["media"].as_array().unwrap().iter().map(|m| m["id"].as_u64().unwrap()).collect();
    assert_eq!(items.len(), 2);

    let m0 = &snap["media"][0];
    assert_eq!(m0["width"], 1280);
    ok(&mut b, "file.newSequence", json!({"width": m0["width"], "height": m0["height"], "fps": m0["fps"]}));

    // Source: clip A, in 2 s, out 6 s → insert at 0
    ok(&mut b, "source.open", json!({"item": items[0]}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": items[0], "in": 2 * tps, "out": 6 * tps}));
    ok(&mut b, "playhead.set", json!({"seconds": 0.0}));
    ok(&mut b, "source.insert", json!({}));

    // Clip B, in 1 s out 3 s → insert at 2 s (splits A)
    ok(&mut b, "source.open", json!({"item": items[1]}));
    ok(&mut b, "project.setMarks", json!({"item": items[1], "in": tps, "out": 3 * tps}));
    ok(&mut b, "playhead.set", json!({"seconds": 2.0}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    println!("after insert -> {}", snap["sequence"]["video"][0]);
    let v1 = snap["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    assert_eq!(v1.len(), 3, "A split in two + B in the middle");
    assert!((snap["sequence"]["duration"].as_f64().unwrap() - 6.08).abs() < 0.05, "out point inclusive: 4.04 + 2.04");

    // Overwrite 1 s at 0.5 s → length unchanged
    ok(&mut b, "project.setMarks", json!({"item": items[1], "in": 4 * tps, "out": 5 * tps}));
    ok(&mut b, "playhead.set", json!({"seconds": 0.5}));
    ok(&mut b, "source.overwrite", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    println!("after overwrite -> {}", snap["sequence"]["video"][0]);
    assert!((snap["sequence"]["duration"].as_f64().unwrap() - 6.08).abs() < 0.05, "out point inclusive: 4.04 + 2.04");
    assert_eq!(snap["canUndo"], true);

    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["video"][0]["clips"].as_array().unwrap().len(), 3);
    println!("audio -> {}", snap["sequence"]["audio"][0]);
    if let Ok(out) = std::env::var("KLIPP_SNAPSHOT_OUT") {
        std::fs::write(out, b.snapshot()).unwrap();
    }
}

/// Copy clip → source: in = the clip's sourceIn, out = sourceIn + length − 1 frame (out is inclusive).
/// An inserted copied clip must be exactly as long as the original.
#[test]
fn copied_clip_reinserts_with_same_length() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": 2 * tps, "out": 5 * tps}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c = snap["sequence"]["video"][0]["clips"][0].clone();
    let (src_in, dur) = (c["sourceIn"].as_f64().unwrap(), c["duration"].as_f64().unwrap());
    let frame = 1.0 / 25.0;
    let to_t = |s: f64| (s * tps as f64).round() as i64;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": to_t(src_in), "out": to_t(src_in + dur - frame)}));
    ok(&mut b, "playhead.set", json!({"seconds": dur}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let clips = snap["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    assert_eq!(clips.len(), 2);
    assert!((clips[1]["duration"].as_f64().unwrap() - dur).abs() < 1e-6, "the copy is the same length: {clips:?}");
    assert!((clips[1]["sourceIn"].as_f64().unwrap() - src_in).abs() < 1e-6);
}

/// Save → open in a new engine → relink media to new paths (like new fd numbers after a restart).
#[test]
fn save_open_relink_markers_targets() {
    let dir = std::env::temp_dir().join(format!("klipp-test-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let a1 = dir.join("57");
    std::fs::copy(media("klipp_a.mp4"), &a1).unwrap();
    let proj = dir.join("current.fcproj");

    let mut b = Bridge::new();
    let r = ok(&mut b, "file.import", json!({"paths": [a1.to_string_lossy()]}));
    let item = r["items"][0].as_u64().unwrap();
    ok(&mut b, "clip.rename", json!({"item": item, "name": "IMG_1.mp4"}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": item, "in": tps, "out": 3 * tps}));
    ok(&mut b, "source.open", json!({"item": item}));
    ok(&mut b, "source.insert", json!({}));
    ok(&mut b, "markers.add", json!({"target": "program", "time": tps, "name": "Bra tagning"}));
    ok(&mut b, "timeline.setTrack", json!({"track": "A1", "volumeDb": -6.0}));
    ok(&mut b, "timeline.setTargeting", json!({"track": "V2", "targeted": true}));
    let before: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(before["sequence"]["markers"][0]["name"], "Bra tagning");
    assert!((before["sequence"]["audio"][0]["volumeDb"].as_f64().unwrap() + 6.0).abs() < 1e-6);
    println!("targets -> {} {} {}", before["sequence"]["videoTarget"], before["sequence"]["audioTarget"], before["sequence"]["targeted"]);
    if let Ok(out) = std::env::var("KLIPP_SNAPSHOT2_OUT") {
        std::fs::write(out, b.snapshot()).unwrap();
    }
    ok(&mut b, "file.save", json!({"path": proj.to_string_lossy()}));

    // "restart": the file has a new fd number
    let a2 = dir.join("91");
    std::fs::rename(&a1, &a2).unwrap();
    let mut b2 = Bridge::new();
    ok(&mut b2, "file.open", json!({"path": proj.to_string_lossy()}));
    let r = ok(&mut b2, "media.relink", json!({"item": item, "path": a2.to_string_lossy(), "force": true}));
    println!("relink -> {r}");
    let after: Value = serde_json::from_str(&b2.snapshot()).unwrap();
    assert_eq!(after["media"][0]["path"], json!(a2.to_string_lossy()));
    assert_eq!(after["media"][0]["name"], "IMG_1.mp4");
    assert_eq!(after["sequence"]["video"][0]["clips"].as_array().unwrap().len(), 1);
    assert_eq!(after["sequence"]["markers"][0]["name"], "Bra tagning");
    assert!((after["sequence"]["audio"][0]["volumeDb"].as_f64().unwrap() + 6.0).abs() < 1e-6);
    std::fs::remove_dir_all(&dir).ok();
}

/// Speed 200 % with ripple: the clip becomes half as long and the next clip moves up.
#[test]
fn speed_200_percent_ripples() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    for (inn, at) in [(0, 0.0), (5, 4.0)] {
        ok(&mut b, "project.setMarks", json!({"item": 1, "in": inn * tps, "out": (inn + 4) * tps - tps / 25}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.insert", json!({}));
    }
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let first = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
    ok(&mut b, "clip.speedDuration", json!({"clips": [first], "speed": 200, "ripple": true}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = snap["sequence"]["video"][0]["clips"].as_array().unwrap();
    assert!((v[0]["speed"].as_f64().unwrap() - 2.0).abs() < 1e-9);
    assert!((v[0]["duration"].as_f64().unwrap() - 2.0).abs() < 0.05, "{v:?}");
    assert!((v[1]["start"].as_f64().unwrap() - 2.0).abs() < 0.05, "ripple moves the next clip: {v:?}");
}

/// Properties, title, transition and captions – all via engine commands, read back from the snapshot.
#[test]
fn properties_titles_transitions_captions() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    // two clips with handles on both sides: 1–4 s and 5–8 s
    for (inn, at) in [(1, 0.0), (5, 3.0)] {
        ok(&mut b, "project.setMarks", json!({"item": 1, "in": inn * tps, "out": (inn + 3) * tps - tps / 25}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.insert", json!({}));
    }
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = snap["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    let a = snap["sequence"]["audio"][0]["clips"][0]["id"].as_u64().unwrap();
    let (c0, c1) = (v[0]["id"].as_u64().unwrap(), v[1]["id"].as_u64().unwrap());
    assert_eq!(v[0]["scale"], 100.0, "{}", v[0]);
    assert_eq!(v[0]["opacity"], 100.0);

    ok(&mut b, "effects.setParam", json!({"clip": c0, "effect": "motion", "param": "scale", "value": 50.0}));
    ok(&mut b, "effects.setParam", json!({"clip": c0, "effect": "motion", "param": "position", "value": [320.0, 180.0]}));
    ok(&mut b, "effects.setParam", json!({"clip": c0, "effect": "motion", "param": "rotation", "value": 15.0}));
    ok(&mut b, "effects.setParam", json!({"clip": c0, "effect": "opacity", "param": "opacity", "value": 60.0}));
    ok(&mut b, "effects.setParam", json!({"clip": a, "effect": "volume", "param": "level", "value": -9.0}));

    let r = ok(&mut b, "sequence.applyVideoTransition", json!({"clip": c1, "effect": "cross_dissolve", "frames": 20, "edge": "in"}));
    println!("transition -> {r}");

    ok(&mut b, "playhead.set", json!({"seconds": 1.0}));
    let r = ok(&mut b, "graphics.newText", json!({"text": "Hej Klipp", "size": 80.0, "seconds": 2.0, "position": [640.0, 600.0]}));
    let title = r["clip"].as_u64().unwrap();
    ok(&mut b, "graphics.setText", json!({"clip": title, "text": "Hej igen"}));
    ok(&mut b, "effects.setParam", json!({"clip": title, "effect": "graphic_text", "param": "size", "value": 80.0}));
    ok(&mut b, "effects.setParam", json!({"clip": title, "effect": "graphic_text", "param": "fill_color", "value": "#ffb77c"}));
    // Klipp's template and animation are stored in the layer's name
    ok(&mut b, "effects.setParam", json!({"clip": title, "effect": "graphic_text", "param": "name", "value": "klipp:mall=namnskylt;in=studs"}));

    let dir = std::env::temp_dir().join(format!("klipp-srt-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let srt = dir.join("sv.srt");
    std::fs::write(&srt, "1\n00:00:00,500 --> 00:00:02,000\nFörsta raden\n\n2\n00:00:02,500 --> 00:00:04,000\nAndra\nraden\n").unwrap();
    let r = ok(&mut b, "captions.import", json!({"path": srt.to_string_lossy()}));
    println!("captions -> {r}");

    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let q = &snap["sequence"];
    let c = &q["video"][0]["clips"][0];
    assert_eq!(c["scale"], 50.0);
    assert_eq!(c["x"], 320.0);
    assert_eq!(c["rotation"], 15.0);
    assert_eq!(c["opacity"], 60.0);
    assert_eq!(q["audio"][0]["clips"][0]["levelDb"], -9.0);
    let tr = &q["video"][0]["transitions"][0];
    assert_eq!(tr["effect"], "cross_dissolve", "{}", q["video"][0]);
    assert!((tr["duration"].as_f64().unwrap() - 0.8).abs() < 1e-6);
    let g = q["video"].as_array().unwrap().iter().flat_map(|t| t["clips"].as_array().unwrap().iter()).find(|c| c["id"] == title).unwrap().clone();
    println!("titel -> {g}");
    assert_eq!(g["text"]["text"], "Hej igen");
    assert_eq!(g["text"]["size"], 80.0);
    assert_eq!(g["text"]["name"], "klipp:mall=namnskylt;in=studs");
    assert_eq!(q["captions"].as_array().unwrap().len(), 2, "{}", q["captions"]);
    assert_eq!(q["captions"][1]["text"], "Andra\nraden");
    // edit and delete a caption
    let cid = q["captions"][0]["id"].as_u64().unwrap();
    ok(&mut b, "captions.setText", json!({"caption": cid, "text": "Ändrad rad"}));
    let s1: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s1["sequence"]["captions"][0]["text"], "Ändrad rad");
    ok(&mut b, "edit.undo", json!({}));
    let col = g["text"]["color"].as_array().unwrap();
    assert!((col[0].as_f64().unwrap() - 1.0).abs() < 0.01 && (col[2].as_f64().unwrap() - 124.0 / 255.0).abs() < 0.01, "{col:?}");
    // the transition can be removed, and the caption track can be turned off
    let snap_before = b.snapshot();
    let tid = q["captionTracks"][0]["id"].as_u64().unwrap();
    ok(&mut b, "captions.setTrack", json!({"track": tid, "enabled": false}));
    let s2: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s2["sequence"]["captions"].as_array().unwrap().len(), 0);
    // captions that are turned off remain (gray in the timeline)
    assert_eq!(s2["sequence"]["hiddenCaptions"].as_array().unwrap().len(), q["captions"].as_array().unwrap().len());
    ok(&mut b, "captions.setTrack", json!({"track": tid, "enabled": true}));
    ok(&mut b, "sequence.removeTransition", json!({"transitions": [tr["id"]]}));
    let s3: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(s3["sequence"]["video"][0]["transitions"].as_array().unwrap().is_empty());
    if let Ok(out) = std::env::var("KLIPP_SNAPSHOT3_OUT") {
        std::fs::write(out, snap_before).unwrap();
    }
    std::fs::remove_dir_all(&dir).ok();
}

/// Linked selection: off = only the picture is trimmed, on = the audio follows.
#[test]
fn linked_selection_toggles_trim_of_partner() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 5 * tps - tps / 25}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["linkedSelection"], true, "on by default");
    let v = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
    ok(&mut b, "timeline.trim", json!({"clip": v, "edge": "out", "delta": -tps, "mode": "regular"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!((snap["sequence"]["audio"][0]["clips"][0]["duration"].as_f64().unwrap() - 3.0).abs() < 0.05, "the audio followed");
    let r = ok(&mut b, "sequence.linkedSelection", json!({"on": false}));
    assert_eq!(r["linkedSelection"], false);
    ok(&mut b, "timeline.trim", json!({"clip": v, "edge": "out", "delta": -tps, "mode": "regular"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["linkedSelection"], false);
    assert!((snap["sequence"]["video"][0]["clips"][0]["duration"].as_f64().unwrap() - 2.0).abs() < 0.05);
    assert!((snap["sequence"]["audio"][0]["clips"][0]["duration"].as_f64().unwrap() - 3.0).abs() < 0.05, "the audio stayed: {}", snap["sequence"]["audio"][0]);
}

#[test]
fn razor_respects_linked_selection_from_video_and_audio() {
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    let snap = |b: &mut Bridge| -> Value { serde_json::from_str(&b.snapshot()).unwrap() };
    let clips = |s: &Value, k: &str| s["sequence"][k][0]["clips"].as_array().unwrap().clone();
    let id = |v: &Value| v["id"].as_u64().unwrap();
    let span = |c: &Value, start: f64, dur: f64| {
        assert!((c["start"].as_f64().unwrap() - start).abs() < 0.001, "{c}");
        assert!((c["duration"].as_f64().unwrap() - dur).abs() < 0.001, "{c}");
    };

    for (kind, other) in [("video", "audio"), ("audio", "video")] {
        for linked in [true, false] {
            let mut b = Bridge::new();
            ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
            ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
            ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 5 * tps - tps / 25}));
            ok(&mut b, "source.open", json!({"item": 1}));
            ok(&mut b, "source.insert", json!({}));
            ok(&mut b, "sequence.linkedSelection", json!({"on": linked}));

            let before = snap(&mut b);
            let old = id(&clips(&before, kind)[0]);
            let old_other = id(&clips(&before, other)[0]);
            let r = ok(&mut b, "timeline.razor", json!({"clip": old, "time": 2 * tps}));
            assert_eq!(r["cuts"], if linked { 2 } else { 1 }, "{kind}");

            let after = snap(&mut b);
            for k in ["video", "audio"] {
                assert_eq!(id(&after["sequence"][k][0]), id(&before["sequence"][k][0]), "track id");
            }

            let a = clips(&after, kind);
            let o = clips(&after, other);
            assert_eq!(a.len(), 2);
            assert_eq!(id(&a[0]), old);
            assert!(id(&a[1]) != old && id(&a[1]) != old_other);
            span(&a[0], 0.0, 2.0);
            span(&a[1], 2.0, 2.0);
            assert_eq!(id(&o[0]), old_other);

            if !linked {
                assert_eq!(o.len(), 1, "partner must stay uncut");
                span(&o[0], 0.0, 4.0);
                continue;
            }
            assert_eq!(o.len(), 2);
            assert!(![old, old_other, id(&a[1])].contains(&id(&o[1])));
            span(&o[0], 0.0, 2.0);
            span(&o[1], 2.0, 2.0);

            ok(&mut b, "timeline.trim", json!({"clip": id(&a[1]), "edge": "out", "delta": -tps, "mode": "regular"}));
            let trimmed = snap(&mut b);
            for k in ["video", "audio"] {
                let c = clips(&trimmed, k);
                span(&c[0], 0.0, 2.0);
                span(&c[1], 2.0, 1.0);
            }
        }
    }
}

/// Audio transitions: cross dissolve between two audio clips and a fade out to silence.
#[test]
fn audio_crossfade_and_fade_out() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    for (inn, at) in [(1, 0.0), (5, 3.0)] {
        ok(&mut b, "project.setMarks", json!({"item": 1, "in": inn * tps, "out": (inn + 3) * tps - tps / 25}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.insert", json!({}));
    }
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let a = snap["sequence"]["audio"][0]["clips"].as_array().unwrap().clone();
    let (a0, a1) = (a[0]["id"].as_u64().unwrap(), a[1]["id"].as_u64().unwrap());
    ok(&mut b, "sequence.applyAudioTransition", json!({"clip": a1, "effect": "constant_power", "frames": 20, "edge": "in"}));
    ok(&mut b, "sequence.applyAudioTransition", json!({"clip": a1, "effect": "constant_power", "frames": 25, "edge": "out"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let tr = snap["sequence"]["audio"][0]["transitions"].as_array().unwrap().clone();
    println!("audio transitions -> {tr:?}");
    assert_eq!(tr.len(), 2);
    let cross = tr.iter().find(|x| x["from"] == a0).unwrap();
    assert_eq!(cross["to"], a1);
    assert!((cross["duration"].as_f64().unwrap() - 0.8).abs() < 1e-6);
    let out = tr.iter().find(|x| x["to"].is_null()).unwrap();
    assert!((out["start"].as_f64().unwrap() + out["duration"].as_f64().unwrap() - 6.0).abs() < 0.05, "ends at the clip's end: {out}");
    if let Ok(p) = std::env::var("KLIPP_SNAPSHOT4_OUT") { std::fs::write(p, b.snapshot()).unwrap(); }
}

#[test]
fn fade_at_a_cut_is_one_sided_and_replaces_the_crossfade() {
    // two clips that touch at 3 s, on V1 and A1
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    for (inn, at) in [(1, 0.0), (5, 3.0)] {
        ok(&mut b, "project.setMarks", json!({"item": 1, "in": inn * tps, "out": (inn + 3) * tps - tps / 25}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.insert", json!({}));
    }
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = snap["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    let (v0, v1) = (v[0]["id"].as_u64().unwrap(), v[1]["id"].as_u64().unwrap());
    let a = snap["sequence"]["audio"][0]["clips"].as_array().unwrap().clone();
    let a0 = a[0]["id"].as_u64().unwrap();
    // a crossfade first (the engine's command, as dragging across the cut gives)
    ok(&mut b, "sequence.applyVideoTransition", json!({"clip": v0, "effect": "cross_dissolve", "frames": 20, "edge": "out"}));
    // the fade handle dragged back into the first clip: a fade out that ends at the cut, the second clip untouched
    ok(&mut b, "klipp.fadeAtCut", json!({"clip": v0, "effect": "cross_dissolve", "frames": 25, "edge": "out"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let tr = snap["sequence"]["video"][0]["transitions"].as_array().unwrap().clone();
    assert_eq!(tr.len(), 1, "the crossfade is replaced: {tr:?}");
    assert_eq!(tr[0]["from"], v0);
    assert!(tr[0]["to"].is_null(), "one-sided: {tr:?}");
    assert!((tr[0]["start"].as_f64().unwrap() - 2.0).abs() < 1e-6 && (tr[0]["duration"].as_f64().unwrap() - 1.0).abs() < 1e-6, "{tr:?}");
    // a fade in on the second clip, also at the cut
    ok(&mut b, "klipp.fadeAtCut", json!({"clip": v1, "effect": "cross_dissolve", "frames": 10, "edge": "in"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let tr = snap["sequence"]["video"][0]["transitions"].as_array().unwrap().clone();
    assert_eq!(tr.len(), 2, "{tr:?}");
    let fin = tr.iter().find(|x| x["to"] == v1).unwrap();
    assert!(fin["from"].is_null() && (fin["start"].as_f64().unwrap() - 3.0).abs() < 1e-6 && (fin["duration"].as_f64().unwrap() - 0.4).abs() < 1e-6, "{fin}");
    // longer than the clip: the clip's length
    ok(&mut b, "klipp.fadeAtCut", json!({"clip": v0, "effect": "cross_dissolve", "frames": 500, "edge": "out"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let out = snap["sequence"]["video"][0]["transitions"].as_array().unwrap().iter().find(|x| x["from"] == v0).unwrap().clone();
    assert!((out["start"].as_f64().unwrap()).abs() < 1e-6 && (out["duration"].as_f64().unwrap() - 3.0).abs() < 1e-6, "{out}");
    // audio as well, and one undo step each
    ok(&mut b, "klipp.fadeAtCut", json!({"clip": a0, "effect": "constant_power", "frames": 25, "edge": "out", "audio": true}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let at = snap["sequence"]["audio"][0]["transitions"].as_array().unwrap().clone();
    assert!(at.len() == 1 && at[0]["to"].is_null() && at[0]["from"] == a0, "{at:?}");
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["sequence"]["audio"][0]["transitions"].as_array().unwrap().is_empty());
}

/// The moves a clip's own edge can have (TransitionType.EDGE_MOVES in Transitions.kt): one-sided also where two clips
/// meet, each edge its own, with its direction – and the same after its length is changed, Undo and Redo, save and open.
#[test]
fn moves_on_one_edge_are_separate_and_keep_their_direction() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    for (inn, at) in [(1, 0.0), (5, 3.0)] {
        ok(&mut b, "project.setMarks", json!({"item": 1, "in": inn * tps, "out": (inn + 3) * tps - tps / 25}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.insert", json!({}));
    }
    fn fades(b: &Bridge) -> Vec<Value> {
        let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
        s["sequence"]["video"][0]["transitions"].as_array().unwrap().clone()
    }
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = s["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    let (v0, v1) = (v[0]["id"].as_u64().unwrap(), v[1]["id"].as_u64().unwrap());
    let near = |x: &Value, k: &str, v: f64| (x[k].as_f64().unwrap() - v).abs() < 1e-6;
    for effect in ["whip", "roll", "radial_blur", "cross_zoom", "push", "light_leak"] {
        ok(&mut b, "klipp.fadeAtCut", json!({"clip": v0, "effect": effect, "frames": 25, "edge": "out", "audio": false, "reverse": true}));
        ok(&mut b, "klipp.fadeAtCut", json!({"clip": v1, "effect": effect, "frames": 10, "edge": "in", "audio": false}));
        let t = fades(&b);
        assert_eq!(t.len(), 2, "{effect}: {t:?}");
        let out = t.iter().find(|x| x["from"] == v0).unwrap();
        let inn = t.iter().find(|x| x["to"] == v1).unwrap();
        assert!(out["effect"] == effect && out["to"].is_null() && out["reverse"] == true && near(out, "start", 2.0) && near(out, "duration", 1.0), "{out}");
        assert!(inn["effect"] == effect && inn["from"].is_null() && inn["reverse"] == false && near(inn, "start", 3.0) && near(inn, "duration", 0.4), "{inn}");
        // another length: it still ends at the cut, with its look
        ok(&mut b, "sequence.setTransition", json!({"transition": out["id"], "frames": 50}));
        let after = fades(&b);
        let out = after.iter().find(|x| x["from"] == v0).unwrap();
        assert!(out["effect"] == effect && out["to"].is_null() && out["reverse"] == true && near(out, "start", 1.0) && near(out, "duration", 2.0), "{out}");
        ok(&mut b, "edit.undo", json!({}));
        assert_eq!(fades(&b), t, "{effect}: undo");
        ok(&mut b, "edit.redo", json!({}));
        assert_eq!(fades(&b), after, "{effect}: redo");
        // saved, and opened in a new engine
        let dir = std::env::temp_dir().join(format!("klipp-edge-{}-{effect}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let proj = dir.join("edge.fcproj");
        ok(&mut b, "file.save", json!({"path": proj.to_string_lossy()}));
        let mut b2 = Bridge::new();
        ok(&mut b2, "file.open", json!({"path": proj.to_string_lossy()}));
        assert_eq!(fades(&b2), after, "{effect}: opened again");
        std::fs::remove_dir_all(&dir).ok();
    }
}

#[test]
fn edge_crossfade_replaces_in_one_step_and_atomically() {
    // Changing the transition at a clip's edge into a crossfade – the fade dot dragged across the cut, a fade length
    // chosen in Properties – is one bridge edit: one undo step back to exactly what was there, and a refused change
    // leaves the old transition in place (the app used to remove it and apply the new one as two engine edits).
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    for (inn, at) in [(1, 0.0), (5, 3.0)] {
        ok(&mut b, "project.setMarks", json!({"item": 1, "in": inn * tps, "out": (inn + 3) * tps - tps / 25}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.insert", json!({}));
    }
    fn state(b: &Bridge, kind: &str) -> (Vec<Value>, usize, u64) {
        let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
        let tr = s["sequence"][kind][0]["transitions"].as_array().unwrap().clone();
        (tr, s["undoIds"].as_array().unwrap().len(), s["redoCount"].as_u64().unwrap())
    }
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = s["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    let (v0, v1) = (v[0]["id"].as_u64().unwrap(), v[1]["id"].as_u64().unwrap());
    let a = s["sequence"]["audio"][0]["clips"].as_array().unwrap().clone();
    let (a0, a1) = (a[0]["id"].as_u64().unwrap(), a[1]["id"].as_u64().unwrap());
    let near = |x: &Value, k: &str, v: f64| (x[k].as_f64().unwrap() - v).abs() < 1e-6;

    for (kind, c0, c1, effect, audio) in [("video", v0, v1, "cross_dissolve", false), ("audio", a0, a1, "constant_power", true)] {
        // a fade in on the second clip, at the cut
        ok(&mut b, "klipp.fadeAtCut", json!({"clip": c1, "effect": effect, "frames": 10, "edge": "in", "audio": audio}));
        let (t0, n0, _) = state(&b, kind);
        assert!(t0.len() == 1 && t0[0]["from"].is_null() && near(&t0[0], "start", 3.0) && near(&t0[0], "duration", 0.4), "{kind}: {t0:?}");
        // dragged across the cut: a crossfade centred on it, in one step, nothing left to redo
        ok(&mut b, "klipp.fadeAtCut", json!({"clip": c1, "effect": effect, "frames": 20, "edge": "in", "audio": audio, "cross": true}));
        let (t1, n1, redo) = state(&b, kind);
        assert_eq!(t1.len(), 1, "{kind}: the fade is replaced: {t1:?}");
        assert!(t1[0]["from"] == c0 && t1[0]["to"] == c1, "{kind}: a crossfade into the neighbour: {t1:?}");
        assert!(near(&t1[0], "start", 2.6) && near(&t1[0], "duration", 0.8), "{kind}: centred on the cut: {t1:?}");
        assert_eq!((n1, redo), (n0 + 1, 0), "{kind}: one undo step");
        // one Undo: exactly the fade again; Redo: the crossfade
        ok(&mut b, "edit.undo", json!({}));
        assert_eq!(state(&b, kind).0, t0, "{kind}: one undo brings the fade back");
        ok(&mut b, "edit.redo", json!({}));
        assert_eq!(state(&b, kind).0, t1, "{kind}: redo gives the crossfade");
        // a refused change leaves everything as it was
        let r: Value = serde_json::from_str(&b.execute("klipp.fadeAtCut", &json!({"clip": c1, "effect": "nope", "frames": 30, "edge": "in", "audio": audio, "cross": true}).to_string())).unwrap();
        assert_eq!(r["ok"], false, "{r}");
        assert_eq!(state(&b, kind), (t1.clone(), n1, 0), "{kind}: nothing changed on failure");
        // back to a fade (dragged into the clip): one step as well
        ok(&mut b, "klipp.fadeAtCut", json!({"clip": c1, "effect": effect, "frames": 10, "edge": "in", "audio": audio}));
        let (t2, n2, _) = state(&b, kind);
        assert!(t2.len() == 1 && t2[0]["from"].is_null() && n2 == n1 + 1, "{kind}: {t2:?}");
    }

    // the neighbour's fade out that ends at the shared cut goes too (the engine's own replace rule): no stacked transitions
    ok(&mut b, "klipp.fadeAtCut", json!({"clip": v0, "effect": "cross_dissolve", "frames": 25, "edge": "out"}));
    assert_eq!(state(&b, "video").0.len(), 2);
    ok(&mut b, "klipp.fadeAtCut", json!({"clip": v1, "effect": "cross_dissolve", "frames": 20, "edge": "in", "cross": true}));
    let (t, _, _) = state(&b, "video");
    assert!(t.len() == 1 && t[0]["from"] == v0 && t[0]["to"] == v1, "{t:?}");

    // a crossfade with its own look keeps it when only its length changes
    ok(&mut b, "sequence.applyVideoTransition", json!({"clip": v1, "effect": "dip_to_black", "frames": 20, "edge": "in", "reverse": true}));
    let (t, n, _) = state(&b, "video");
    assert!(t.len() == 1 && t[0]["effect"] == "dip_to_black" && t[0]["reverse"] == true, "{t:?}");
    ok(&mut b, "klipp.fadeAtCut", json!({"clip": v1, "effect": "cross_dissolve", "frames": 30, "edge": "in", "cross": true}));
    let (t, n2, _) = state(&b, "video");
    assert!(t.len() == 1 && t[0]["effect"] == "dip_to_black" && t[0]["reverse"] == true, "the look stays: {t:?}");
    assert!(near(&t[0], "start", 2.4) && near(&t[0], "duration", 1.2) && n2 == n + 1, "{t:?}");
}

#[test]
fn caption_delete() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let dir = std::env::temp_dir().join(format!("klipp-srt2-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let srt = dir.join("a.srt");
    std::fs::write(&srt, "1\n00:00:00,500 --> 00:00:02,000\nEtt\n\n2\n00:00:02,500 --> 00:00:04,000\nTvå\n").unwrap();
    ok(&mut b, "captions.import", json!({"path": srt.to_string_lossy()}));
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let id = s["sequence"]["captions"][0]["id"].as_u64().unwrap();
    ok(&mut b, "captions.delete", json!({"captions": [id]}));
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s["sequence"]["captions"].as_array().unwrap().len(), 1);
    assert_eq!(s["sequence"]["captions"][0]["text"], "Två");
    std::fs::remove_dir_all(&dir).ok();
}

/// Keyframes: scale animated 100 → 50 % over the clip, moved and deleted; opacity toggled off/on.
#[test]
fn keyframes_add_move_delete() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": 2 * tps, "out": 6 * tps - tps / 25}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "playhead.set", json!({"seconds": 1.0}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
    // the clip sits at 1–5 s, source from 2 s
    ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "motion", "param": "scale", "value": 100.0, "keyframe": true, "time": tps}));
    ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "motion", "param": "scale", "value": 50.0, "time": 3 * tps}));
    ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "motion", "param": "position", "value": [100.0, 100.0], "keyframe": true, "time": 2 * tps}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let cl = &snap["sequence"]["video"][0]["clips"][0];
    println!("kf -> {}", cl["kf"]);
    let sk = cl["kf"]["scale"].as_array().unwrap();
    assert_eq!(sk.len(), 2, "animated parameter: new value at another time = new keyframe");
    assert!((sk[0]["t"].as_f64().unwrap() - 1.0).abs() < 1e-6);
    assert!((sk[1]["t"].as_f64().unwrap() - 3.0).abs() < 1e-6);
    assert_eq!(sk[1]["v"][0], 50.0);
    assert_eq!(sk[0]["mt"].as_i64().unwrap(), 2 * tps, "media time = source 2 s");
    assert_eq!(cl["kf"]["position"][0]["v"][1], 100.0);
    // move the second keyframe to 4 s (timeline) = source 5 s, and set smooth interpolation
    let mt = sk[1]["mt"].as_i64().unwrap();
    ok(&mut b, "effects.moveKeyframe", json!({"clip": c, "effect": "motion", "param": "scale", "mediaTime": mt, "to": 5 * tps}));
    ok(&mut b, "effects.setInterpolation", json!({"clip": c, "effect": "motion", "param": "scale", "mediaTime": 2 * tps, "interpolation": "autoBezier"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let sk = snap["sequence"]["video"][0]["clips"][0]["kf"]["scale"].as_array().unwrap().clone();
    assert!((sk[1]["t"].as_f64().unwrap() - 4.0).abs() < 1e-6, "{sk:?}");
    assert_eq!(sk[0]["interp"], "AutoBezier");
    ok(&mut b, "effects.deleteKeyframe", json!({"clip": c, "effect": "motion", "param": "scale", "mediaTime": 5 * tps}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["video"][0]["clips"][0]["kf"]["scale"].as_array().unwrap().len(), 1);
    // stopwatch off = static value, no keyframes
    ok(&mut b, "effects.toggleAnimation", json!({"clip": c, "effect": "motion", "param": "position"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["sequence"]["video"][0]["clips"][0]["kf"]["position"].is_null(), "{}", snap["sequence"]["video"][0]["clips"][0]["kf"]);
    if let Ok(p) = std::env::var("KLIPP_SNAPSHOT5_OUT") {
        ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "motion", "param": "scale", "value": 50.0, "time": 3 * tps}));
        ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "opacity", "param": "opacity", "value": 100.0, "keyframe": true, "time": tps}));
        ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "opacity", "param": "opacity", "value": 0.0, "time": 5 * tps - tps / 25}));
        std::fs::write(p, b.snapshot()).unwrap();
    }
}

/// F42: animation off keeps the value at the app's playhead in one step – the app sets the engine's playhead first
/// (toggleAnimation keeps the value at the engine's own playhead, which is usually somewhere else), then toggles.
#[test]
fn animation_off_keeps_the_value_at_the_playhead_in_one_step() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": 0, "out": 6 * tps - tps / 25}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "playhead.set", json!({"seconds": 0.0}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
    // scale 100 at 1 s, 150 at 3 s: 125 at 2 s
    ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "motion", "param": "scale", "value": 100.0, "keyframe": true, "time": tps}));
    ok(&mut b, "effects.setParam", json!({"clip": c, "effect": "motion", "param": "scale", "value": 150.0, "time": 3 * tps}));
    // the engine's playhead is left at the first key (as an earlier edit leaves it); the app's stands at 2 s
    ok(&mut b, "playhead.set", json!({"time": tps}));
    let steps0 = serde_json::from_str::<Value>(&b.snapshot()).unwrap()["undoIds"].as_array().map(|a| a.len()).unwrap_or(0);
    // the app's plan (ProjectController.toggleAnimationLocked)
    ok(&mut b, "playhead.set", json!({"time": 2 * tps}));
    ok(&mut b, "effects.toggleAnimation", json!({"clip": c, "effect": "motion", "param": "scale"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let cl = &snap["sequence"]["video"][0]["clips"][0];
    assert!(cl["kf"]["scale"].is_null(), "{}", cl["kf"]);
    assert!((cl["scale"].as_f64().unwrap() - 125.0).abs() < 1e-6, "kept {}", cl["scale"]);
    assert_eq!(snap["undoIds"].as_array().map(|a| a.len()).unwrap_or(0), steps0 + 1, "one undo step");
    // and one Undo brings the curve back whole
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["video"][0]["clips"][0]["kf"]["scale"].as_array().map(|a| a.len()), Some(2));
    // without the playhead set first (the old plan): the value at the engine's own playhead, 100 – not 125
    ok(&mut b, "playhead.set", json!({"time": tps}));
    ok(&mut b, "effects.toggleAnimation", json!({"clip": c, "effect": "motion", "param": "scale"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!((snap["sequence"]["video"][0]["clips"][0]["scale"].as_f64().unwrap() - 100.0).abs() < 1e-6);
}

/// Project settings: resolution and frame rate can be changed afterwards.
/// The project's Mono/Stereo choice reaches the snapshot (the app plays and exports by it), also after save and open.
#[test]
fn project_mix_reaches_snapshot() {
    let dir = std::env::temp_dir().join(format!("klipp-mix-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let proj = dir.join("mono.fcproj");
    let mut b = Bridge::new();
    ok(&mut b, "file.newSequence", json!({"width": 16, "height": 16, "fps": 25.0, "mix": "Mono"}));
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s["sequence"]["mix"], "Mono");
    ok(&mut b, "file.save", json!({"path": proj.to_string_lossy()}));
    let mut b2 = Bridge::new();
    ok(&mut b2, "file.open", json!({"path": proj.to_string_lossy()}));
    let s: Value = serde_json::from_str(&b2.snapshot()).unwrap();
    assert_eq!(s["sequence"]["mix"], "Mono");
    // a Stereo project, and one made without a mix, are Stereo
    for p in [json!({"width": 16, "height": 16, "fps": 25.0, "mix": "Stereo"}), json!({"width": 16, "height": 16, "fps": 25.0})] {
        let mut b = Bridge::new();
        ok(&mut b, "file.newSequence", p);
        let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
        assert_eq!(s["sequence"]["mix"], "Stereo");
    }
    std::fs::remove_dir_all(&dir).ok();
}

#[test]
fn sequence_settings_change() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 3 * tps - tps / 25}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let r = ok(&mut b, "sequence.settings", json!({"width": 1080, "height": 1920, "fps": 30.0, "scaleMotion": false}));
    println!("settings -> {r}");
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s["sequence"]["width"], 1080);
    assert_eq!(s["sequence"]["height"], 1920);
    assert!((s["fps"].as_f64().unwrap() - 30.0).abs() < 1e-6);
    assert_eq!(s["sequence"]["video"][0]["clips"].as_array().unwrap().len(), 1);
    assert!(s["sequence"]["sampleRate"].as_u64().unwrap() >= 44100);
    ok(&mut b, "sequence.settings", json!({"fps": 23.976}));
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!((s["fps"].as_f64().unwrap() - 23.976).abs() < 0.01, "{}", s["fps"]);
}

#[test]
#[ignore]
fn dump_commands() {
    let mut out = String::new();
    for c in filmcraft_engine::commands::command_specs() {
        out.push_str(&format!("{}\t{}\t{}\n", c.id, c.label, c.params));
    }
    std::fs::write(std::env::var("KLIPP_DUMP").unwrap(), out).unwrap();
}

/// Exploration of the engine's capabilities with real clips (run by hand).
#[test]
#[ignore]
fn explore_engine() {
    let mut b = Bridge::new();
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    let run = |b: &mut Bridge, id: &str, p: Value| {
        let t = std::time::Instant::now();
        let r = b.execute(id, &p.to_string());
        let s = if r.len() > 600 { format!("{}…", &r[..600]) } else { r.clone() };
        println!("== {id} ({} ms): {s}", t.elapsed().as_millis());
        serde_json::from_str::<Value>(&r).unwrap()
    };
    run(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("klipp_b.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let items: Vec<u64> = snap["media"].as_array().unwrap().iter().map(|m| m["id"].as_u64().unwrap()).collect();
    run(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    run(&mut b, "timeline.place", json!({"item": items[0], "track": "V1", "audioTrack": "A1", "seconds": 0.0, "insert": false}));
    run(&mut b, "timeline.place", json!({"item": items[1], "track": "V1", "audioTrack": "A1", "seconds": 10.0, "insert": false}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let a1 = snap["sequence"]["audio"][0]["clips"].as_array().unwrap().clone();
    let v1 = snap["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    println!("V1 {:?}", v1.iter().map(|c| (c["id"].clone(), c["start"].clone(), c["duration"].clone())).collect::<Vec<_>>());
    let ac = a1[0]["id"].as_u64().unwrap();
    let vc0 = v1[0]["id"].as_u64().unwrap();
    let vc1 = v1[1]["id"].as_u64().unwrap();
    run(&mut b, "effects.apply", json!({"clips": [ac], "effect": "DeNoise"}));
    run(&mut b, "effects.apply", json!({"clips": [ac], "effect": "Parametric Equalizer"}));
    run(&mut b, "effects.apply", json!({"clips": [ac], "effect": "Dynamics"}));
    {
        let q = b.session.active_sequence().unwrap();
        let it = q.audio_tracks[0].items.iter().find(|i| i.id.0 == ac).unwrap();
        for (i, e) in it.effects.iter().enumerate() {
            println!("fx[{i}] {} enabled={} params={:?}", e.effect, e.enabled, e.params.keys().collect::<Vec<_>>());
        }
    }
    run(&mut b, "essentialSound.autoMatch", json!({"clips": [ac], "target": -16.0}));
    run(&mut b, "clip.audioPeak", json!({"clips": [ac]}));
    run(&mut b, "mixer.setKeyframe", json!({"strip": "A1", "lane": "volume", "time": 2 * tps, "value": -6.0}));
    run(&mut b, "mixer.setKeyframe", json!({"strip": "A1", "lane": "volume", "time": 4 * tps, "value": 0.0}));
    run(&mut b, "mixer.inspect", json!({"time": 3 * tps}));
    run(&mut b, "timeline.roll", json!({"left": vc0, "right": vc1, "deltaFrames": -10}));
    run(&mut b, "timeline.slip", json!({"clip": vc1, "deltaFrames": 12}));
    run(&mut b, "timeline.slide", json!({"clip": vc1, "deltaFrames": -5}));
    run(&mut b, "timeline.setTrack", json!({"track": "V1", "locked": true}));
    run(&mut b, "timeline.slip", json!({"clip": vc1, "deltaFrames": 12}));
    run(&mut b, "timeline.setTrack", json!({"track": "V1", "locked": false, "syncLock": true}));
    run(&mut b, "clip.frameHold", json!({"clips": [vc0], "time": tps}));
    run(&mut b, "clip.speedDuration", json!({"clips": [vc1], "speed": 100, "reverse": true, "ripple": false}));
    run(&mut b, "clip.insertFrameHoldSegment", json!({"clip": vc1, "seconds": 1.0}));
    run(&mut b, "timeline.select", json!({"clips": [vc0]}));
    run(&mut b, "clip.nest", json!({"name": "Nästlad"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    println!("V1 after: {}", snap["sequence"]["video"][0]["clips"]);
    run(&mut b, "file.newBin", json!({"name": "Intervjuer"}));
    run(&mut b, "project.items", json!({"recursive": true}));
    run(&mut b, "media.proxyPresets", json!({}));
    let dir = std::env::temp_dir().join("klipp-proxy");
    std::fs::create_dir_all(&dir).unwrap();
    run(&mut b, "media.createProxies", json!({"items": [items[0]], "preset": "h264_quarter", "destination": dir.to_string_lossy(), "wait": true}));
    run(&mut b, "media.status", json!({"item": items[0]}));
    let wav = std::env::temp_dir().join("klipp-mix.wav");
    run(&mut b, "file.exportMedia", json!({"path": wav.to_string_lossy(), "format": "wav", "wait": true}));
    println!("wav: {:?}", std::fs::metadata(&wav).map(|m| m.len()));
    run(&mut b, "sequence.transcribe", json!({"track": "A1", "language": "auto"}));
    run(&mut b, "file.listAutoSaves", json!({}));
    run(&mut b, "export.formats", json!({}));
}

/// Audio round 0.15: effects in the snapshot, the effect chain (live parameters), volume automation, loudness.
#[test]
fn audio_fx_chain_automation_loudness() {
    let mut b = Bridge::new();
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let item = snap["media"][0]["id"].as_u64().unwrap();
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "timeline.place", json!({"item": item, "track": "V1", "audioTrack": "A1", "seconds": 0.0, "insert": false}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let ac = snap["sequence"]["audio"][0]["clips"][0]["id"].as_u64().unwrap();
    assert!(snap["sequence"]["audio"][0]["clips"][0]["afx"].is_null(), "no effects yet");
    assert!(b.fx_chain(ac).is_none());

    ok(&mut b, "effects.apply", json!({"clips": [ac], "effect": "denoise"}));
    ok(&mut b, "effects.apply", json!({"clips": [ac], "effect": "parametric_eq"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let afx = snap["sequence"]["audio"][0]["clips"][0]["afx"].as_array().unwrap().clone();
    assert_eq!(afx.len(), 2);
    assert_eq!(afx[0]["id"], "denoise");
    assert_eq!(afx[0]["p"]["amount"], 40.0);
    let deq = afx[1]["i"].as_u64().unwrap();
    ok(&mut b, "effects.setParam", json!({"clip": ac, "effect": deq, "param": "low_gain", "value": 6.0}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["audio"][0]["clips"][0]["afx"][1]["p"]["low_gain"], 6.0);

    // the chain processes audio and accepts live parameters
    let mut chain = b.fx_chain(ac).expect("chain");
    let mut sig: Vec<f32> = (0..9600).map(|i| ((i as f32 * 0.05).sin() * 0.3) + (((i * 7919) % 1000) as f32 / 1000.0 - 0.5) * 0.05).collect();
    let orig = sig.clone();
    chain.process(&mut sig, 2, 48000);
    assert!(sig.iter().all(|v| v.is_finite()));
    assert!(sig.iter().zip(&orig).any(|(a, o)| (a - o).abs() > 1e-4), "the effects change the signal");
    assert!(chain.set_param(afx[0]["i"].as_u64().unwrap() as usize, "amount", 90.0));
    assert!(!chain.set_param(99, "amount", 1.0), "unknown effect");
    let mut s2 = orig.clone();
    chain.process(&mut s2, 2, 48000);
    assert!(s2.iter().all(|v| v.is_finite()));
    // mono
    let mut m = vec![0.1f32; 480];
    chain.process(&mut m, 1, 44100);
    assert!(m.iter().all(|v| v.is_finite()));

    // the same chain built from the snapshot's JSON (as Kotlin does) gives the same audio as from the session
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let mut from_json = audio::FxChain::from_json(&snap["sequence"]["audio"][0]["clips"][0]["afx"]).expect("chain from JSON");
    let mut from_sess = b.fx_chain(ac).unwrap();
    let (mut x1, mut x2) = (orig.clone(), orig.clone());
    from_json.process(&mut x1, 2, 48000);
    from_sess.process(&mut x2, 2, 48000);
    assert!(x1.iter().zip(&x2).all(|(a, b)| (a - b).abs() < 1e-6), "JSON chain = session chain");
    println!("chain latency: {} samples", from_sess.latency_at(48000));
    // curves for the graphical editors (the engine's own DSP)
    let eq = json!({"id": "parametric_eq", "p": {"low_gain": 6.0}});
    let r = audio::curve(&eq, "response", &[50.0, 1000.0, 10000.0]).unwrap();
    assert!(r[0] > 3.0 && r[1].abs() < 1.0 && r[2].abs() < 1.0, "bass raised: {r:?}");
    let comp = json!({"id": "dynamics_rack", "p": {"comp_on": 1.0, "comp_threshold": -20.0, "comp_ratio": 4.0}});
    let t = audio::curve(&comp, "transfer", &[-40.0, -20.0, 0.0]).unwrap();
    assert!((t[0] + 40.0).abs() < 0.5 && (t[1] + 20.0).abs() < 0.5 && (t[2] + 15.0).abs() < 0.5, "4:1 above −20 dB: {t:?}");
    assert!(audio::curve(&json!({"id": "denoise", "p": {}}), "response", &[100.0]).is_some(), "no curve = zeros");
    assert!(audio::curve(&json!({"id": "does_not_exist"}), "response", &[100.0]).is_none());
    // the registry: a freed id does nothing
    let id = audio::chain_new(from_json);
    assert!(audio::chain_get(id).is_some());
    audio::chain_free(id);
    assert!(audio::chain_get(id).is_none());

    // a disabled effect isn't included in the chain, but shows in the snapshot
    ok(&mut b, "effects.toggleEnabled", json!({"clip": ac, "index": afx[0]["i"]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["audio"][0]["clips"][0]["afx"][0]["on"], false);

    // split: both halves keep the effects
    ok(&mut b, "timeline.razor", json!({"time": 3 * tps}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    for c in snap["sequence"]["audio"][0]["clips"].as_array().unwrap() {
        assert_eq!(c["afx"].as_array().map(|a| a.len()), Some(2), "{c}");
    }
    ok(&mut b, "edit.undo", json!({}));

    // volume automation on A1
    ok(&mut b, "mixer.setKeyframe", json!({"strip": "A1", "lane": "volume", "time": 2 * tps, "value": -6.0}));
    ok(&mut b, "mixer.setKeyframe", json!({"strip": "A1", "lane": "volume", "time": 4 * tps, "value": 0.0}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let kf = snap["sequence"]["audio"][0]["volKf"].as_array().unwrap().clone();
    assert_eq!(kf.len(), 2);
    assert!((kf[0][0].as_f64().unwrap() - 2.0).abs() < 1e-6 && kf[0][1] == -6.0);
    assert_eq!(snap["sequence"]["audio"][0]["autoMode"], "Read");

    // voice-over: audio only on A2 at 1 s (no picture is added)
    let v_before = snap["sequence"]["video"][0]["clips"].as_array().unwrap().len();
    ok(&mut b, "timeline.place", json!({"item": item, "track": "A2", "seconds": 1.0, "insert": false, "video": false}));
    let s2: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s2["sequence"]["video"][0]["clips"].as_array().unwrap().len(), v_before, "no picture");
    let a2 = s2["sequence"]["audio"][1]["clips"].as_array().unwrap();
    assert_eq!(a2.len(), 1);
    assert!((a2[0]["start"].as_f64().unwrap() - 1.0).abs() < 1e-6);
    ok(&mut b, "edit.undo", json!({}));

    // loudness of the mix (the engine's WAV export)
    let wav = std::env::temp_dir().join(format!("klipp-loud-{}.wav", std::process::id()));
    ok(&mut b, "file.exportMedia", json!({"path": wav.to_string_lossy(), "format": "wav", "wait": true}));
    let (lufs, tp, _lra) = audio::measure_wav(&wav.to_string_lossy()).unwrap();
    println!("mix: {lufs:.1} LUFS, peak {tp:.1} dBTP");
    assert!(lufs > -60.0 && lufs < 0.0, "{lufs}");
    assert!(tp < 1.0);
    std::fs::remove_file(&wav).ok();
    assert!(audio::measure_wav("/does/not/exist.wav").is_err());
}

#[test]
#[ignore]
fn explore_reverse_render() {
    let mut b = Bridge::new();
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let item = snap["media"][0]["id"].as_u64().unwrap();
    ok(&mut b, "file.newSequence", json!({"name": "rev", "width": 1280, "height": 720, "fps": 25.0, "video": 1, "audio": 1}));
    ok(&mut b, "timeline.place", json!({"item": item, "track": "V1", "audioTrack": "A1", "seconds": 0.0, "insert": false, "sourceIn": 2 * tps, "duration": 4 * tps}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
    let a = snap["sequence"]["audio"][0]["clips"][0]["id"].as_u64().unwrap();
    ok(&mut b, "clip.speedDuration", json!({"clips": [v, a], "speed": 100, "reverse": true, "ripple": false}));
    let out = std::env::temp_dir().join("klipp-rev.mp4");
    let t = std::time::Instant::now();
    let r = ok(&mut b, "file.exportMedia", json!({"path": out.to_string_lossy(), "format": "h264", "wait": true, "crf": 18}));
    println!("reverse render {} ms: {r}", t.elapsed().as_millis());
    println!("{:?}", std::fs::metadata(&out).map(|m| m.len()));
    println!("{}", b.snapshot());
}

/// Editing round 0.16: undo groups, reverse/freeze frame in the snapshot, nesting, rendering.
/// Paused (0.16 isn't done: reverse doesn't show in the snapshot yet) – run by hand.
#[test]
#[ignore]
fn edit_round_groups_nests_render() {
    let mut b = Bridge::new();
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("klipp_b.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let items: Vec<u64> = snap["media"].as_array().unwrap().iter().map(|m| m["id"].as_u64().unwrap()).collect();
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "timeline.place", json!({"item": items[0], "track": "V1", "audioTrack": "A1", "seconds": 0.0, "insert": false}));
    ok(&mut b, "timeline.place", json!({"item": items[1], "track": "V1", "audioTrack": "A1", "seconds": 10.0, "insert": false}));
    let undo0 = b.session.history.undo.len();

    // group: three splits = one undo step
    ok(&mut b, "klipp.beginGroup", json!({}));
    for t in [2, 4, 6] {
        ok(&mut b, "timeline.razor", json!({"time": t * tps}));
    }
    let r = ok(&mut b, "klipp.endGroup", json!({"label": "Hastighetsramp"}));
    assert_eq!(r["merged"], 3);
    assert_eq!(b.session.history.undo.len(), undo0 + 1);
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["video"][0]["clips"].as_array().unwrap().len(), 5);
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["video"][0]["clips"].as_array().unwrap().len(), 2, "one undo removes the whole group");
    let r = ok(&mut b, "klipp.endGroup", json!({}));
    assert_eq!(r["merged"], 0, "a group without a start does nothing");

    // withLast: a follow-up to the step just made is undone with it (a cut, then the app's change to a piece)
    let before = b.session.history.undo.len();
    ok(&mut b, "timeline.razor", json!({"time": 3 * tps}));
    let label = b.session.history.undo.last().unwrap().0.clone();
    ok(&mut b, "klipp.beginGroup", json!({"withLast": true}));
    ok(&mut b, "timeline.razor", json!({"time": 5 * tps}));
    let r = ok(&mut b, "klipp.endGroup", json!({}));
    assert_eq!(r["merged"], 2);
    assert_eq!(b.session.history.undo.len(), before + 1);
    assert_eq!(b.session.history.undo.last().unwrap().0, label, "the step keeps the edit's own name");
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["video"][0]["clips"].as_array().unwrap().len(), 2, "one undo takes back the edit and its follow-up");

    // reverse and freeze frame show in the snapshot
    let v1: Vec<u64> = snap["sequence"]["video"][0]["clips"].as_array().unwrap().iter().map(|c| c["id"].as_u64().unwrap()).collect();
    ok(&mut b, "clip.speedDuration", json!({"clips": [v1[1]], "speed": 100, "reverse": true, "ripple": false}));
    ok(&mut b, "clip.frameHold", json!({"clips": [v1[0]], "time": 3 * tps}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c0 = &snap["sequence"]["video"][0]["clips"][0];
    let c1 = &snap["sequence"]["video"][0]["clips"][1];
    assert_eq!(c1["reverse"], true);
    assert!((c0["hold"].as_f64().unwrap() - 3.0).abs() < 1e-6, "{c0}");
    assert!(c1["hold"].is_null());

    // nest the first clip: the nest sequence is included in the snapshot
    ok(&mut b, "timeline.select", json!({"clips": [v1[0]], "add": false, "toggle": false}));
    let n = ok(&mut b, "clip.nest", json!({"name": "Nästlad"}));
    let seq_id = n["sequence"].as_u64().unwrap();
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let nest = &snap["sequence"]["nests"][seq_id.to_string()];
    assert!(nest.is_object(), "nests: {}", snap["sequence"]["nests"]);
    assert_eq!(nest["video"][0]["clips"][0]["item"], items[0]);
    assert!((nest["video"][0]["clips"][0]["hold"].as_f64().unwrap() - 3.0).abs() < 1e-6, "the freeze frame is carried into the nest");

    // rendering (separate session): reversed picture and audio
    let out = std::env::temp_dir().join(format!("klipp-r-{}.mp4", std::process::id()));
    let r = render::render_clip(&media("klipp_a.mp4"), 1.0, 1.0, true, None, true, 320, 180, 25.0, &out.to_string_lossy()).unwrap();
    assert_eq!(r["result"]["frames"], 25, "{r}");
    let wav = std::env::temp_dir().join(format!("klipp-r-{}.wav", std::process::id()));
    render::render_clip(&media("klipp_a.mp4"), 1.0, 1.0, true, None, false, 320, 180, 25.0, &wav.to_string_lossy()).unwrap();
    assert!(std::fs::metadata(&wav).unwrap().len() > 40_000);
    let hold = render::render_clip(&media("klipp_a.mp4"), 1.0, 2.0, false, Some(1.5), true, 320, 180, 25.0, &out.to_string_lossy()).unwrap();
    assert_eq!(hold["result"]["frames"], 50);
    assert!(render::render_clip("/does/not/exist.mp4", 0.0, 1.0, true, None, true, 320, 180, 25.0, &out.to_string_lossy()).is_err());
    std::fs::remove_file(&out).ok();
    std::fs::remove_file(&wav).ok();
}

/// Delete the video clip in a linked pair (edit.clear and edit.rippleDelete): what happens to the audio, and can it be undone?
#[test]
fn delete_linked_clip_and_undo() {
    for cmd in ["edit.clear", "edit.rippleDelete"] {
        let mut b = Bridge::new();
        ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
        ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
        let tps = filmcraft_engine::time::TICKS_PER_SECOND;
        ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 5 * tps - tps / 25}));
        ok(&mut b, "source.open", json!({"item": 1}));
        ok(&mut b, "source.insert", json!({}));
        let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
        let v = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
        println!("selection before: {:?}", b.session.state.selection);
        let r: Value = serde_json::from_str(&b.execute("timeline.select", &json!({"clips": []}).to_string())).unwrap();
        println!("deselect -> {r} {:?}", b.session.state.selection);
        let undo_before = b.session.history.undo.len();
        let r: Value = serde_json::from_str(&b.execute(cmd, &json!({"clips": [v]}).to_string())).unwrap();
        println!("{cmd} -> {r}");
        let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
        println!("{cmd}: video {} audio {} canUndo {} undo {}→{}", snap["sequence"]["video"][0]["clips"], snap["sequence"]["audio"][0]["clips"].as_array().map(|a| a.len()).unwrap_or(0), snap["canUndo"], undo_before, b.session.history.undo.len());
        ok(&mut b, "edit.undo", json!({}));
        let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
        println!("{cmd} undone: video {}", snap["sequence"]["video"][0]["clips"].as_array().map(|a| a.len()).unwrap_or(0));
    }
}

/// The Trim tool: slip and roll – signs and linked partners. Track flags in the snapshot.
#[test]
fn slip_roll_and_track_flags() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("klipp_b.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    for (item, at) in [(1u64, 0.0f64), (2, 2.0)] {
        ok(&mut b, "source.open", json!({"item": item}));
        ok(&mut b, "project.setMarks", json!({"item": item, "in": tps, "out": 3 * tps - tps / 25}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.overwrite", json!({}));
    }
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = snap["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    assert_eq!(v.len(), 2, "{v:?}");
    let (l, r) = (v[0]["id"].as_u64().unwrap(), v[1]["id"].as_u64().unwrap());
    let a_in = |s: &Value, i: usize| s["sequence"]["audio"][0]["clips"][i]["sourceIn"].as_f64().unwrap();
    // slip +0.5 s: the source in increases 0.5 s, position unchanged; the audio follows
    ok(&mut b, "timeline.slip", json!({"clip": l, "delta": tps / 2}));
    let s2: Value = serde_json::from_str(&b.snapshot()).unwrap();
    println!("slip: {}", s2["sequence"]["video"][0]["clips"][0]);
    assert!((s2["sequence"]["video"][0]["clips"][0]["sourceIn"].as_f64().unwrap() - 1.5).abs() < 0.01);
    assert!((s2["sequence"]["video"][0]["clips"][0]["start"].as_f64().unwrap()).abs() < 0.01);
    assert!((a_in(&s2, 0) - 1.5).abs() < 0.01, "the audio slipped along: {}", s2["sequence"]["audio"][0]);
    // roll +0.4 s: the edit point moves right
    ok(&mut b, "timeline.roll", json!({"left": l, "right": r, "delta": tps * 2 / 5}));
    let s3: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c = &s3["sequence"]["video"][0]["clips"];
    println!("roll: {} | {}", c[0], c[1]);
    assert!((c[0]["duration"].as_f64().unwrap() - 2.4).abs() < 0.01);
    assert!((c[1]["start"].as_f64().unwrap() - 2.4).abs() < 0.01);
    assert!((c[1]["sourceIn"].as_f64().unwrap() - 1.4).abs() < 0.01);
    // track flags
    ok(&mut b, "timeline.setTrack", json!({"track": "V1", "enabled": false}));
    ok(&mut b, "timeline.setTrack", json!({"track": "A1", "locked": true}));
    let s4: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s4["sequence"]["video"][0]["enabled"], false);
    assert_eq!(s4["sequence"]["audio"][0]["locked"], true);
    // clip off/on (Shift+E, as in other editing programs): only that clip (and linked audio), undo turns it back on
    assert_eq!(s4["sequence"]["video"][0]["clips"][0]["enabled"], true);
    ok(&mut b, "clip.enable", json!({"clips": [r]}));
    let s5: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let vc = &s5["sequence"]["video"][0]["clips"];
    assert_eq!(vc[0]["enabled"], true);
    assert_eq!(vc[1]["enabled"], false);
    ok(&mut b, "edit.undo", json!({}));
    let s6: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s6["sequence"]["video"][0]["clips"][1]["enabled"], true);
    // locked track: slip the picture (linked to locked audio) – what happens?
    let r5: Value = serde_json::from_str(&b.execute("timeline.slip", &json!({"clip": l, "delta": tps / 5}).to_string())).unwrap();
    println!("slip with locked partner: {r5}");
    ok(&mut b, "edit.undo", json!({}));
}

/// The Media panel: folders, move to folder, rename, delete (including media in use – the clips first).
#[test]
fn bins_move_rename_delete() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("klipp_b.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let r = ok(&mut b, "file.newBin", json!({"name": "B-roll"}));
    let bin = r["bin"].as_u64().unwrap();
    ok(&mut b, "project.moveToBin", json!({"items": [2], "bin": bin}));
    ok(&mut b, "clip.rename", json!({"item": 1, "name": "Intervju"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    println!("bins {} media {}", snap["bins"], snap["media"]);
    assert_eq!(snap["bins"][0]["name"], "B-roll");
    let m: Vec<Value> = snap["media"].as_array().unwrap().clone();
    assert!(m.iter().any(|x| x["id"] == 2 && x["bin"] == bin));
    assert!(m.iter().any(|x| x["id"] == 1 && x["name"] == "Intervju" && x["bin"].is_null()));
    // rename the folder
    ok(&mut b, "klipp.renameBin", json!({"bin": bin, "name": "Miljöer"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["bins"][0]["name"], "Miljöer");
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["bins"][0]["name"], "B-roll", "can be undone");
    // back to the top level
    ok(&mut b, "project.moveToBin", json!({"items": [2], "bin": null}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["media"].as_array().unwrap().iter().any(|x| x["id"] == 2 && x["bin"].is_null()));
    // media in use: the clips go first, then the media – one undo step
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let clips: Vec<u64> = (snap["sequence"]["video"][0]["clips"].as_array().unwrap().iter().chain(snap["sequence"]["audio"][0]["clips"].as_array().unwrap()))
        .filter(|c| c["item"] == 1).map(|c| c["id"].as_u64().unwrap()).collect();
    assert!(!clips.is_empty());
    ok(&mut b, "klipp.beginGroup", json!({}));
    ok(&mut b, "edit.clear", json!({"clips": clips}));
    let r = ok(&mut b, "project.delete", json!({"items": [1]}));
    ok(&mut b, "klipp.endGroup", json!({"label": "Ta bort media"}));
    println!("delete -> {r}");
    assert_eq!(r["items"], 1, "gone, not offline");
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["media"].as_array().unwrap().iter().all(|x| x["id"] != 1));
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["media"].as_array().unwrap().iter().any(|x| x["id"] == 1), "undo brings the media back");
    assert!(!snap["sequence"]["video"][0]["clips"].as_array().unwrap().is_empty(), "… and the clips");
    // delete a folder: its contents go with it
    let r = ok(&mut b, "file.newBin", json!({"name": "Tom"}));
    let bin2 = r["bin"].as_u64().unwrap();
    ok(&mut b, "project.moveToBin", json!({"items": [2], "bin": bin2}));
    let r = ok(&mut b, "project.delete", json!({"items": [bin2]}));
    println!("folder deleted -> {r}");
}

/// Without test media: undo groups (nested), the crash flag and the WAV reader's checks.
#[test]
fn groups_taint_and_wav_checks() {
    let mut b = Bridge::new();
    ok(&mut b, "file.newSequence", json!({"width": 640, "height": 360, "fps": 25.0}));
    let undo0 = b.session.history.undo.len();
    ok(&mut b, "klipp.beginGroup", json!({}));
    ok(&mut b, "file.newBin", json!({"name": "a"}));
    ok(&mut b, "klipp.beginGroup", json!({}));
    ok(&mut b, "file.newBin", json!({"name": "b"}));
    assert_eq!(ok(&mut b, "klipp.endGroup", json!({}))["merged"], 0, "the inner group doesn't merge");
    ok(&mut b, "file.newBin", json!({"name": "c"}));
    let merged = ok(&mut b, "klipp.endGroup", json!({"label": "Mappar"}))["merged"].as_u64().unwrap() as usize;
    assert_eq!(merged, 3, "three folders in the outer group");
    assert_eq!(b.session.history.undo.len(), undo0 + 1);
    assert_eq!(ok(&mut b, "klipp.endGroup", json!({}))["merged"], 0, "a group without a start does nothing");

    // after a caught crash, everything except new/open project is refused
    b.tainted = true;
    let r: Value = serde_json::from_str(&b.execute("file.newBin", r#"{"name":"x"}"#)).unwrap();
    assert_eq!(r["ok"], false);
    let r: Value = serde_json::from_str(&b.execute("file.newProject", "{}")).unwrap();
    if r["ok"] == true {
        assert!(!b.tainted, "a new project resets the crash flag");
    }

    let wav = |chans: u16, rate: u32, fmt_len: u32| {
        let mut v = b"RIFF\0\0\0\0WAVE".to_vec();
        v.extend_from_slice(b"fmt ");
        v.extend_from_slice(&fmt_len.to_le_bytes());
        let mut f = Vec::new();
        f.extend_from_slice(&1u16.to_le_bytes());
        f.extend_from_slice(&chans.to_le_bytes());
        f.extend_from_slice(&rate.to_le_bytes());
        f.extend_from_slice(&(rate * chans as u32 * 2).to_le_bytes());
        f.extend_from_slice(&(chans * 2).to_le_bytes());
        f.extend_from_slice(&16u16.to_le_bytes());
        f.truncate(fmt_len as usize);
        v.extend_from_slice(&f);
        v.extend_from_slice(b"data");
        v.extend_from_slice(&8u32.to_le_bytes());
        v.extend_from_slice(&[0u8; 8]);
        v
    };
    let dir = std::env::temp_dir();
    let check = |name: &str, bytes: Vec<u8>| {
        let p = dir.join(format!("klipp-wav-{}-{name}.wav", std::process::id()));
        std::fs::write(&p, bytes).unwrap();
        let r = audio::measure_wav(&p.to_string_lossy());
        std::fs::remove_file(&p).ok();
        r
    };
    assert!(check("ok", wav(2, 48_000, 16)).is_ok());
    assert!(check("short", wav(2, 48_000, 8)).is_err(), "fmt too short");
    assert!(check("zero", wav(0, 48_000, 16)).is_err(), "0 channels");
    assert!(check("nine", wav(9, 48_000, 16)).is_err(), "too many channels");
    assert!(check("hz", wav(2, 0, 16)).is_err(), "0 Hz");
}

/// Full undo history (200 steps): a group is still merged into one step and the limit applies again afterwards.
#[test]
fn group_merges_when_history_is_full() {
    let mut b = Bridge::new();
    ok(&mut b, "file.newSequence", json!({"width": 640, "height": 360, "fps": 25.0}));
    let limit = b.session.history.limit;
    for i in 0..limit + 5 {
        ok(&mut b, "file.newBin", json!({"name": format!("f{i}")}));
    }
    assert_eq!(b.session.history.undo.len(), limit);
    ok(&mut b, "klipp.beginGroup", json!({}));
    for i in 0..30 {
        ok(&mut b, "file.newBin", json!({"name": format!("g{i}")}));
    }
    let merged = ok(&mut b, "klipp.endGroup", json!({"label": "Grupp"}))["merged"].as_u64().unwrap();
    assert_eq!(merged, 30, "all steps in the group are counted");
    assert_eq!(b.session.history.undo.len(), limit, "the limit applies again");
    assert_eq!(b.session.history.limit, limit);
    assert_eq!(b.session.history.undo.last().unwrap().0, "Grupp");
    // one undo removes all 30 folders at once
    let before = b.session.project.root.children.len();
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(before - b.session.project.root.children.len(), 30);
}

fn step_ids(b: &Bridge) -> (Vec<u64>, u64, u64) {
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let ids = s["undoIds"].as_array().unwrap().iter().map(|v| v.as_u64().unwrap()).collect();
    (ids, s["redoCount"].as_u64().unwrap(), s["editSerial"].as_u64().unwrap())
}

/// Undo step ids (for Klipp's color steps between the engine's): undo/redo keep them, new steps get new and larger ones,
/// the oldest dropping off and merged groups don't disturb the order, and `klipp.clearRedo` clears redo.
#[test]
fn undo_step_ids_follow_the_history() {
    let mut b = Bridge::new();
    ok(&mut b, "file.newSequence", json!({"width": 640, "height": 360, "fps": 25.0}));
    ok(&mut b, "file.newBin", json!({"name": "a"}));
    ok(&mut b, "file.newBin", json!({"name": "b"}));
    let (ids, redo, serial) = step_ids(&b);
    assert_eq!(ids.len(), b.session.history.undo.len());
    assert!(ids.windows(2).all(|w| w[0] < w[1]), "ascending: {ids:?}");
    assert_eq!(redo, 0);
    // undo: the top id moves to redo; no new edit
    ok(&mut b, "edit.undo", json!({}));
    let (ids2, redo2, serial2) = step_ids(&b);
    assert_eq!(ids2[..], ids[..ids.len() - 1]);
    assert_eq!((redo2, serial2), (1, serial));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["redoIds"][0].as_u64().unwrap(), *ids.last().unwrap(), "the redo step has the undone id");
    // redo: the same id back
    ok(&mut b, "edit.redo", json!({}));
    assert_eq!(step_ids(&b), (ids.clone(), 0, serial));
    // undo + new edit: new (larger) id, the counter increments
    ok(&mut b, "edit.undo", json!({}));
    ok(&mut b, "file.newBin", json!({"name": "c"}));
    let (ids3, redo3, serial3) = step_ids(&b);
    assert_eq!(ids3.len(), ids.len());
    assert!(*ids3.last().unwrap() > *ids.last().unwrap());
    assert_eq!(redo3, 0);
    assert!(serial3 > serial);
    // a group becomes one step with one id; the steps before are not disturbed
    ok(&mut b, "klipp.beginGroup", json!({}));
    ok(&mut b, "file.newBin", json!({"name": "d"}));
    ok(&mut b, "file.newBin", json!({"name": "e"}));
    ok(&mut b, "klipp.endGroup", json!({"label": "G"}));
    let (ids4, _, _) = step_ids(&b);
    assert_eq!(ids4.len(), ids3.len() + 1);
    assert_eq!(ids4[..ids3.len()], ids3[..]);
    // a read changes nothing
    ok(&mut b, "playhead.set", json!({"seconds": 0.0}));
    assert_eq!(step_ids(&b).0, ids4);
    // redo is cleared by klipp.clearRedo
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(step_ids(&b).1, 1);
    ok(&mut b, "klipp.clearRedo", json!({}));
    assert_eq!(step_ids(&b).1, 0);
    assert!(!b.session.history.can_redo());
    // full history: the oldest drops off, the rest keep their ids
    let limit = b.session.history.limit;
    for i in 0..limit + 3 {
        ok(&mut b, "file.newBin", json!({"name": format!("f{i}")}));
    }
    let (full, _, _) = step_ids(&b);
    assert_eq!(full.len(), limit);
    ok(&mut b, "file.newBin", json!({"name": "sist"}));
    let (full2, _, _) = step_ids(&b);
    assert_eq!(full2.len(), limit);
    assert_eq!(full2[..limit - 1], full[1..]);
    assert!(full2.windows(2).all(|w| w[0] < w[1]));
}

/// Freeze frame (Insert Frame Hold Segment) and reverse through the bridge: the fields in the snapshot and that the rest moves along.
#[test]
fn frame_hold_segment_and_reverse() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 5 * tps}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c = snap["sequence"]["video"][0]["clips"][0].clone();
    let id = c["id"].as_u64().unwrap();
    let total0 = snap["sequence"]["duration"].as_f64().unwrap();
    // freeze frame 2 s at 1.5 s in the timeline (source 2.5 s)
    ok(&mut b, "clip.insertFrameHoldSegment", json!({"clip": id, "time": 3 * tps / 2, "seconds": 2.0}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v = snap["sequence"]["video"][0]["clips"].as_array().unwrap().clone();
    println!("after freeze frame -> {:?}", v.iter().map(|c| (c["start"].clone(), c["duration"].clone(), c["hold"].clone())).collect::<Vec<_>>());
    assert_eq!(v.len(), 3, "the clip split with the freeze frame in between");
    let hold = &v[1];
    assert!((hold["start"].as_f64().unwrap() - 1.5).abs() < 0.021);
    assert!((hold["duration"].as_f64().unwrap() - 2.0).abs() < 0.021);
    assert!((hold["hold"].as_f64().unwrap() - 2.5).abs() < 0.041, "the source time at the playhead");
    assert!(v[0]["hold"].is_null() && v[2]["hold"].is_null());
    assert!((v[2]["start"].as_f64().unwrap() - 3.5).abs() < 0.021, "the rest moved 2 s");
    assert!((snap["sequence"]["duration"].as_f64().unwrap() - (total0 + 2.0)).abs() < 0.05);
    // reverse on the last piece
    let last = v[2]["id"].as_u64().unwrap();
    ok(&mut b, "clip.speedDuration", json!({"clips": [last], "speed": 100, "reverse": true}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let r = snap["sequence"]["video"][0]["clips"].as_array().unwrap().iter().find(|c| c["id"].as_u64() == Some(last)).cloned().unwrap();
    assert_eq!(r["reverse"], true);
    assert!((r["speed"].as_f64().unwrap() - 1.0).abs() < 1e-9);
    // undo both
    ok(&mut b, "edit.undo", json!({}));
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["sequence"]["video"][0]["clips"].as_array().unwrap().len(), 1);
}

/// The app's transitions (TransitionType in Transitions.kt) must exist in the engine – otherwise a transition disappears on change.
#[test]
fn app_transition_effects_exist() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 7 * tps}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let id = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
    ok(&mut b, "timeline.razor", json!({"time": 3 * tps, "clip": id}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let second = snap["sequence"]["video"][0]["clips"][1]["id"].as_u64().unwrap();
    for effect in ["cross_dissolve", "dip_to_black", "dip_to_white", "wipe", "push", "slide", "cross_zoom", "iris_round"] {
        ok(&mut b, "sequence.applyVideoTransition", json!({"clip": second, "effect": effect, "frames": 25, "edge": "in", "reverse": true}));
        let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
        let tr = snap["sequence"]["video"][0]["transitions"].as_array().unwrap();
        assert_eq!(tr.len(), 1, "{effect}");
        assert_eq!(tr[0]["effect"], effect);
        assert_eq!(tr[0]["reverse"], true, "{effect}: reverse is carried along");
        ok(&mut b, "sequence.removeTransition", json!({"transitions": [tr[0]["id"].clone()]}));
    }
    // an unknown effect is an error (the app then puts the old one back)
    let r: Value = serde_json::from_str(&b.execute("sequence.applyVideoTransition", &json!({"clip": second, "effect": "zoom", "frames": 25, "edge": "in"}).to_string())).unwrap();
    assert_eq!(r["ok"], false);
}

/// Compound clips: the engine's group shows in the snapshot, can be ungrouped and undone.
#[test]
fn clip_groups_in_snapshot() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 7 * tps}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let id = snap["sequence"]["video"][0]["clips"][0]["id"].as_u64().unwrap();
    ok(&mut b, "timeline.razor", json!({"time": 3 * tps, "clip": id}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let v: Vec<u64> = snap["sequence"]["video"][0]["clips"].as_array().unwrap().iter().map(|c| c["id"].as_u64().unwrap()).collect();
    assert!(snap["sequence"]["video"][0]["clips"][0]["group"].is_null());
    ok(&mut b, "klipp.beginGroup", json!({}));
    ok(&mut b, "timeline.select", json!({"clips": v, "linked": true}));
    ok(&mut b, "clip.group", json!({}));
    ok(&mut b, "klipp.endGroup", json!({"label": "Gruppera"}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let groups: Vec<Value> = snap["sequence"]["video"][0]["clips"].as_array().unwrap().iter().map(|c| c["group"].clone()).collect();
    assert!(groups[0].is_u64() && groups[0] == groups[1], "both video clips in the same group: {groups:?}");
    // linked audio was selected too and belongs to the same group
    assert_eq!(snap["sequence"]["audio"][0]["clips"][0]["group"], groups[0]);
    // one undo step
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["sequence"]["video"][0]["clips"].as_array().unwrap().iter().all(|c| c["group"].is_null()));
    ok(&mut b, "edit.redo", json!({}));
    // (linked: true would bring the whole group along)
    ok(&mut b, "timeline.select", json!({"clips": [v[0]], "linked": false}));
    ok(&mut b, "clip.ungroup", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["sequence"]["video"][0]["clips"][0]["group"].is_null());
    assert!(snap["sequence"]["video"][0]["clips"][1]["group"].is_u64(), "only the selected clip leaves the group");
}

/// Auto ducking: the music (A2) is lowered where the dialogue (A1) is heard, as volume keyframes on the music clip – one undo step.
#[test]
fn auto_ducking_lowers_music_under_dialogue() {
    let mut b = Bridge::new();
    // music: the test clip's tone throughout; dialogue: 2 s audio, 2 s silence (tal.m4a)
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("tal.m4a")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let items: Vec<(u64, String)> = snap["media"].as_array().unwrap().iter().map(|m| (m["id"].as_u64().unwrap(), m["name"].as_str().unwrap_or("").to_string())).collect();
    let music = items.iter().find(|(_, n)| n.contains("klipp_a")).unwrap().0;
    let talk = items.iter().find(|(_, n)| n.contains("tal")).unwrap().0;
    ok(&mut b, "timeline.place", json!({"item": talk, "track": "A1", "seconds": 0.0, "insert": false, "video": false}));
    ok(&mut b, "timeline.place", json!({"item": music, "track": "A2", "seconds": 0.0, "insert": false, "video": false}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let m = snap["sequence"]["audio"][1]["clips"][0]["id"].as_u64().unwrap();
    let undo0 = snap["undoIds"].as_array().map(|a| a.len()).unwrap_or(0);
    // as the app does it: the music is typed, ducked against untyped audio (the dialogue), in a group
    ok(&mut b, "klipp.beginGroup", json!({}));
    ok(&mut b, "essentialSound.setType", json!({"clips": [m], "type": "music"}));
    ok(&mut b, "essentialSound.set", json!({"clips": [m], "values": {"ducking.against_untyped": true, "ducking.reduce_db": -12.0, "ducking.fade_s": 0.3}}));
    let r = ok(&mut b, "essentialSound.generateDucking", json!({"clips": [m]}));
    ok(&mut b, "klipp.endGroup", json!({"label": "Ducka"}));
    println!("ducking -> {r}");
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c = &snap["sequence"]["audio"][1]["clips"][0];
    let kf = c["kf"]["level"].as_array().expect("volume keyframes on the music").clone();
    assert!(kf.len() >= 4, "{kf:?}");
    // the level at a point in time (linear between the keyframes)
    let at = |t: f64| -> f64 {
        let pts: Vec<(f64, f64)> = kf.iter().map(|k| (k["t"].as_f64().unwrap(), k["v"][0].as_f64().unwrap())).collect();
        if t <= pts[0].0 { return pts[0].1; }
        for w in pts.windows(2) { if t <= w[1].0 { let f = (t - w[0].0) / (w[1].0 - w[0].0).max(1e-9); return w[0].1 + f * (w[1].1 - w[0].1); } }
        pts.last().unwrap().1
    };
    // under the dialogue (1 s, 5 s) lowered, in the pauses (3 s, 7 s) full level
    assert!(at(1.0) < -10.0, "under the dialogue: {}", at(1.0));
    assert!(at(5.0) < -10.0, "under the dialogue: {}", at(5.0));
    assert!(at(3.0) > -1.0, "in the pause: {}", at(3.0));
    assert!(at(7.0) > -1.0, "in the pause: {}", at(7.0));
    // one undo step removes everything
    let undo1 = snap["undoIds"].as_array().map(|a| a.len()).unwrap_or(0);
    assert_eq!(undo1, undo0 + 1);
    ok(&mut b, "edit.undo", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert!(snap["sequence"]["audio"][1]["clips"][0]["kf"]["level"].is_null());
}

/// Text-based editing as the app does it: a word transcript set on a media item (media ticks), the sequence words
/// listed with timeline ticks, words extracted (all tracks close the gap), pauses and filler words removed.
#[test]
fn transcript_set_inspect_extract() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let item = snap["media"][0]["id"].as_u64().unwrap();
    let m0 = &snap["media"][0];
    ok(&mut b, "file.newSequence", json!({"width": m0["width"], "height": m0["height"], "fps": m0["fps"]}));
    ok(&mut b, "source.open", json!({"item": item}));
    ok(&mut b, "playhead.set", json!({"seconds": 0.0}));
    ok(&mut b, "source.insert", json!({}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND as f64;
    let t = |s: f64| (s * tps).round() as i64;
    // "hej eh då ... sen" with a 2.5 s pause before "sen"
    let words = json!([
        {"text": "Hej", "start": t(0.5), "end": t(0.9)},
        {"text": "eh", "start": t(1.0), "end": t(1.3)},
        {"text": "då,", "start": t(1.4), "end": t(1.8)},
        {"text": "sen", "start": t(4.3), "end": t(4.7)},
        {"text": "slut.", "start": t(4.8), "end": t(5.3)},
    ]);
    ok(&mut b, "transcript.set", json!({"item": item, "transcript": {"language": "sv", "source": "whisper", "speakers": [], "words": words}}));
    let ins = ok(&mut b, "transcript.inspect", json!({}));
    let w = ins["words"].as_array().unwrap();
    assert_eq!(w.len(), 5, "{ins}");
    assert_eq!(w[2]["text"], "då,");
    assert!((w[3]["start"].as_i64().unwrap() as f64 / tps - 4.3).abs() < 0.001);
    let dur = |b: &Bridge| { let s: Value = serde_json::from_str(&b.snapshot()).unwrap(); s["sequence"]["duration"].as_f64().unwrap() };
    let d0 = dur(&b);
    // delete "då," (index 2): the video and its sound get shorter by about the word
    ok(&mut b, "transcript.extract", json!({"from": 2, "to": 2}));
    let d1 = dur(&b);
    assert!(d0 - d1 > 0.3 && d0 - d1 < 0.6, "{d0} → {d1}");
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let vlen: f64 = s["sequence"]["video"][0]["clips"].as_array().unwrap().iter().map(|c| c["duration"].as_f64().unwrap()).sum();
    let alen: f64 = s["sequence"]["audio"][0]["clips"].as_array().unwrap().iter().map(|c| c["duration"].as_f64().unwrap()).sum();
    assert!((vlen - alen).abs() < 0.05, "video and sound stay in sync: {vlen} vs {alen}");
    // filler words ("eh") and the long pause
    let r = ok(&mut b, "transcript.removeFillers", json!({"fillers": ["eh", "öh"]}));
    assert_eq!(r["removed"], 1, "{r}");
    let r = ok(&mut b, "transcript.removePauses", json!({"minSeconds": 0.8, "keepSeconds": 0.15}));
    assert!(r["removed"].as_u64().unwrap() >= 1, "{r}");
    let ins = ok(&mut b, "transcript.inspect", json!({}));
    let texts: Vec<&str> = ins["words"].as_array().unwrap().iter().map(|w| w["text"].as_str().unwrap()).collect();
    assert_eq!(texts, vec!["Hej", "sen", "slut."]);
    // undo brings the words back
    ok(&mut b, "edit.undo", json!({}));
    ok(&mut b, "edit.undo", json!({}));
    ok(&mut b, "edit.undo", json!({}));
    let ins = ok(&mut b, "transcript.inspect", json!({}));
    assert_eq!(ins["words"].as_array().unwrap().len(), 5);
}

/// Keyframes on a reversed clip are shown where they were set (timeline time from the reversed media time), and on a
/// freeze frame the engine keeps them apart, each where the playhead was.
#[test]
fn keyframe_times_on_reverse_and_freeze_frame() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "project.setMarks", json!({"item": 1, "in": tps, "out": 5 * tps}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let clip = |b: &Bridge, i: usize| { let s: Value = serde_json::from_str(&b.snapshot()).unwrap(); s["sequence"]["video"][0]["clips"][i].clone() };
    let id = clip(&b, 0)["id"].as_u64().unwrap();
    // reversed: a keyframe set at 1 s is shown at 1 s (it was shown mirrored, near the end)
    ok(&mut b, "clip.speedDuration", json!({"clips": [id], "speed": 100, "reverse": true}));
    ok(&mut b, "effects.setParam", json!({"clip": id, "effect": "motion", "param": "scale", "value": 50.0, "keyframe": true, "time": tps}));
    let t = clip(&b, 0)["kf"]["scale"][0]["t"].as_f64().unwrap();
    assert!((t - 1.0).abs() < 0.001, "reversed clip keyframe at {t}");
    ok(&mut b, "edit.undo", json!({}));
    ok(&mut b, "edit.undo", json!({}));
    // freeze frame 2 s at 1.5 s: keyframes are set at the moving source time
    ok(&mut b, "clip.insertFrameHoldSegment", json!({"clip": id, "time": 3 * tps / 2, "seconds": 2.0}));
    let hold = clip(&b, 1);
    let hid = hold["id"].as_u64().unwrap();
    for at in [2.0, 3.0] {
        ok(&mut b, "effects.setParam", json!({"clip": hid, "effect": "motion", "param": "scale", "value": 80.0, "keyframe": true, "time": (at * tps as f64) as i64}));
    }
    let kf = clip(&b, 1)["kf"]["scale"].as_array().unwrap().clone();
    assert_eq!(kf.len(), 2, "{kf:?}");
    for (k, at) in kf.iter().zip([2.0, 3.0]) {
        let t = k["t"].as_f64().unwrap();
        assert!((t - at).abs() < 0.001, "freeze frame keyframe at {t}, set at {at}");
    }
}

#[test]
fn keyframe_ease_and_influence() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let clip = |b: &Bridge| { let s: Value = serde_json::from_str(&b.snapshot()).unwrap(); s["sequence"]["video"][0]["clips"][0].clone() };
    let id = clip(&b)["id"].as_u64().unwrap();
    for (at, v) in [(0, 0.0), (2, 100.0)] {
        ok(&mut b, "effects.setParam", json!({"clip": id, "effect": "opacity", "param": "opacity", "value": v, "keyframe": true, "time": at * tps}));
    }
    let ks = clip(&b)["kf"]["opacity"].clone();
    let (m0, m1) = (ks[0]["mt"].as_i64().unwrap(), ks[1]["mt"].as_i64().unwrap());
    // what the app's easy ease sends: bezier + a third on both sides (as one group), then a softer landing
    ok(&mut b, "effects.setInterpolation", json!({"clip": id, "effect": "opacity", "param": "opacity", "mediaTime": m0, "interpolation": "bezier"}));
    ok(&mut b, "effects.setKeyframe", json!({"clip": id, "effect": "opacity", "param": "opacity", "mediaTime": m0, "outInfluence": 0.6}));
    ok(&mut b, "effects.setKeyframe", json!({"clip": id, "effect": "opacity", "param": "opacity", "mediaTime": m1, "inInfluence": 0.9, "value": 80.0}));
    let ks = clip(&b)["kf"]["opacity"].clone();
    assert_eq!(ks[0]["interp"], "Bezier");
    assert!((ks[0]["outInf"].as_f64().unwrap() - 0.6).abs() < 1e-9);
    assert!((ks[1]["inInf"].as_f64().unwrap() - 0.9).abs() < 1e-9);
    assert!((ks[1]["v"][0].as_f64().unwrap() - 80.0).abs() < 1e-9);
    // the engine's curve at a quarter, half and three quarters – the same numbers are asserted in the app (KeyframeEaseTest)
    use filmcraft_engine::project::{Interpolation, Keyframe, Param, ParamValue};
    let mut p = Param::new(ParamValue::Float(0.0));
    let mut a = Keyframe::new(Tick(0), ParamValue::Float(0.0));
    a.interp = Interpolation::Bezier;
    a.out_influence = 0.6;
    let mut z = Keyframe::new(Tick(1000), ParamValue::Float(80.0));
    z.in_influence = 0.9;
    p.keyframes = vec![a, z];
    let got: Vec<f64> = [250, 500, 750].iter().map(|&t| p.f64_at(Tick(t))).collect();
    let want = [EASE_Q1, EASE_HALF, EASE_Q3];
    for (g, w) in got.iter().zip(want) {
        assert!((g - w).abs() < 1e-6, "engine curve {got:?}");
    }
}

const EASE_Q1: f64 = 8.51905335501151;
const EASE_HALF: f64 = 62.66094097352554;
const EASE_Q3: f64 = 77.29654326012408;

#[test]
fn transcript_of_a_media_item() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    let words = json!([{"text": "Hej", "start": tps, "end": 2 * tps}, {"text": "där.", "start": 2 * tps, "end": 3 * tps}]);
    ok(&mut b, "transcript.set", json!({"item": 1, "transcript": {"language": "sv", "source": "whisper", "speakers": [], "words": words}}));
    let r = ok(&mut b, "klipp.transcriptOf", json!({"item": 1}));
    assert_eq!(r["words"].as_array().unwrap().len(), 2);
    assert_eq!(r["words"][1]["text"], "där.");
    assert_eq!(r["words"][0]["start"].as_i64().unwrap(), tps as i64);
    assert_eq!(r["language"], "sv");
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s["media"][0]["words"], 2);
    // no transcript: empty
    ok(&mut b, "transcript.delete", json!({"items": [1]}));
    assert!(ok(&mut b, "klipp.transcriptOf", json!({"item": 1}))["words"].as_array().unwrap().is_empty());
}

/// "Remove pauses" stays within a take: the silence between two words of one clip goes, the pictures between two
/// clips' words stay (the engine's own command counts every stretch without words as a pause).
#[test]
fn pauses_are_removed_within_a_take_only() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4"), media("klipp_b.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let (ia, ib) = (snap["media"][0]["id"].as_u64().unwrap(), snap["media"][1]["id"].as_u64().unwrap());
    let m0 = snap["media"][0].clone();
    ok(&mut b, "file.newSequence", json!({"width": m0["width"], "height": m0["height"], "fps": m0["fps"]}));
    for (item, at) in [(ia, 0.0), (ib, 10.0)] {
        ok(&mut b, "source.open", json!({"item": item}));
        ok(&mut b, "playhead.set", json!({"seconds": at}));
        ok(&mut b, "source.insert", json!({}));
    }
    let tps = filmcraft_engine::time::TICKS_PER_SECOND as i64;
    let word = |t: &str, a: f64, e: f64| json!({"text": t, "start": (a * tps as f64) as i64, "end": (e * tps as f64) as i64});
    // the first clip: a line, four seconds of silence, a line; the second clip speaks five seconds in
    ok(&mut b, "transcript.set", json!({"item": ia, "transcript": {"language": "en", "source": "whisper", "speakers": [], "words": [word("One", 1.0, 2.0), word("two.", 6.0, 7.0)]}}));
    ok(&mut b, "transcript.set", json!({"item": ib, "transcript": {"language": "en", "source": "whisper", "speakers": [], "words": [word("Three.", 5.0, 6.0)]}}));
    let length = |b: &Bridge| -> f64 {
        let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
        s["sequence"]["duration"].as_f64().unwrap()
    };
    let before = length(&b);
    assert!((before - 20.0).abs() < 0.1, "{before}");
    let r = ok(&mut b, "klipp.removePauses", json!({"minSeconds": 0.8, "keepSeconds": 0.15}));
    // one pause: 2.0–6.0 s less 0.15 s kept on each side
    assert_eq!(r["removed"], 1, "{r}");
    assert!((r["seconds"].as_f64().unwrap() - 3.7).abs() < 0.05, "{r}");
    assert!((length(&b) - (before - 3.7)).abs() < 0.05);
    // the eight seconds between "two." and "Three." – the end of one clip, the start of the next – are still there
    let words = ok(&mut b, "transcript.inspect", json!({}))["words"].as_array().unwrap().clone();
    let at = |k: usize| words[k]["start"].as_i64().unwrap() as f64 / tps as f64;
    assert!((at(2) - at(1) - (4.0 + 5.0)).abs() < 0.05, "two. at {}, Three. at {}", at(1), at(2));
    // nothing more to take; one undo step brings the pause back
    assert_eq!(ok(&mut b, "klipp.removePauses", json!({"minSeconds": 0.8, "keepSeconds": 0.15}))["removed"], 0);
    ok(&mut b, "edit.undo", json!({}));
    assert!((length(&b) - before).abs() < 0.05);
    // a take cut in two by a text edit is still one take: its pieces lie end to end
    ok(&mut b, "transcript.set", json!({"item": ia, "transcript": {"language": "en", "source": "whisper", "speakers": [], "words": [word("One", 1.0, 2.0), word("um", 2.1, 2.5), word("two.", 6.0, 7.0)]}}));
    ok(&mut b, "transcript.extract", json!({"from": 1, "to": 1}));
    let r = ok(&mut b, "klipp.removePauses", json!({"minSeconds": 0.8, "keepSeconds": 0.15}));
    assert_eq!(r["removed"], 1, "{r}");
}

/// Color labels: set on clips (one undo step), shown in the snapshot, kept by a split; null = the media item's label.
#[test]
fn clip_labels() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let m0 = snap["media"][0].clone();
    let item = m0["id"].as_u64().unwrap();
    ok(&mut b, "file.newSequence", json!({"width": m0["width"], "height": m0["height"], "fps": m0["fps"]}));
    ok(&mut b, "source.open", json!({"item": item}));
    ok(&mut b, "playhead.set", json!({"seconds": 0.0}));
    ok(&mut b, "source.insert", json!({}));
    let clips = |b: &Bridge| -> Vec<Value> {
        let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
        s["sequence"]["video"][0]["clips"].as_array().unwrap().clone()
    };
    let c = clips(&b)[0].clone();
    let own = c["label"].as_str().unwrap().to_string();
    let id = c["id"].as_u64().unwrap();
    ok(&mut b, "klipp.setLabel", json!({"clips": [id], "label": "Yellow"}));
    assert_eq!(clips(&b)[0]["label"], "Yellow");
    // a split keeps the label on both halves
    let tps = filmcraft_engine::time::TICKS_PER_SECOND;
    ok(&mut b, "timeline.razor", json!({"time": 2 * tps, "clip": id}));
    let after = clips(&b);
    assert_eq!(after.len(), 2, "{after:?}");
    assert!(after.iter().all(|c| c["label"] == "Yellow"), "{after:?}");
    ok(&mut b, "edit.undo", json!({}));
    // no label: back to the media item's own
    ok(&mut b, "klipp.setLabel", json!({"clips": [id], "label": null}));
    assert_eq!(clips(&b)[0]["label"], own.as_str());
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(clips(&b)[0]["label"], "Yellow");
    let r: Value = serde_json::from_str(&b.execute("klipp.setLabel", &json!({"clips": [id], "label": "Nope"}).to_string())).unwrap();
    assert_eq!(r["ok"], false);
}

/// White-ish noise from a fixed seed (xorshift), interleaved stereo.
fn hiss(frames: usize, amp: f32, seed: u32) -> Vec<f32> {
    let mut x = seed.max(1);
    (0..frames * 2)
        .map(|_| {
            x ^= x << 13;
            x ^= x >> 17;
            x ^= x << 5;
            (x as f32 / u32::MAX as f32 - 0.5) * 2.0 * amp
        })
        .collect()
}

fn rms_db(s: &[f32]) -> f32 {
    20.0 * ((s.iter().map(|v| v * v).sum::<f32>() / s.len().max(1) as f32).sqrt() + 1e-12).log10()
}

#[test]
fn noise_reduction_acts_from_the_first_block() {
    // playback starts the chain cold at every piece and seek; the noise must go down at once, not after 1.7 s
    let json = json!([{"i": 0, "id": "denoise", "on": true, "p": {"amount": 40.0}}]);
    let mut chain = audio::FxChain::from_json(&json).unwrap();
    let rate = 48_000;
    let lat = chain.latency_at(rate);
    for round in 0..2 {
        let mut s = hiss(rate as usize, 0.05, 7 + round);
        let before = rms_db(&s);
        for blk in s.chunks_mut(1024 * 2) {
            chain.process(blk, 2, rate);
        }
        // the first half second after the latency that playback skips
        let after = rms_db(&s[lat * 2..(lat + rate as usize / 2) * 2]);
        assert!(after < before - 10.0, "round {round}: {before:.1} dB → {after:.1} dB");
        chain.reset();
    }
    // a tone that comes in over the noise (a voice after a pause) stays
    let mut chain = audio::FxChain::from_json(&json).unwrap();
    let mut s = hiss(rate as usize, 0.05, 3);
    let half = rate as usize / 2;
    for i in half..rate as usize {
        let v = (i as f32 * 2.0 * std::f32::consts::PI * 440.0 / 48_000.0).sin() * 0.3;
        s[i * 2] += v;
        s[i * 2 + 1] += v;
    }
    let before = rms_db(&s[half * 2..]);
    for blk in s.chunks_mut(1024 * 2) {
        chain.process(blk, 2, rate);
    }
    let after = rms_db(&s[(half + lat) * 2..]);
    assert!((after - before).abs() < 1.0, "tone {before:.1} dB → {after:.1} dB");
}

fn offline_run(chain: Value, x: &[f32]) -> Vec<f32> {
    offline_run_at(chain, x, 48_000)
}

/// At another rate than the model's (44.1 kHz) the rendered noise reduction uses Klipp's own cleaning.
fn offline_run_at(chain: Value, x: &[f32], rate: u32) -> Vec<f32> {
    let mut fx = offline::Offline::new(&chain, rate, 2).unwrap();
    // (as render_raw: the range's peak first)
    fx.headroom(x.iter().fold(0f32, |m, v| m.max(v.abs())));
    for b in x.chunks(5000 * 2) {
        fx.learn(b);
    }
    let mut out = Vec::new();
    for b in x.chunks(3000 * 2) {
        out.extend(fx.process(b));
    }
    out.extend(fx.finish());
    out
}

#[test]
fn rendered_effects_keep_length_and_time() {
    let x = hiss(48_000 * 3, 0.05, 11);
    // nothing to take away: the same sound, at the same time, same length
    let y = offline_run(json!([{"i": 0, "id": "denoise", "on": true, "p": {"amount": 0.0}}]), &x);
    assert_eq!(y.len(), x.len());
    assert!(x.iter().zip(&y).skip(4096).all(|(a, b)| (a - b).abs() < 1e-5), "aligned identity");
    // an engine effect in front keeps the alignment too (its latency is taken out)
    let y = offline_run(json!([{"i": 0, "id": "parametric_eq", "on": true, "p": {}}, {"i": 1, "id": "speech_enhance", "on": true, "p": {"mix": 0.0}}]), &x);
    assert_eq!(y.len(), x.len());
    assert!(x.iter().zip(&y).skip(4096).take(48_000).all(|(a, b)| (a - b).abs() < 1e-3), "mix 0 = dry, aligned");
}

#[test]
fn own_rendered_noise_reduction_is_strong_from_the_start() {
    // Klipp's own cleaning (the network's fallback; asked for with "own"): noise, then a tone over it from 1 s – the
    // noise goes down at once, the tone stays
    let r = 48_000usize;
    let mut x = hiss(r * 3, 0.05, 5);
    for i in r..r * 3 {
        let v = (i as f32 * 2.0 * std::f32::consts::PI * 440.0 / 48_000.0).sin() * 0.3;
        x[i * 2] += v;
        x[i * 2 + 1] += v;
    }
    let y = offline_run_at(json!([{"i": 0, "id": "denoise", "on": true, "p": {"amount": 40.0, "own": 1.0}}]), &x, 44_100);
    let (n0, n1) = (rms_db(&x[..r * 2 / 2]), rms_db(&y[..r * 2 / 2]));
    assert!(n1 < n0 - 14.0, "noise {n0:.1} → {n1:.1} dB in the first half second");
    let (t0, t1) = (rms_db(&x[r * 2 + r..]), rms_db(&y[r * 2 + r..]));
    assert!((t0 - t1).abs() < 1.0, "tone {t0:.1} → {t1:.1} dB");
    // stronger with more
    let z = offline_run_at(json!([{"i": 0, "id": "denoise", "on": true, "p": {"amount": 100.0, "own": 1.0}}]), &x, 44_100);
    assert!(rms_db(&z[..r]) < n1 - 5.0);
}

#[test]
fn rendered_file_is_a_wav_of_the_same_length() {
    let dir = std::env::temp_dir().join(format!("klipp_afx_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let raw = dir.join("in.raw");
    let x = hiss(48_000, 0.1, 9);
    std::fs::write(&raw, x.iter().flat_map(|v| v.to_le_bytes()).collect::<Vec<u8>>()).unwrap();
    let out = dir.join("out.wav");
    let chain = json!([{"i": 0, "id": "speech_enhance", "on": true, "p": {}}]);
    offline::render_raw(&chain, raw.to_str().unwrap(), 48_000, 2, out.to_str().unwrap(), 7).unwrap();
    let w = std::fs::read(&out).unwrap();
    assert_eq!(&w[0..4], b"RIFF");
    // a float WAV: 32-bit samples, format 3
    assert_eq!(u16::from_le_bytes([w[20], w[21]]), 3);
    assert_eq!(w.len() - 44, x.len() * 4);
    assert_eq!(offline::progress_of(7), 1.0);
    std::fs::remove_dir_all(&dir).ok();
}

/// Reads a float WAV `render_raw` wrote (44-byte header, f32 samples).
fn read_float_wav(p: &std::path::Path) -> Vec<f32> {
    let w = std::fs::read(p).unwrap();
    assert_eq!(u16::from_le_bytes([w[20], w[21]]), 3, "a float WAV");
    w[44..].chunks_exact(4).map(|b| f32::from_le_bytes([b[0], b[1], b[2], b[3]])).collect()
}

/// The alpha.15 review's F14: the rendered effects keep the sound's headroom – a 5.1 fold's correlated channels go past
/// full scale (a row of 1 + 0.71 + 0.71), and the raw input, the effects and the file kept 16 bits: clipped before any
/// later volume could lower it. Read as float, written as float: a later −8 dB gives the waveform back undistorted.
#[test]
fn rendered_effects_keep_values_past_full_scale() {
    let dir = std::env::temp_dir().join(format!("klipp_afx_hr_{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let raw = dir.join("in.raw");
    // a 440 Hz tone at 2.2 (past full scale), both channels
    let x: Vec<f32> = (0..48_000 * 2).map(|i| 2.2 * ((i / 2) as f32 * 440.0 * std::f32::consts::TAU / 48_000.0).sin()).collect();
    std::fs::write(&raw, x.iter().flat_map(|v| v.to_le_bytes()).collect::<Vec<u8>>()).unwrap();
    let out = dir.join("out.wav");
    // an effect that leaves the level as it is (a flat EQ)
    let chain = json!([{"i": 0, "id": "parametric_eq", "on": true, "p": {}}]);
    offline::render_raw(&chain, raw.to_str().unwrap(), 48_000, 2, out.to_str().unwrap(), 8).unwrap();
    let y = read_float_wav(&out);
    assert_eq!(y.len(), x.len());
    let peak = y[4800..].iter().fold(0f32, |m, v| m.max(v.abs()));
    assert!(peak > 2.0, "the peak past full scale is kept: {peak}");
    // turned down by 8 dB afterwards: no flat tops – the tone's own shape (its peak and rms ratio ≈ √2)
    let low: Vec<f32> = y[4800..].iter().map(|v| v * 0.398).collect();
    let crest = low.iter().fold(0f32, |m, v| m.max(v.abs())) / 10f32.powf(rms_db(&low) / 20.0);
    assert!((crest - std::f32::consts::SQRT_2).abs() < 0.05, "a sine's crest factor, not a clipped one: {crest}");
    std::fs::remove_dir_all(&dir).ok();
}

/// F14: the noise reduction's model gets its input within full scale – a range whose peak is past it is scaled down by
/// its peak going in and up by it coming out, exactly (the model is never fed sound it wasn't made for, and nothing is
/// clipped).
#[test]
fn noise_reduction_takes_loud_input_scaled_and_gives_it_back() {
    let chain = json!([{"i": 0, "id": "denoise", "on": true, "p": {"amount": 40.0}}]);
    // hiss and a tone, peak 1.8
    let x: Vec<f32> = hiss(48_000, 0.3, 11).iter().enumerate()
        .map(|(i, h)| h + 1.5 * ((i / 2) as f32 * 300.0 * std::f32::consts::TAU / 48_000.0).sin()).collect();
    let peak = x.iter().fold(0f32, |m, v| m.max(v.abs()));
    assert!(peak > 1.5);
    let loud = offline_run(chain.clone(), &x);
    let within: Vec<f32> = x.iter().map(|v| v * (1.0 / peak)).collect();
    let scaled = offline_run(chain, &within);
    let worst = loud.iter().zip(&scaled).map(|(a, b)| (a - b * peak).abs()).fold(0f32, f32::max);
    assert!(worst < 1e-4, "loud = peak × (loud / peak): off by {worst}");
}

/// Scale-invariant SDR (dB) of the first channel of `est` against `clean`.
fn si_sdr(est: &[f32], clean: &[f32]) -> f64 {
    let (e, s): (Vec<f64>, Vec<f64>) = est.iter().step_by(2).zip(clean.iter().step_by(2)).map(|(a, b)| (*a as f64, *b as f64)).unzip();
    let a = e.iter().zip(&s).map(|(x, y)| x * y).sum::<f64>() / s.iter().map(|y| y * y).sum::<f64>();
    let num: f64 = s.iter().map(|y| (a * y).powi(2)).sum();
    let den: f64 = e.iter().zip(&s).map(|(x, y)| (x - a * y).powi(2)).sum();
    10.0 * (num / den).log10()
}

/// Real speech under real noise (DeepFilterNet's own sample clips, in KLIPP_TEST_MEDIA as df_clean.wav and df_noise.wav,
/// 48 kHz): the rendered noise reduction (the model) brings the speech out – noise at 5 dB under the speech becomes
/// 14 dB under it (upstream's own tool gives the same).
#[test]
fn rendered_noise_reduction_brings_real_speech_out() {
    let dir = std::env::var("KLIPP_TEST_MEDIA").expect("set KLIPP_TEST_MEDIA to the folder with the test clips");
    let read = |n: &str| -> Vec<f32> {
        let b = std::fs::read(format!("{dir}/{n}")).unwrap_or_else(|_| panic!("{n} missing in KLIPP_TEST_MEDIA"));
        // 16-bit PCM WAV, any channels → stereo (first channel twice)
        let ch = u16::from_le_bytes([b[22], b[23]]) as usize;
        let start = b.windows(4).position(|w| w == b"data").unwrap() + 8;
        b[start..].chunks_exact(2 * ch).flat_map(|f| { let v = i16::from_le_bytes([f[0], f[1]]) as f32 / 32768.0; [v, v] }).collect()
    };
    let clean = read("df_clean.wav");
    let noise = read("df_noise.wav");
    let n = clean.len().min(noise.len());
    let (cs, ns) = (rms_db(&clean[..n]), rms_db(&noise[..n]));
    let g = 10f32.powf((cs - ns - 5.0) / 20.0);
    let noisy: Vec<f32> = (0..n).map(|i| clean[i] + g * noise[i]).collect();
    let before = si_sdr(&noisy, &clean[..n]);
    let y = offline_run(json!([{"i": 0, "id": "denoise", "on": true, "p": {"amount": 40.0}}]), &noisy);
    let after = si_sdr(&y, &clean[..n]);
    assert!(after > before + 7.0, "SI-SDR {before:.1} → {after:.1} dB");
}

/// Sound at 44.1 kHz gets the network too (resampled to its 48 kHz and back): real speech under noise comes out about
/// as clean as at 48 kHz, clearly better than Klipp's own cleaning, and in time (no shift against the input).
#[test]
fn rendered_noise_reduction_at_44k_uses_the_network() {
    let dir = std::env::var("KLIPP_TEST_MEDIA").expect("set KLIPP_TEST_MEDIA to the folder with the test clips");
    let read = |n: &str| -> Vec<f32> {
        let b = std::fs::read(format!("{dir}/{n}")).unwrap_or_else(|_| panic!("{n} missing in KLIPP_TEST_MEDIA"));
        let ch = u16::from_le_bytes([b[22], b[23]]) as usize;
        let start = b.windows(4).position(|w| w == b"data").unwrap() + 8;
        b[start..].chunks_exact(2 * ch).map(|f| i16::from_le_bytes([f[0], f[1]]) as f32 / 32768.0).collect()
    };
    // 48 kHz → 44.1 kHz with plain linear interpolation of a 2× oversampled… simply: every 48k sample at its 44.1k time
    // (a test signal only needs to be the same for the reference and the input)
    let to44 = |x: &[f32]| -> Vec<f32> {
        let n = x.len() * 147 / 160;
        (0..n).map(|i| { let t = i as f64 * 160.0 / 147.0; let k = t as usize; let f = (t - k as f64) as f32; x[k] * (1.0 - f) + x.get(k + 1).copied().unwrap_or(0.0) * f }).collect()
    };
    let clean = to44(&read("df_clean.wav"));
    let noise = to44(&read("df_noise.wav"));
    let n = clean.len().min(noise.len());
    let st = |v: &[f32]| v.iter().flat_map(|x| [*x, *x]).collect::<Vec<f32>>();
    let (clean, noise) = (st(&clean[..n]), st(&noise[..n]));
    let (cs, ns) = (rms_db(&clean), rms_db(&noise));
    let g = 10f32.powf((cs - ns - 5.0) / 20.0);
    let noisy: Vec<f32> = (0..clean.len()).map(|i| clean[i] + g * noise[i]).collect();
    let before = si_sdr(&noisy, &clean);
    let y = offline_run_at(json!([{"i": 0, "id": "denoise", "on": true, "p": {"amount": 40.0}}]), &noisy, 44_100);
    assert_eq!(y.len(), noisy.len());
    let after = si_sdr(&y, &clean);
    // the same lag search as a listener would notice: the best match is at zero shift
    let lag = (-40i64..=40).max_by(|&a, &b| {
        let c = |d: i64| (2000..clean.len() / 2 - 2000).map(|i| clean[i * 2] as f64 * y[((i as i64 + d) * 2) as usize] as f64).sum::<f64>();
        c(a).total_cmp(&c(b))
    }).unwrap();
    println!("44.1 kHz: SI-SDR {before:.1} → {after:.1} dB, lag {lag}");
    assert_eq!(lag, 0, "the cleaned sound is shifted by {lag} samples");
    assert!(after > before + 7.0, "SI-SDR {before:.1} → {after:.1} dB");
}

/// A file with three audio streams (three.mov in KLIPP_TEST_MEDIA) lands as V1 + A1–A3, all linked. With linked selection
/// off, ripple-deleting the sounds of streams 2 and 3 is refused (the picture on sync-locked V1 is "in the way") and
/// changes nothing; a plain delete removes just them. The app falls back to the plain delete (ProjectController.delete).
#[test]
fn deleting_second_stream_sounds_needs_plain_delete() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("three.mov")]}));
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    ok(&mut b, "sequence.linkedSelection", json!({"on": false}));
    let count = |b: &Bridge| -> Vec<usize> {
        let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
        let q = &snap["sequence"];
        [&q["video"][0]].into_iter().chain(q["audio"].as_array().unwrap().iter())
            .map(|t| t["clips"].as_array().map(|c| c.len()).unwrap_or(0)).collect()
    };
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let audio = snap["sequence"]["audio"].as_array().unwrap();
    assert_eq!(count(&b), vec![1, 1, 1, 1]);
    assert_eq!(audio[2]["clips"][0]["audioStream"], 2);
    let ids: Vec<u64> = audio[1..].iter().map(|t| t["clips"][0]["id"].as_u64().unwrap()).collect();
    let r: Value = serde_json::from_str(&b.execute("edit.rippleDelete", &json!({"clips": ids}).to_string())).unwrap();
    assert_eq!(r["ok"], false, "{r}");
    assert!(r["error"].as_str().unwrap().contains("sync"), "{r}");
    assert_eq!(count(&b), vec![1, 1, 1, 1], "a refused ripple changes nothing");
    ok(&mut b, "edit.clear", json!({"clips": ids}));
    assert_eq!(count(&b), vec![1, 1, 0, 0], "the plain delete takes just the two sounds");
}

/// [path]'s copy with its [n]th sound track's sample entry (counted from 0, in file order) renamed to [fourcc]: an
/// iPhone 16's spatial audio track is an 'apac' entry beside the stereo AAC one (#20) – no reader here knows it.
fn with_audio_entry_renamed(path: &str, n: usize, fourcc: &[u8; 4]) -> std::path::PathBuf {
    let mut bytes = std::fs::read(path).unwrap();
    // a sound track's 'stsd': version and flags, entry count, then its first entry – size(4) and fourcc ('mp4a')
    let at: Vec<usize> = bytes.windows(4).enumerate().filter(|(i, w)| *w == b"stsd" && bytes.get(i + 16..i + 20) == Some(b"mp4a")).map(|(i, _)| i + 16).collect();
    let i = *at.get(n).expect("the file has that many AAC sound tracks");
    bytes[i..i + 4].copy_from_slice(fourcc);
    let out = std::env::temp_dir().join(format!("klipp-{}-{}.mov", String::from_utf8_lossy(fourcc), std::process::id()));
    std::fs::write(&out, bytes).unwrap();
    out
}

#[test]
fn a_second_sound_stream_no_reader_knows_gets_no_clip() {
    let f = with_audio_entry_renamed(&media("three.mov"), 1, b"apac");
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [f.to_string_lossy()]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(snap["media"][0]["audioCodec"], "AAC", "{}", snap["media"]);
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    ok(&mut b, "source.open", json!({"item": 1}));
    ok(&mut b, "source.insert", json!({}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let audio = snap["sequence"]["audio"].as_array().unwrap();
    let placed: Vec<(usize, u64)> = audio.iter().enumerate()
        .flat_map(|(t, tr)| tr["clips"].as_array().cloned().unwrap_or_default().into_iter().map(move |c| (t, c["audioStream"].as_u64().unwrap_or(0))))
        .collect();
    // streams 0 and 2 (both AAC) on the first two tracks; stream 1 (apac) nowhere, and no empty track for it
    assert_eq!(placed, vec![(0, 0), (1, 2)], "{}", snap["sequence"]["audio"]);
    // a new sequence from the clip makes tracks for the two sounds only
    ok(&mut b, "file.newSequenceFromClip", json!({"items": [1]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let audio = snap["sequence"]["audio"].as_array().unwrap();
    assert_eq!(audio.iter().filter(|t| !t["clips"].as_array().unwrap().is_empty()).count(), 2, "{}", snap["sequence"]["audio"]);
    let _ = std::fs::remove_file(f);
}

// ---------------------------------------------------------------- F68: continuous chains (engine/mix's native adapter)

/// Klipp's catalog effects with audible settings (AudioFxCatalog.kt), each alone, and all of them in one chain.
fn f68_chains() -> Vec<(&'static str, serde_json::Value)> {
    let one = |id: &str, p: serde_json::Value| json!([{"i": 0, "id": id, "on": true, "p": p}]);
    let effects = vec![
        ("denoise", json!({"amount": 60.0})),
        ("speech_enhance", json!({"mix": 100.0})),
        ("parametric_eq", json!({"master_gain": 3.0})),
        ("dynamics_rack", json!({"comp_threshold": -30.0, "comp_ratio": 4.0, "lim_on": 1.0, "lim_threshold": -3.0})),
        ("hard_limiter", json!({"max": -3.0, "boost": 6.0})),
        ("pitch_shifter", json!({"semitones": 3.0})),
        ("delay", json!({"delay": 0.25, "feedback": 50.0, "mix": 50.0})),
        ("chorus_flanger", json!({"speed": 1.5, "intensity": 60.0, "mix": 50.0})),
    ];
    let mut out: Vec<(&'static str, serde_json::Value)> = effects.iter().map(|(id, p)| (*id, one(id, p.clone()))).collect();
    let all: Vec<serde_json::Value> = effects.iter().enumerate().map(|(i, (id, p))| json!({"i": i, "id": id, "on": true, "p": p})).collect();
    out.push(("all", serde_json::Value::Array(all)));
    out
}

/// Stereo test audio: noise, a tone that comes and goes, clicks – deterministic.
fn f68_signal(frames: usize, rate: u32) -> Vec<f32> {
    let mut x = 0x2545F491u32;
    let mut s = vec![0f32; frames * 2];
    for f in 0..frames {
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        let n = (x as f32 / u32::MAX as f32 - 0.5) * 0.08;
        let t = f as f32 / rate as f32;
        let tone = if (t * 2.0) as u32 % 2 == 0 { (t * 2.0 * std::f32::consts::PI * 330.0).sin() * 0.4 } else { 0.0 };
        let click = if f % (rate as usize / 3) == 100 { 0.9 } else { 0.0 };
        s[f * 2] = n + tone + click;
        s[f * 2 + 1] = n * 0.7 + tone * 0.5 - click;
    }
    s
}

/// A chain as the adapter runs it: made, configured for the rate, reset once (so its values don't glide in from the DSP's
/// defaults), then fed in calls of `blocks(k)` frames.
fn f68_run(json: &serde_json::Value, continuous: bool, sig: &[f32], rate: u32, blocks: &dyn Fn(usize) -> usize) -> Vec<f32> {
    let mut c = audio::FxChain::from_json(json).unwrap();
    if continuous {
        c = c.continuous();
    }
    c.latency_at(rate);
    c.reset();
    let mut out = sig.to_vec();
    let (mut at, mut k) = (0usize, 0usize);
    let frames = sig.len() / 2;
    while at < frames {
        let n = blocks(k).clamp(1, frames - at);
        c.process(&mut out[at * 2..(at + n) * 2], 2, rate);
        at += n;
        k += 1;
    }
    out
}

/// The adapter's chains give the same audio however it is cut into calls – 1, 127, 1024 frames or a changing number –
/// at 44.1 and 48 kHz, for every catalog effect and all of them together (the learning one included).
#[test]
fn f68_a_continuous_chain_doesnt_depend_on_block_sizes() {
    for rate in [44_100u32, 48_000] {
        let sig = f68_signal(rate as usize * 3 / 2, rate);
        for (name, json) in f68_chains() {
            let whole = f68_run(&json, true, &sig, rate, &|_| usize::MAX);
            let splits: [(&str, &dyn Fn(usize) -> usize); 4] = [
                ("1", &|_| 1),
                ("127", &|_| 127),
                ("1024", &|_| 1024),
                ("varying", &|k| [5, 1, 333, 64, 1000, 17, 4096][k % 7]),
            ];
            for (split, b) in splits {
                if split == "1" && name == "all" && rate == 44_100 {
                    continue; // (the slowest case once is enough)
                }
                let got = f68_run(&json, true, &sig, rate, b);
                let diff = whole.iter().zip(&got).map(|(a, b)| (a - b).abs()).fold(0f32, f32::max);
                assert!(diff == 0.0, "{name} @ {rate}: blocks of {split} differ by {diff}");
            }
        }
    }
}

/// Why the continuous chain exists: the old chain's denoise warms up on its first call's block, so its output depends
/// on the block size (harmless there: every piece starts it afresh; wrong for one chain over a clip).
#[test]
fn f68_the_old_chains_warm_up_depends_on_the_first_block() {
    let rate = 48_000;
    let sig = f68_signal(rate as usize, rate);
    let json = &f68_chains()[0].1;
    let a = f68_run(json, false, &sig, rate, &|_| 1024);
    let b = f68_run(json, false, &sig, rate, &|_| 4096);
    let diff = a.iter().zip(&b).map(|(x, y)| (x - y).abs()).fold(0f32, f32::max);
    assert!(diff > 1e-4, "the old warm-up didn't depend on the block: {diff}");
}

/// Latencies the adapter reports, per effect, at 44.1 and 48 kHz – and an impulse comes out exactly that late.
#[test]
fn f68_latencies_are_where_the_audio_comes_out() {
    let expect = |id: &str, rate: u32| -> usize {
        match id {
            "denoise" => 2048 + audio::LEARN_FRAMES,
            "pitch_shifter" => 2048,
            "hard_limiter" => if rate == 48_000 { 248 } else { 229 },
            _ => 0,
        }
    };
    for rate in [44_100u32, 48_000] {
        for (name, json) in f68_chains() {
            let mut c = audio::FxChain::from_json(&json).unwrap().continuous();
            let lat = c.latency_at(rate);
            if name == "all" {
                let sum: usize = f68_chains().iter().filter(|(n, _)| *n != "all").map(|(n, _)| expect(n, rate)).sum();
                assert_eq!(lat, sum, "all @ {rate}");
            } else {
                assert_eq!(lat, expect(name, rate), "{name} @ {rate}");
            }
        }
        // an impulse through effects that pass it: it comes out `latency` frames later
        for (id, p) in [("hard_limiter", json!({"max": 0.0, "boost": 0.0})), ("pitch_shifter", json!({"semitones": 0.0})), ("parametric_eq", json!({"master_gain": 0.0}))] {
            let json = json!([{"i": 0, "id": id, "on": true, "p": p}]);
            let mut c = audio::FxChain::from_json(&json).unwrap().continuous();
            let lat = c.latency_at(rate);
            let frames = 3 * 4096;
            let mut s = vec![0f32; frames * 2];
            s[1000 * 2] = 0.5;
            s[1000 * 2 + 1] = 0.5;
            for blk in s.chunks_mut(2 * 300) {
                c.process(blk, 2, rate);
            }
            let peak = (0..frames).max_by(|&a, &b| s[a * 2].abs().partial_cmp(&s[b * 2].abs()).unwrap()).unwrap();
            assert_eq!(peak, 1000 + lat, "{id} @ {rate}: peak at {peak}, latency {lat}");
        }
    }
}

/// A chain from the start gives the same audio every time (a seek's new session processes from the start), and one that
/// was used and reset the same as one reset before its first audio.
#[test]
fn f68_a_chain_from_the_start_is_the_same_every_time() {
    let rate = 48_000;
    let sig = f68_signal(rate as usize, rate);
    for (name, json) in f68_chains() {
        let a = f68_run(&json, true, &sig, rate, &|_| 512);
        let b = f68_run(&json, true, &sig, rate, &|_| 512);
        assert!(a == b, "{name}: not the same twice");
        let mut c = audio::FxChain::from_json(&json).unwrap().continuous();
        c.latency_at(rate);
        c.reset();
        let mut x = sig.clone();
        c.process(&mut x, 2, rate);
        c.reset();
        let mut y = sig.clone();
        c.process(&mut y, 2, rate);
        assert!(y == f68_run(&json, true, &sig, rate, &|_| usize::MAX), "{name}: a reset chain isn't a new one");
    }
}

/// Why the adapter resets a chain before its first audio: a chain that isn't reset glides from the DSP's defaults to its
/// configured values over its first 20–100 ms (the old path's processor was reset by Media3's flush before it played).
#[test]
fn f68_a_chain_not_reset_glides_in_from_the_defaults() {
    let rate = 48_000;
    let sig = f68_signal(rate as usize / 2, rate);
    let json = &f68_chains().into_iter().find(|(n, _)| *n == "parametric_eq").unwrap().1;
    let mut fresh = audio::FxChain::from_json(json).unwrap().continuous();
    let mut a = sig.clone();
    fresh.process(&mut a, 2, rate);
    let b = f68_run(json, true, &sig, rate, &|_| usize::MAX);
    let early = a[..2 * 2400].iter().zip(&b[..2 * 2400]).map(|(x, y)| (x - y).abs()).fold(0f32, f32::max);
    let late = a[2 * 12000..].iter().zip(&b[2 * 12000..]).map(|(x, y)| (x - y).abs()).fold(0f32, f32::max);
    assert!(early > 1e-3, "no glide at the start: {early}");
    assert!(late < 1e-4, "still apart after 250 ms: {late}");
}

/// Mono through a chain is the chain's stereo L=R output, averaged (as before; the continuous core feeds the timeline's
/// stereo instead – a deliberate change, see the design).
#[test]
fn f68_mono_is_left_equals_right_averaged() {
    let rate = 48_000;
    let st = f68_signal(rate as usize / 2, rate);
    let mono: Vec<f32> = st.chunks(2).map(|f| f[0]).collect();
    let both: Vec<f32> = mono.iter().flat_map(|&v| [v, v]).collect();
    for (name, json) in f68_chains() {
        let mut m = mono.clone();
        let mut c = audio::FxChain::from_json(&json).unwrap().continuous();
        c.latency_at(rate);
        c.reset();
        c.process(&mut m, 1, rate);
        let s = f68_run(&json, true, &both, rate, &|_| usize::MAX);
        for (i, v) in m.iter().enumerate() {
            let avg = (s[i * 2] + s[i * 2 + 1]) * 0.5;
            assert!((v - avg).abs() <= 1e-6, "{name}: frame {i} {v} vs {avg}");
        }
    }
}

/// The adapter's parameter getter: the snapshot's value, then a live one, and none for what doesn't exist.
#[test]
fn f68_a_parameter_can_be_read_back() {
    let json = json!([{"i": 3, "id": "delay", "on": true, "p": {"delay": 0.25, "feedback": 50.0, "mix": 50.0}}]);
    let mut c = audio::FxChain::from_json(&json).unwrap().continuous();
    assert_eq!(c.get_param(3, "feedback"), Some(50.0));
    c.latency_at(48_000);
    assert!(c.set_param(3, "feedback", 20.0));
    assert_eq!(c.get_param(3, "feedback"), Some(20.0));
    assert!(c.set_param(3, "feedback", 50.0));
    assert_eq!(c.get_param(3, "feedback"), Some(50.0));
    assert_eq!(c.get_param(3, "nothing"), None);
    assert_eq!(c.get_param(4, "feedback"), None);
}

/// A continuous chain is made strictly: every effect asked for is in it, or there is none – an unknown or unsupported
/// effect, a slot twice, an unknown or non-numeric parameter, an effect that is off are errors (the old chains skip them).
#[test]
fn f68_a_continuous_chain_has_every_effect_or_none() {
    for (name, json) in f68_chains() {
        let mut c = audio::FxChain::from_json_strict(&json).unwrap_or_else(|e| panic!("{name}: {e}"));
        for rate in [44_100, 48_000] {
            assert_eq!(c.missing_at(rate), 0, "{name} @ {rate}");
        }
    }
    let bad = [
        ("unknown effect", json!([{"i": 0, "id": "no_such_effect", "on": true, "p": {}}])),
        ("unsupported", json!([{"i": 0, "id": "volume", "on": true, "p": {}}])),
        ("slot twice", json!([{"i": 0, "id": "delay", "on": true, "p": {}}, {"i": 0, "id": "chorus_flanger", "on": true, "p": {}}])),
        ("unknown parameter", json!([{"i": 0, "id": "delay", "on": true, "p": {"no_such": 1.0}}])),
        ("not a number", json!([{"i": 0, "id": "delay", "on": true, "p": {"feedback": "x"}}])),
        ("off", json!([{"i": 0, "id": "delay", "on": false, "p": {}}])),
        ("no slot", json!([{"id": "delay", "on": true, "p": {}}])),
        ("one good, one unknown", json!([{"i": 0, "id": "delay", "on": true, "p": {}}, {"i": 1, "id": "no_such_effect", "on": true, "p": {}}])),
        ("empty", json!([])),
    ];
    for (what, json) in bad {
        assert!(audio::FxChain::from_json_strict(&json).is_err(), "{what} made a chain");
    }
    // (the old chains still skip what they can't play)
    assert!(audio::FxChain::from_json(&json!([{"i": 0, "id": "delay", "on": true, "p": {}}, {"i": 1, "id": "no_such_effect", "on": true, "p": {}}])).is_some());
}

/// Counts what the current thread has allocated (live and peak), for memory tests; other threads' allocations don't count.
mod alloc_peak {
    use std::alloc::{GlobalAlloc, Layout, System};
    use std::cell::Cell;
    pub struct Counting;
    thread_local! {
        static LIVE: Cell<isize> = const { Cell::new(0) };
        static PEAK: Cell<isize> = const { Cell::new(0) };
    }
    fn add(d: isize) {
        let _ = LIVE.try_with(|c| {
            let v = c.get() + d;
            c.set(v);
            let _ = PEAK.try_with(|p| if v > p.get() { p.set(v) });
        });
    }
    unsafe impl GlobalAlloc for Counting {
        unsafe fn alloc(&self, l: Layout) -> *mut u8 {
            let p = unsafe { System.alloc(l) };
            if !p.is_null() { add(l.size() as isize) }
            p
        }
        unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
            unsafe { System.dealloc(p, l) };
            add(-(l.size() as isize))
        }
        unsafe fn realloc(&self, p: *mut u8, l: Layout, n: usize) -> *mut u8 {
            let q = unsafe { System.realloc(p, l, n) };
            if !q.is_null() { add(n as isize - l.size() as isize) }
            q
        }
    }
    /// Starts a new peak from what is live now; returns that.
    pub fn reset() -> isize { LIVE.with(|c| { PEAK.with(|p| p.set(c.get())); c.get() }) }
    pub fn peak() -> isize { PEAK.with(|p| p.get()) }
}
#[global_allocator]
static ALLOC: alloc_peak::Counting = alloc_peak::Counting;

/// The alpha.15 review's F01: the loudness of a mix WAV is measured as it is read – the whole file and all its samples
/// were held at once (a 30-minute float mix took 1.29 GiB), and the measure is the same as over the samples in memory.
#[test]
fn a_wav_is_measured_as_it_is_read() {
    let rate = 48_000u32;
    let frames = rate as usize * 60;
    let samples: Vec<f32> = (0..frames * 2)
        .map(|i| { let t = (i / 2) as f32 / rate as f32; (t * 997.0 * std::f32::consts::TAU).sin() * if i % 2 == 0 { 0.25 } else { 0.1 } })
        .collect();
    let wav = |fmt: u16, bits: u16, data: Vec<u8>| {
        let mut v = b"RIFF".to_vec();
        v.extend_from_slice(&(36 + data.len() as u32).to_le_bytes());
        v.extend_from_slice(b"WAVEfmt ");
        v.extend_from_slice(&16u32.to_le_bytes());
        v.extend_from_slice(&fmt.to_le_bytes());
        v.extend_from_slice(&2u16.to_le_bytes());
        v.extend_from_slice(&rate.to_le_bytes());
        v.extend_from_slice(&(rate * 2 * bits as u32 / 8).to_le_bytes());
        v.extend_from_slice(&(2 * bits / 8).to_le_bytes());
        v.extend_from_slice(&bits.to_le_bytes());
        // a chunk the reader passes over
        v.extend_from_slice(b"LIST");
        v.extend_from_slice(&3u32.to_le_bytes());
        v.extend_from_slice(&[1, 2, 3, 0]);
        v.extend_from_slice(b"data");
        v.extend_from_slice(&(data.len() as u32).to_le_bytes());
        v.extend_from_slice(&data);
        v
    };
    let float: Vec<u8> = samples.iter().flat_map(|s| s.to_le_bytes()).collect();
    let pcm16: Vec<u8> = samples.iter().flat_map(|s| ((s * 32767.0).round() as i16).to_le_bytes()).collect();
    let expect = |s: &[f32]| {
        let mut m = filmcraft_audio_dsp::loudness::LoudnessMeter::new(rate as f64, 2);
        for c in s.chunks(2 * 4800) { m.process_interleaved(c); }
        (m.integrated(), m.true_peak_dbtp(), m.loudness_range())
    };
    let s16: Vec<f32> = samples.iter().map(|s| ((s * 32767.0).round() as i16) as f32 / 32768.0).collect();
    let dir = std::env::temp_dir();
    for (name, bytes, want) in [("f32", wav(3, 32, float), expect(&samples)), ("s16", wav(1, 16, pcm16), expect(&s16))] {
        let p = dir.join(format!("klipp-measure-{}-{name}.wav", std::process::id()));
        std::fs::write(&p, &bytes).unwrap();
        drop(bytes);
        let base = alloc_peak::reset();
        let got = audio::measure_wav(&p.to_string_lossy()).unwrap();
        let used = alloc_peak::peak() - base;
        std::fs::remove_file(&p).ok();
        println!("{name}: {got:?}, peak {:.1} MB", used as f64 / 1e6);
        assert!((got.0 - want.0).abs() < 1e-6 && (got.1 - want.1).abs() < 1e-6 && (got.2 - want.2).abs() < 1e-6, "{name}: {got:?} vs {want:?}");
        assert!(used < 4_000_000, "{name}: measuring a 60 s file held {used} bytes");
    }
}

/// The alpha.15 integration review (F08 × F27): a source replaced by other content – its words go from the project and
/// from every undo and redo step (`transcript.forget`), with no step of their own: an Undo or a Redo never brings back
/// words of the file that is gone, and what could be redone stays redoable.
#[test]
fn forgotten_words_never_come_back_through_undo_or_redo() {
    let mut b = Bridge::new();
    ok(&mut b, "file.import", json!({"paths": [media("klipp_a.mp4")]}));
    let snap: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let item = snap["media"][0]["id"].as_u64().unwrap();
    let words = |w: &str| json!({"item": item, "transcript": {"language": "en", "source": "whisper", "speakers": [], "words": [{"text": w, "start": 0, "end": 1000}]}});
    ok(&mut b, "transcript.set", words("old"));
    ok(&mut b, "transcript.set", words("older"));
    ok(&mut b, "transcript.set", words("oldest"));
    ok(&mut b, "edit.undo", json!({}));
    let count = |b: &Bridge| -> (usize, u64) {
        let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
        (s["undoIds"].as_array().map_or(0, |a| a.len()), s["redoCount"].as_u64().unwrap_or(0))
    };
    let before = count(&b);
    assert_eq!(before.1, 1);
    let r = ok(&mut b, "transcript.forget", json!({"items": [item]}));
    assert_eq!(r["removed"], true, "{r}");
    assert_eq!(count(&b), before, "no step of its own; the redo step stays");
    let heard = |b: &mut Bridge| -> usize {
        let r: Value = serde_json::from_str(&b.execute("klipp.transcriptOf", &json!({"item": item}).to_string())).unwrap();
        r["result"]["words"].as_array().map_or(0, |a| a.len())
    };
    assert_eq!(heard(&mut b), 0);
    loop {
        let r: Value = serde_json::from_str(&b.execute("edit.undo", "{}")).unwrap();
        if r["ok"] != true { break; }
        assert_eq!(heard(&mut b), 0, "an undo brought the old words back");
        if count(&b).0 == 0 { break; }
    }
    loop {
        let r: Value = serde_json::from_str(&b.execute("edit.redo", "{}")).unwrap();
        if r["ok"] != true { break; }
        assert_eq!(heard(&mut b), 0, "a redo brought the old words back");
        if count(&b).1 == 0 { break; }
    }
}

/// "Limiter after": the ceiling holds whatever the make-up gain is (the trial's journalist: −26.5 dB asked for, −6.6 out).
#[test]
fn the_limiter_comes_after_the_makeup() {
    let run = |p: Value| {
        let mut c = audio::FxChain::from_json(&json!([{"i": 0, "id": "dynamics_rack", "on": true, "p": p}])).expect("chain");
        let mut x: Vec<f32> = (0..48_000).flat_map(|i| [(i as f32 * 0.05).sin() * 0.8; 2]).collect();
        c.process(&mut x, 2, 48_000);
        x
    };
    let peak = |x: &[f32]| 20.0 * x.iter().fold(0.0f32, |a, v| a.max(v.abs())).log10();
    let asked = json!({"comp_on": 1.0, "comp_threshold": -50.7, "comp_ratio": 20.3, "comp_attack": 212.6, "comp_release": 2157.0, "comp_makeup": 19.9, "lim_on": 1.0, "lim_threshold": -26.5});
    let p = peak(&run(asked.clone()));
    assert!((p + 26.5).abs() < 0.05, "ceiling −26.5 dB, the sound peaks at {p}");
    // the curve in the editor shows the same ceiling
    let t = audio::curve(&json!({"id": "dynamics_rack", "p": asked}), "transfer", &[0.0]).unwrap();
    assert!(t[0] <= -26.49, "{t:?}");
    // the limiter off: the compressor with its make-up as before (4:1 above −20 dB: −1.9 dB in → −15.5 dB, 6 dB up)
    let p = peak(&run(json!({"comp_on": 1.0, "comp_threshold": -20.0, "comp_ratio": 4.0, "comp_attack": 0.1, "comp_makeup": 6.0}))[48_000..]);
    assert!((p + 9.5).abs() < 0.6, "compressed and made up: {p}");
    // the ceiling dragged while the chain runs
    let mut c = audio::FxChain::from_json(&json!([{"i": 0, "id": "dynamics_rack", "on": true, "p": {"comp_makeup": 12.0, "lim_on": 1.0, "lim_threshold": -6.0}}])).unwrap();
    let mut x = vec![0.5f32; 9600];
    c.process(&mut x, 2, 48_000);
    assert!(c.set_param(0, "lim_threshold", -12.0));
    let mut x = vec![0.5f32; 9600];
    c.process(&mut x, 2, 48_000);
    assert!((peak(&x[4800..]) + 12.0).abs() < 0.05, "{}", peak(&x[4800..]));
}

#[test]
fn captions_import_into_selected_track() {
    fn seq(b: &Bridge) -> Value {
        serde_json::from_str::<Value>(&b.snapshot()).unwrap()["sequence"].clone()
    }
    let mut b = Bridge::new();
    let path = std::env::temp_dir().join(format!("caption-target-{}.srt", std::process::id()));
    std::fs::write(&path, "1\n00:00:00,000 --> 00:00:01,000\nHej där\n").unwrap();
    let rejected = |b: &mut Bridge, id: Value| {
        let r: Value = serde_json::from_str(&b.execute("captions.import", &json!({"path": path, "target": id}).to_string())).unwrap();
        assert_eq!(r["ok"], false, "{r}");
    };
    rejected(&mut b, json!(1));
    assert!(seq(&b).is_null());
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let t = ok(&mut b, "captions.newTrack", json!({"name":"Svenska", "language":"sv"}))["track"].clone();
    ok(&mut b, "captions.setTrack", json!({"track":t, "enabled":false, "syncLock":false}));
    ok(&mut b, "captions.setStyle", json!({"track":t, "size":41}));
    ok(&mut b, "captions.import", json!({"path":path, "name":"Svenska"}));
    let before = seq(&b);
    let params = json!({"path":path,"target":t,"name":"Auto","language":"en"});
    let r = ok(&mut b, "captions.import", params.clone());
    assert_eq!(r["track"], t);
    assert_eq!(r["language"], "sv");
    let filled = seq(&b);
    assert_eq!(filled["captionTracks"].as_array().unwrap().len(), 2);
    assert_eq!(filled["captionTracks"][0], before["captionTracks"][0]);
    assert_eq!(filled["captions"], before["captions"]);
    for key in ["name","id","style","enabled","syncLock"] {
        assert_eq!(filled["captionTracks"][1][key], before["captionTracks"][1][key]);
    }
    assert_eq!(filled["hiddenCaptions"][0]["text"], "Hej där");
    std::fs::write(&path, "1\n00:00:01,000 --> 00:00:02,000\nNy text\n").unwrap();
    ok(&mut b, "captions.import", params);
    assert_eq!(seq(&b)["hiddenCaptions"][0]["text"], "Ny text");
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(seq(&b)["captionTracks"], filled["captionTracks"]);
    for id in [json!(-1), json!("C1"), json!(1.5), json!(99999)] {
        rejected(&mut b, id);
    }
    ok(&mut b, "captions.setTrack", json!({"track":t, "locked":true}));
    rejected(&mut b, t.clone());
    ok(&mut b, "edit.undo", json!({}));
    std::fs::write(&path, "").unwrap();
    rejected(&mut b, t);
    assert_eq!(seq(&b)["hiddenCaptions"], filled["hiddenCaptions"]);
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(seq(&b)["captionTracks"], before["captionTracks"]);
    std::fs::remove_file(path).unwrap();
}

fn typing_project() -> (Bridge, u64) {
    let mut b = Bridge::new();
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let track = ok(&mut b, "captions.newTrack", json!({"name": "Text"}));
    ok(&mut b, "captions.add", json!({"track": track["track"], "time": 0, "durationSeconds": 1.0, "text": "Original"}));
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let id = s["sequence"]["captions"][0]["id"].as_u64().unwrap();
    (b, id)
}

fn caption_history(b: &Bridge, expected: &str) -> Vec<Value> {
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    assert_eq!(s["sequence"]["captions"][0]["text"], expected);
    s["undoIds"].as_array().unwrap().clone()
}

#[test]
fn caption_typing_keeps_one_step_across_saves() {
    let (mut b, id) = typing_project();
    let before = caption_history(&b, "Original");
    ok(&mut b, "captions.setText", json!({"caption": id, "text": "A"}));
    let step = caption_history(&b, "A");
    assert_eq!(step.len(), before.len() + 1);
    for text in ["AB", "ABC"] {
        ok(&mut b, "klipp.beginGroup", json!({"withLast": true}));
        ok(&mut b, "captions.setText", json!({"caption": id, "text": text}));
        ok(&mut b, "klipp.endGroup", json!({}));
        assert_eq!(caption_history(&b, text), step);
    }
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(caption_history(&b, "Original"), before);
    ok(&mut b, "edit.redo", json!({}));
    assert_eq!(caption_history(&b, "ABC"), step);
}

#[test]
fn caption_typing_refusal_preserves_first_save_and_can_retry() {
    let (mut b, id) = typing_project();
    let before = caption_history(&b, "Original");
    ok(&mut b, "captions.setText", json!({"caption": id, "text": "A"}));
    let step = caption_history(&b, "A");
    ok(&mut b, "klipp.beginGroup", json!({"withLast": true}));
    let params = json!({"caption": id + 999, "text": "X"});
    let refused: Value = serde_json::from_str(&b.execute("captions.setText", &params.to_string())).unwrap();
    assert_eq!(refused["ok"], false);
    ok(&mut b, "klipp.endGroup", json!({}));
    assert_eq!(caption_history(&b, "A"), step);
    ok(&mut b, "klipp.beginGroup", json!({"withLast": true}));
    ok(&mut b, "captions.setText", json!({"caption": id, "text": "AB"}));
    ok(&mut b, "klipp.endGroup", json!({}));
    assert_eq!(caption_history(&b, "AB"), step);
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(caption_history(&b, "Original"), before);
}

fn title_state(b: &Bridge, id: u64) -> (String, String, Vec<Value>) {
    let s: Value = serde_json::from_str(&b.snapshot()).unwrap();
    let c = s["sequence"]["video"].as_array().unwrap().iter()
        .flat_map(|t| t["clips"].as_array().unwrap().iter())
        .find(|c| c["id"] == id).unwrap();
    let text = c["text"]["text"].as_str().unwrap().to_string();
    let name = c["name"].as_str().unwrap_or("").to_string();
    (text, name, s["undoIds"].as_array().unwrap().clone())
}

#[test]
fn title_typing_keeps_text_and_name() {
    let mut b = Bridge::new();
    ok(&mut b, "file.newSequence", json!({"width": 1280, "height": 720, "fps": 25.0}));
    let r = ok(&mut b, "graphics.newText", json!({
        "text": "Original", "size": 80.0, "seconds": 2.0, "position": [640.0, 600.0]
    }));
    let title = r["clip"].as_u64().unwrap();
    let (orig_text, orig_name, before) = title_state(&b, title);
    assert_eq!(orig_text, "Original");

    // Första gruppen: spara titel A och byt namn.
    ok(&mut b, "klipp.beginGroup", json!({}));
    ok(&mut b, "graphics.setText", json!({"clip": title, "text": "A"}));
    ok(&mut b, "clip.rename", json!({"clip": title, "name": "Rubrik A"}));
    ok(&mut b, "klipp.endGroup", json!({}));
    let (t, n, step) = title_state(&b, title);
    assert_eq!((t.as_str(), n.as_str()), ("A", "Rubrik A"));
    assert_eq!(step.len(), before.len() + 1);

    // withLast: fel id vägras utan ändring.
    ok(&mut b, "klipp.beginGroup", json!({"withLast": true}));
    let params = json!({"clip": title + 999, "text": "X"});
    let refused: Value =
        serde_json::from_str(&b.execute("graphics.setText", &params.to_string())).unwrap();
    assert_eq!(refused["ok"], false);
    assert_eq!(title_state(&b, title), ("A".to_string(), "Rubrik A".to_string(), step.clone()));
    ok(&mut b, "klipp.endGroup", json!({}));
    assert_eq!(title_state(&b, title), ("A".to_string(), "Rubrik A".to_string(), step.clone()));

    // Nytt försök: AB och nytt namn, fortfarande samma undo-steg.
    ok(&mut b, "klipp.beginGroup", json!({"withLast": true}));
    ok(&mut b, "graphics.setText", json!({"clip": title, "text": "AB"}));
    ok(&mut b, "clip.rename", json!({"clip": title, "name": "Rubrik AB"}));
    ok(&mut b, "klipp.endGroup", json!({}));
    let (t, n, ids) = title_state(&b, title);
    assert_eq!((t.as_str(), n.as_str()), ("AB", "Rubrik AB"));
    assert_eq!(ids, step);

    // Undo ger originalet.
    ok(&mut b, "edit.undo", json!({}));
    assert_eq!(title_state(&b, title), (orig_text, orig_name, before));

    // Redo ger AB med namn.
    ok(&mut b, "edit.redo", json!({}));
    assert_eq!(title_state(&b, title), ("AB".to_string(), "Rubrik AB".to_string(), step));
}
