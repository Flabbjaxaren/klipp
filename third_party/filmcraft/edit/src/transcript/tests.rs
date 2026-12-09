//! Deterministic tests of the transcript → sequence mapping and the text-based edits, on the
//! hand-made interview transcript (`tests/fixtures/interview.transcript.json`, 10 s, two speakers,
//! a 2 s pause after "show.", fillers "Um," and "uh", phrase "you know.").

use super::*;
use filmcraft_project::{Label, Project, SequenceSettings, TrackItem};
use filmcraft_time::FrameRate;

const R: FrameRate = FrameRate { num: 25, den: 1 };
const MEDIA: ItemId = ItemId(1);

fn s(x: f64) -> Tick {
    Tick((x * TICKS_PER_SECOND as f64).round() as i64)
}

fn fixture() -> Transcript {
    let mut t: Transcript = serde_json::from_str(include_str!("../../tests/fixtures/interview.transcript.json")).unwrap();
    t.normalize();
    t.check().unwrap();
    t
}

fn transcripts() -> Transcripts {
    let mut m = Transcripts::new();
    m.insert(MEDIA, Arc::new(fixture()));
    m
}

fn seq() -> Sequence {
    let mut p = Project::new("t");
    let id = p.new_sequence("s", SequenceSettings { frame_rate: R, ..Default::default() }, 1, 2, None);
    p.sequence(id).unwrap().clone()
}

fn clip(id: u64, start: f64, dur: f64, src_in: f64) -> TrackItem {
    TrackItem {
        custom_label_color: None,
        id: ClipId(id),
        item: MEDIA,
        name: "interview".into(),
        label: Label::Iris,
        start: s(start),
        duration: s(dur),
        source_in: s(src_in),
        speed: 1.0,
        reverse: false,
        enabled: true,
        link: None,
        group: None,
        effects: vec![],
        markers: vec![],
        gain_db: 0.0,
        frame_hold: None,
        scale_to_frame: false,
        essential: None,
        multicam: None,
        time_interpolation: Default::default(),
        maintain_pitch: false,
        hold_filters: false,
        field_options: None,
        source_channels: Vec::new(),
        audio_stream: 0,
        graphic: None,
    }
}

fn texts(w: &[SeqWord]) -> Vec<&str> {
    w.iter().map(|w| w.text.as_str()).collect()
}

fn media_dur(_: ItemId) -> Option<Tick> {
    Some(s(10.0))
}

fn whole() -> Sequence {
    let mut q = seq();
    q.audio_tracks[0].items.push(clip(100, 0.0, 10.0, 0.0));
    q
}

#[test]
fn words_map_through_the_clip() {
    let mut q = seq();
    // media 3.5 s – 6.5 s at timeline 2 s
    q.audio_tracks[0].items.push(clip(100, 2.0, 3.0, 3.5));
    let w = sequence_words(&q, &transcripts());
    assert_eq!(texts(&w), ["Um,", "today", "we", "talk", "about", "rivers."]);
    assert_eq!(w[0].start, s(2.2));
    assert_eq!(w[0].end, s(2.5));
    assert_eq!(w[5].end, s(4.4));
    assert!(w.iter().all(|x| x.clip == ClipId(100) && x.item == MEDIA && x.track == 0));
    assert_eq!(w[0].index, 4);
    assert_eq!(w[0].speaker.as_deref(), Some("Speaker 1"));
}

#[test]
fn a_cut_word_is_kept_by_its_midpoint_and_clamped() {
    let mut q = seq();
    // cut inside "show." (1.20–1.70, midpoint 1.45): the clip starts at media 1.4
    q.audio_tracks[0].items.push(clip(100, 0.0, 1.0, 1.4));
    let w = sequence_words(&q, &transcripts());
    assert_eq!(texts(&w), ["show."]);
    assert_eq!(w[0].start, Tick::ZERO);
    assert_eq!(w[0].end, s(0.3));
}

#[test]
fn speed_scales_word_times() {
    let mut q = seq();
    let mut c = clip(100, 0.0, 5.0, 0.0);
    c.speed = 2.0;
    q.audio_tracks[0].items.push(c);
    let w = sequence_words(&q, &transcripts());
    assert_eq!(w.len(), 20);
    assert_eq!((w[3].start, w[3].end), (s(0.6), s(0.85)));
}

/// Klipp (A15-F27): a dialogue clip on two tracks is heard twice, so its words are listed twice, each with its own
/// clip and track (FilmCraft kept the top track's and dropped the other's); a disabled clip is silent; a reversed
/// clip's words are listed backwards, flagged.
#[test]
fn every_track_keeps_its_words_disabled_clips_are_silent_reversed_ones_backwards() {
    let mut q = whole();
    q.audio_tracks[1].items.push(clip(101, 0.0, 10.0, 0.0));
    let w = sequence_words(&q, &transcripts());
    assert_eq!(w.len(), 40);
    assert_eq!(w.iter().filter(|x| x.track == 1 && x.clip == ClipId(101)).count(), 20);
    assert_eq!(w.iter().filter(|x| x.track_id == q.audio_tracks[1].id).count(), 20);
    // the same word on both tracks: A1's first
    assert_eq!((w[0].track, w[1].track), (0, 1));
    assert_eq!((w[0].index, w[1].index), (0, 0));
    q.audio_tracks[0].items[0].enabled = false;
    let w = sequence_words(&q, &transcripts());
    assert_eq!(w.len(), 20);
    assert!(w.iter().all(|x| x.track == 1));
    q.audio_tracks[1].items[0].reverse = true;
    let w = sequence_words(&q, &transcripts());
    assert_eq!(w.len(), 20);
    assert!(w.iter().all(|x| x.reversed));
    assert_eq!(w[0].index, 19, "heard backwards: the last word first");
    // "Welcome" (media 0.50–0.90) is heard at 9.10–9.50
    let welcome = w.iter().find(|x| x.index == 0).unwrap();
    assert_eq!((welcome.start, welcome.end), (s(9.1), s(9.5)));
}

#[test]
fn two_clips_of_the_same_media_repeat_words_in_edit_order() {
    let mut q = seq();
    // "rivers." twice: media 5.3–5.9 at 0 s and again at 1 s
    q.audio_tracks[0].items.push(clip(100, 0.0, 1.0, 5.2));
    q.audio_tracks[0].items.push(clip(101, 1.0, 1.0, 5.2));
    let w = sequence_words(&q, &transcripts());
    assert_eq!(texts(&w), ["rivers.", "rivers."]);
    assert_eq!(w[1].start, s(1.1));
    assert_eq!(w[1].clip, ClipId(101));
}

#[test]
fn search_word_at_and_paragraphs() {
    let w = sequence_words(&whole(), &transcripts());
    assert_eq!(search(&w, "rivers"), vec![9..10, 17..18]);
    assert_eq!(search(&w, "YOU kn"), vec![18..20]);
    assert_eq!(search(&w, "talk about"), vec![7..9]);
    assert!(search(&w, "  ").is_empty());
    assert_eq!(word_at(&w, s(4.2)), Some(5));
    assert_eq!(word_at(&w, s(2.5)), None); // in the pause
    assert_eq!(word_at(&w, s(0.1)), None);
    // pause ≥ 1.5 s after "show.", speaker change before "Thanks"
    assert_eq!(paragraphs(&w, s(1.5)), vec![0..4, 4..10, 10..20]);
}

#[test]
fn word_ranges_snap_outward() {
    let w = sequence_words(&whole(), &transcripts());
    // "Welcome to the show." 0.50–1.70 → frames 12..43 (0.48–1.72)
    let r = word_range(&w, 3, 0, R).unwrap();
    assert_eq!((r.start, r.end()), (s(0.48), s(1.72)));
    let m = media_word_range(&fixture(), 4, 9, R).unwrap();
    assert_eq!((m.start, m.end()), (s(3.68), s(5.92)));
    assert!(word_range(&w, 0, 99, R).is_none());
}

#[test]
fn extract_text_closes_the_gap() {
    let mut q = whole();
    let w = sequence_words(&q, &transcripts());
    let r = word_range(&w, 0, 3, R).unwrap();
    let mut next = 1000;
    let mut ctx = EditCtx { next_id: &mut next, media_duration: &media_dur, media_start: &|_| Tick::ZERO, min_duration: R.frame_duration() };
    let tracks: Vec<TrackId> = q.all_tracks().map(|t| t.id).collect();
    crate::extract(&mut q, &tracks, r, &mut ctx);
    q.check().unwrap();
    let w2 = sequence_words(&q, &transcripts());
    assert_eq!(w2.len(), 16);
    assert_eq!(w2[0].text, "Um,");
    assert_eq!(w2[0].start, s(3.70) - r.duration);
}

#[test]
fn pauses_are_found_and_removed_in_one_pass() {
    let mut q = whole();
    let w = sequence_words(&q, &transcripts());
    // only the 2 s pause after "show." is ≥ 1 s; 0.1 s is kept on each side
    let p = find_pauses(&w, s(1.0), s(0.1), R);
    assert_eq!(p.len(), 1);
    assert_eq!((p[0].start, p[0].end()), (s(1.80), s(3.60)));
    // 0.4 s threshold also finds 5.90→6.40 and 7.60→8.00
    let p2 = find_pauses(&w, s(0.4), s(0.1), R);
    assert_eq!(p2.len(), 3);
    let mut next = 1000;
    let mut ctx = EditCtx { next_id: &mut next, media_duration: &media_dur, media_start: &|_| Tick::ZERO, min_duration: R.frame_duration() };
    let removed = ripple_delete_ranges(&mut q, p2.clone(), &mut ctx);
    q.check().unwrap();
    assert_eq!(removed, p2.iter().map(|r| r.duration).fold(Tick::ZERO, |a, b| a + b));
    let w2 = sequence_words(&q, &transcripts());
    assert_eq!(texts(&w2), texts(&w));
    // the long pause is now 0.2 s
    assert_eq!(w2[4].start - w2[3].end, s(0.2));
    assert_eq!(w2.last().unwrap().end, s(10.0) - removed);
    assert!(find_pauses(&w2, s(0.4), s(0.1), R).is_empty());
}

#[test]
fn fillers_are_found_with_phrases_and_removed() {
    let mut q = whole();
    let w = sequence_words(&q, &transcripts());
    let defaults: Vec<String> = DEFAULT_FILLERS.iter().map(|x| x.to_string()).collect();
    let hits = find_fillers(&w, &defaults);
    assert_eq!(hits, vec![4..5, 15..16]);
    let mut more = defaults.clone();
    more.push("You know".into());
    more.push("you".into());
    assert_eq!(find_fillers(&w, &more), vec![4..5, 15..16, 18..20]);
    let ranges = filler_ranges(&w, &hits, R);
    // "Um," 3.70–4.00 → nearest frames 3.68–4.00; "uh" 8.20–8.50 → 8.20–8.48
    assert_eq!(ranges.iter().map(|r| (r.start, r.end())).collect::<Vec<_>>(), vec![(s(3.68), s(4.00)), (s(8.20), s(8.48))]);
    let mut next = 1000;
    let mut ctx = EditCtx { next_id: &mut next, media_duration: &media_dur, media_start: &|_| Tick::ZERO, min_duration: R.frame_duration() };
    ripple_delete_ranges(&mut q, ranges, &mut ctx);
    q.check().unwrap();
    let w2 = sequence_words(&q, &transcripts());
    assert_eq!(w2.len(), 18);
    assert!(find_fillers(&w2, &defaults).is_empty());
    assert_eq!(q.audio_tracks[0].items.len(), 3);
}

#[test]
fn merge_ranges_joins_overlaps() {
    let r = |a: f64, b: f64| TimeRange::from_bounds(s(a), s(b));
    let m = merge_ranges(vec![r(5.0, 6.0), r(1.0, 2.0), r(1.5, 3.0), r(3.0, 4.0)]);
    assert_eq!(m, vec![r(1.0, 4.0), r(5.0, 6.0)]);
}

fn check_blocks(b: &[CaptionBlock], rules: &CaptionRules) {
    for (i, x) in b.iter().enumerate() {
        assert!(x.end > x.start, "{x:?}");
        assert_eq!(R.snap(x.start), x.start);
        assert_eq!(R.snap(x.end), x.end);
        let lines: Vec<&str> = x.text.lines().collect();
        assert!(lines.len() <= rules.lines, "{x:?}");
        assert!(lines.iter().all(|l| l.chars().count() <= rules.max_chars), "{x:?}");
        if i > 0 {
            assert!(x.start >= b[i - 1].end + Tick(R.frame_duration().0 * rules.gap_frames), "{:?} overlaps {:?}", b[i - 1], x);
        }
    }
}

#[test]
fn captions_follow_line_length_speaker_and_pause_rules() {
    let w = sequence_words(&whole(), &transcripts());
    let rules = CaptionRules::default();
    let b = caption_blocks(&w, &rules, R);
    check_blocks(&b, &rules);
    assert_eq!(
        b.iter().map(|x| x.text.as_str()).collect::<Vec<_>>(),
        ["Welcome to the show.", "Um, today we talk about rivers.", "Thanks for having me. I uh love rivers,\nyou know."]
    );
    assert_eq!((b[0].start, b[0].end), (s(0.48), s(1.72)));
    assert_eq!(b[2].speaker.as_deref(), Some("Speaker 2"));
    assert_eq!(b[2].words, 10..20);

    // single 20-character lines, two-frame gaps, 3 s minimum
    let tight = CaptionRules { max_chars: 20, lines: 1, gap_frames: 2, min_duration: s(3.0), ..Default::default() };
    let b = caption_blocks(&w, &tight, R);
    check_blocks(&b, &tight);
    assert!(b.len() >= 5);
    // the first block is extended to 3 s (room before "Um,")
    assert_eq!(b[0].end - b[0].start, s(3.0));
    // every word is shown exactly once, in order
    let all: Vec<usize> = b.iter().flat_map(|x| x.words.clone()).collect();
    assert_eq!(all, (0..20).collect::<Vec<_>>());
}

#[test]
fn captions_never_overlap_with_dense_words() {
    // 30 one-frame words back to back
    let words: Vec<SeqWord> = (0..30)
        .map(|i| SeqWord {
            text: format!("w{i}."),
            start: R.tick_of(i),
            end: R.tick_of(i + 1),
            clip: ClipId(1),
            item: MEDIA,
            index: i as usize,
            track: 0,
            speaker: if i % 3 == 0 { Some("A".into()) } else { Some("B".into()) },
            confidence: 1.0,
            ..Default::default()
        })
        .collect();
    let rules = CaptionRules { gap_frames: 1, ..Default::default() };
    let b = caption_blocks(&words, &rules, R);
    check_blocks(&b, &rules);
}

fn sw(text: &str, i: usize) -> SeqWord {
    SeqWord {
        text: text.into(),
        start: Tick(i as i64),
        end: Tick(i as i64 + 1),
        clip: ClipId(1),
        item: MEDIA,
        index: i,
        track: 0,
        speaker: None,
        confidence: 1.0,
        ..Default::default()
    }
}

/// The straightforward search: restart the query at every position.
fn naive_search(words: &[SeqWord], query: &str) -> Vec<std::ops::Range<usize>> {
    let q: Vec<String> = query.split_whitespace().map(filmcraft_project::transcript::normalize_word).filter(|s| !s.is_empty()).collect();
    let norm: Vec<String> = words.iter().map(SeqWord::normalized).collect();
    let mut out = Vec::new();
    for i in 0..norm.len().saturating_sub(q.len().saturating_sub(1)) {
        if !q.is_empty() && q.iter().enumerate().all(|(k, qw)| if k + 1 == q.len() { norm[i + k].starts_with(qw.as_str()) } else { norm[i + k] == *qw }) {
            out.push(i..i + q.len());
        }
    }
    out
}

#[test]
fn phrase_search_matches_the_plain_search_on_repeated_words() {
    let mut x = 12345u32;
    let mut next = || {
        x = x.wrapping_mul(1_103_515_245).wrapping_add(12345);
        (x >> 16) as usize
    };
    for _ in 0..300 {
        let words: Vec<SeqWord> = (0..(next() % 30)).map(|i| sw(["a", "ab", "b"][next() % 3], i)).collect();
        let query: Vec<&str> = (0..(1 + next() % 5)).map(|_| ["a", "ab", "b"][next() % 3]).collect();
        let query = query.join(" ");
        assert_eq!(search(&words, &query), naive_search(&words, &query), "{query:?}");
    }
}

#[test]
fn a_long_repeated_prefix_does_not_make_search_quadratic() {
    let words: Vec<SeqWord> = (0..20_000).map(|i| sw("a", i)).collect();
    let query = format!("{}b", "a ".repeat(5_000));
    // (a quadratic search would need ~10^8 comparisons here; the result is the check, not a clock)
    assert!(search(&words, &query).is_empty());
}

// ---------------------------------------------------------------- Klipp, A15-F27: several sources at once

const SONG: ItemId = ItemId(2);
const OTHER: ItemId = ItemId(3);

fn said(words: &[(&str, f64, f64)]) -> Arc<Transcript> {
    let mut t = Transcript { language: "en".into(), ..Default::default() };
    t.words = words.iter().map(|(x, a, b)| filmcraft_project::Word::new(*x, s(*a), s(*b))).collect();
    t.normalize();
    Arc::new(t)
}

fn clip_of(item: ItemId, id: u64, start: f64, dur: f64, src_in: f64) -> TrackItem {
    TrackItem { item, ..clip(id, start, dur, src_in) }
}

/// Music with sung words on A1 and the interview on A2, at the same time: both keep their words, each word tied to its
/// clip, track, item and index; words of both that start together are both there (A1's first).
#[test]
fn music_and_dialogue_at_once_both_keep_their_words() {
    let mut q = seq();
    q.audio_tracks[0].items.push(clip_of(SONG, 200, 0.0, 10.0, 0.0));
    q.audio_tracks[1].items.push(clip(100, 0.0, 10.0, 0.0));
    let mut t = transcripts();
    // "la" starts with "Welcome" (0.50 s)
    t.insert(SONG, said(&[("la", 0.5, 0.7), ("love", 3.0, 3.4)]));
    let w = sequence_words(&q, &t);
    assert_eq!(w.len(), 22);
    assert_eq!(texts(&w)[..2], ["la", "Welcome"]);
    assert_eq!((w[0].track, w[0].clip, w[0].item, w[0].index), (0, ClipId(200), SONG, 0));
    assert_eq!((w[1].track, w[1].clip, w[1].item, w[1].index), (1, ClipId(100), MEDIA, 0));
    assert_eq!(w.iter().filter(|x| x.item == MEDIA).count(), 20, "the dialogue under the music keeps every word");
    assert_eq!(by_source(&w).len(), 2);
    assert!(w.iter().all(|x| x.sound == Sound::default() && !x.reversed));
}

/// Two clips of one file play its two streams: each reads the transcript of the stream it plays (the project's
/// transcripts told apart by sound), with the same word times.
#[test]
fn clips_of_one_file_read_the_transcript_of_the_sound_they_play() {
    let mut p = Project::new("t");
    p.set_transcript(MEDIA, Some(Sound::new(1, vec![])), said(&[("left", 1.0, 1.4), ("mic", 2.0, 2.4)]));
    p.set_transcript(MEDIA, Some(Sound::new(2, vec![])), said(&[("right", 1.0, 1.4), ("side", 2.0, 2.4)]));
    let mut q = seq();
    let mut a = clip(100, 0.0, 5.0, 0.0);
    a.audio_stream = 1;
    let mut b = clip(101, 0.0, 5.0, 0.0);
    b.audio_stream = 2;
    q.audio_tracks[0].items.push(a);
    q.audio_tracks[1].items.push(b);
    let w = sequence_words(&q, &p);
    assert_eq!(texts(&w), ["left", "right", "mic", "side"]);
    assert_eq!(w.iter().map(|x| x.sound.stream).collect::<Vec<_>>(), [1, 2, 1, 2]);
    // the map of one transcript per item reads the same for both (the FilmCraft way)
    assert_eq!(sequence_words(&q, &p.transcripts).len(), 4);
    assert_eq!(texts(&sequence_words(&q, &p.transcripts))[..2], ["left", "left"]);
    // a clip of the first stream has no transcript of its own: no words, not another stream's
    q.audio_tracks[0].items.push(clip(102, 6.0, 2.0, 0.0));
    assert_eq!(sequence_words(&q, &p).len(), 4);
}

/// Picked by identity (clip, index), not by time: of two words that start together the picked one sets the range,
/// widened to frames; the cut takes every word whose middle lies in it on the tracks that are cut.
#[test]
fn a_selection_by_identity_sets_the_range_and_says_every_word_it_cuts() {
    let mut q = seq();
    q.audio_tracks[0].items.push(clip_of(SONG, 200, 0.0, 10.0, 0.0));
    q.audio_tracks[1].items.push(clip_of(OTHER, 300, 0.0, 10.0, 0.0));
    let mut t = Transcripts::new();
    t.insert(SONG, said(&[("Hello", 1.0, 1.4), ("there", 2.0, 2.4)]));
    t.insert(OTHER, said(&[("Goodbye", 1.0, 1.79), ("now", 1.82, 2.1)]));
    let w = sequence_words(&q, &t);
    let goodbye = find_keys(&w, &[(ClipId(300), 0)]).unwrap();
    let r = selection_range(&w, &goodbye, R).unwrap();
    assert_eq!((r.start, r.end()), (s(1.0), s(1.8)));
    let hello = find_keys(&w, &[(ClipId(200), 0)]).unwrap();
    let r2 = selection_range(&w, &hello, R).unwrap();
    assert_eq!((r2.start, r2.end()), (s(1.0), s(1.4)));
    // both tracks cut: "Hello" and "Goodbye" go ("now" has its middle after 1.8 s); A1 left alone: only "Goodbye"
    let cut = |ix: Vec<usize>| ix.into_iter().map(|i| w[i].text.as_str()).collect::<Vec<_>>();
    assert_eq!(cut(words_cut(&w, r, |_| true)), ["Hello", "Goodbye"]);
    assert_eq!(cut(words_cut(&w, r, |t| t == 1)), ["Goodbye"]);
    // a word no longer there: no selection
    assert!(find_keys(&w, &[(ClipId(300), 7)]).is_none());
    // a selection over both sources: from the earliest start to the latest end
    let both = find_keys(&w, &[(ClipId(300), 1), (ClipId(200), 1)]).unwrap();
    let r3 = selection_range(&w, &both, R).unwrap();
    assert_eq!((r3.start, r3.end()), (s(1.8), s(2.4)));
}

/// Fillers are matched within one source and never removed where another source speaks over them; a word heard on
/// two tracks is one word (its filler goes on both).
#[test]
fn fillers_are_found_per_source_and_never_cut_another_speaker() {
    let mut q = seq();
    q.audio_tracks[0].items.push(clip_of(SONG, 200, 0.0, 10.0, 0.0));
    q.audio_tracks[1].items.push(clip_of(OTHER, 300, 0.0, 10.0, 0.0));
    let mut t = Transcripts::new();
    t.insert(SONG, said(&[("Well", 0.5, 0.9), ("um", 1.0, 1.3), ("then", 1.4, 1.8), ("uh", 3.0, 3.3), ("you", 4.0, 4.2)]));
    t.insert(OTHER, said(&[("Right", 1.1, 1.5), ("know", 4.3, 4.5)]));
    let w = sequence_words(&q, &t);
    let fillers: Vec<String> = ["um", "uh", "you know"].iter().map(|x| x.to_string()).collect();
    // "um" is talked over by "Right": stays; "uh" goes; "you" (A1) + "know" (A2) are not one phrase
    let r = source_filler_ranges(&w, &fillers, |_| true, R);
    assert_eq!(r.iter().map(|x| (x.start, x.end())).collect::<Vec<_>>(), [(s(3.0), s(3.28))]);
    // only A2's fillers looked for: none
    assert!(source_filler_ranges(&w, &fillers, |x| x.track == 1, R).is_empty());
    // the same clip on both tracks: its fillers go, once each
    let mut q2 = seq();
    q2.audio_tracks[0].items.push(clip_of(SONG, 200, 0.0, 10.0, 0.0));
    q2.audio_tracks[1].items.push(clip_of(SONG, 201, 0.0, 10.0, 0.0));
    let w2 = sequence_words(&q2, &t);
    assert_eq!(source_filler_ranges(&w2, &fillers, |_| true, R).len(), 2);
    // and with only A1 looked at, A2's copy of each goes with it
    assert_eq!(source_filler_ranges(&w2, &fillers, |x| x.track == 0, R).len(), 2);
}

/// A pause is where every source is silent: the latest end so far counts (a long word of another source spans the
/// words after it), and one source's pause is split around another's words.
#[test]
fn pauses_are_where_every_source_is_silent() {
    let mut q = seq();
    q.audio_tracks[0].items.push(clip_of(SONG, 200, 0.0, 10.0, 0.0));
    q.audio_tracks[1].items.push(clip_of(OTHER, 300, 0.0, 10.0, 0.0));
    let mut t = Transcripts::new();
    t.insert(SONG, said(&[("then", 1.4, 1.8), ("go.", 6.0, 6.4)]));
    t.insert(OTHER, said(&[("mmmmm", 1.0, 5.0)]));
    let w = sequence_words(&q, &t);
    // all words: silent only from 5.0 to 6.0
    let p = find_pauses(&w, s(0.8), s(0.15), R);
    assert_eq!(p.iter().map(|x| (x.start, x.end())).collect::<Vec<_>>(), [(s(5.16), s(5.84))]);
    // A1's own pause 1.8–6.0 without A2's word: the same piece
    let others: Vec<&SeqWord> = w.iter().filter(|x| x.track == 1).collect();
    let p2 = pause_without(TimeRange::from_bounds(s(1.8), s(6.0)), others, s(0.8), s(0.15), R);
    assert_eq!(p2, p);
    // the word being spoken at 3 s is A2's long one
    assert_eq!(word_at(&w, s(3.0)).map(|i| w[i].text.as_str()), Some("mmmmm"));
    assert_eq!(word_at(&w, s(5.5)), None);
}
