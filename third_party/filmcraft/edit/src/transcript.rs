//! Text-based editing: the sequence transcript and the edits made through it.
//!
//! Clip transcripts (`filmcraft_project::Transcript`) hold words in **media time**. The sequence
//! transcript ([`sequence_words`]) maps them through the audio track items that play them:
//!
//! - every source keeps its words (Klipp, A15-F27): where clips on several audio tracks play at
//!   once – music with sung words, two speakers, two microphones of one file – each clip's words are
//!   listed, sorted by time and then track. (FilmCraft let the top track's transcribed clips claim
//!   their time range and dropped every other source's words there.) A clip reads the transcript of
//!   the sound it plays ([`TranscriptLookup`]: its item, audio stream and channels), and every word
//!   says where it is heard: [`SeqWord::clip`], [`SeqWord::track`] / [`SeqWord::track_id`],
//!   [`SeqWord::item`], [`SeqWord::sound`] and its [`SeqWord::index`] in that transcript – an
//!   identity that a move, trim, split, speed change or reverse keeps (a split hands the words after
//!   the cut to the new clip; the item, sound and index stay). Which sources a view shows is the
//!   view's choice, not the list's.
//! - a word belongs to a clip when its midpoint, mapped through the clip's speed, falls inside the
//!   clip; its timeline bounds are clamped to the clip, so a word cut by an edit is shown cut;
//! - a reversed clip's words are listed where they are heard, last word first
//!   ([`SeqWord::reversed`]); disabled clips and frame holds contribute no words (they play no
//!   speech).
//!
//! Text edits turn word selections into timeline ranges ([`word_range`], [`selection_range`])
//! snapped outward to frames, then reuse the ordinary [`crate::extract`] / [`crate::lift`] edits:
//! the range is cut on every track the edit reaches, so the words of every source whose midpoint
//! lies in it go too ([`words_cut`] says which). Pause and filler-word removal ([`find_pauses`],
//! [`source_filler_ranges`]) produce many ranges that [`ripple_delete_ranges`] removes in one pass,
//! right to left; they never cut into a word of another source. Captions come from
//! [`caption_blocks`].

use std::collections::BTreeMap;
use std::sync::Arc;

use filmcraft_project::{Caption, ClipId, ItemId, Project, Sequence, Sound, TrackId, Transcript};
use filmcraft_time::{FrameRate, TICKS_PER_SECOND, Tick, TimeRange};

use crate::EditCtx;

/// A word of the sequence transcript.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct SeqWord {
    pub text: String,
    /// Sequence time.
    pub start: Tick,
    pub end: Tick,
    /// The track item it is heard through and that item's media.
    pub clip: ClipId,
    pub item: ItemId,
    /// Index of the word in the transcript the clip reads.
    pub index: usize,
    /// Audio track index (0 = A1).
    pub track: usize,
    /// The audio track (stays the same when tracks are added or removed around it).
    pub track_id: TrackId,
    /// The sound of the item the clip plays (stream, channels): the transcript the word is from.
    pub sound: Sound,
    /// Heard backwards (a reversed clip).
    pub reversed: bool,
    pub speaker: Option<String>,
    pub confidence: f32,
}

impl SeqWord {
    pub fn normalized(&self) -> String {
        filmcraft_project::transcript::normalize_word(&self.text)
    }
    pub fn range(&self) -> TimeRange {
        TimeRange::from_bounds(self.start, self.end.max(self.start))
    }
    /// The middle of the word: it is in a range when this is.
    pub fn mid(&self) -> Tick {
        Tick(self.start.0 + (self.end.max(self.start).0 - self.start.0) / 2)
    }
    /// The word that is meant when a word is picked: its clip and index (unique in a sequence).
    pub fn key(&self) -> (ClipId, usize) {
        (self.clip, self.index)
    }
    /// The source the word is heard from: the track and the media item's sound. Two clips of one
    /// source lying end to end are one take of it.
    pub fn source(&self) -> (TrackId, ItemId, &Sound) {
        (self.track_id, self.item, &self.sound)
    }
}

/// Transcripts by media item (as in `Project::transcripts`).
pub type Transcripts = BTreeMap<ItemId, Arc<Transcript>>;

/// The transcript a clip reads: of its media item and the sound it plays.
pub trait TranscriptLookup {
    fn transcript_of(&self, item: ItemId, sound: &Sound) -> Option<&Arc<Transcript>>;
}

/// One transcript per item, whatever sound a clip plays.
impl TranscriptLookup for Transcripts {
    fn transcript_of(&self, item: ItemId, _: &Sound) -> Option<&Arc<Transcript>> {
        self.get(&item)
    }
}

/// The project's transcripts, told apart by sound where they are ([`Project::transcript_for`]).
impl TranscriptLookup for Project {
    fn transcript_of(&self, item: ItemId, sound: &Sound) -> Option<&Arc<Transcript>> {
        self.transcript_for(item, sound)
    }
}

fn ticks(t: f64) -> Tick {
    Tick(t.round() as i64)
}

/// The sequence transcript: words of every transcribed clip on the audio tracks, in sequence
/// time order, then track order (see the module docs for the rules).
pub fn sequence_words<T: TranscriptLookup + ?Sized>(seq: &Sequence, transcripts: &T) -> Vec<SeqWord> {
    let mut out: Vec<SeqWord> = Vec::new();
    for (ti, track) in seq.audio_tracks.iter().enumerate() {
        for it in &track.items {
            let speed = it.speed.abs();
            if !it.enabled || it.frame_hold.is_some() || speed <= 0.0 || it.duration <= Tick::ZERO {
                continue;
            }
            let sound = Sound::of_clip(it);
            let Some(tr) = transcripts.transcript_of(it.item, &sound) else { continue };
            let reversed = it.reverse || it.speed < 0.0;
            let media_end = it.source_in + ticks(it.duration.0 as f64 * speed);
            // forwards from the source in point; reversed, backwards from the source out point
            let to_tl = |m: Tick| {
                if reversed {
                    it.start + ticks((media_end - m).0 as f64 / speed)
                } else {
                    it.start + ticks((m - it.source_in).0 as f64 / speed)
                }
            };
            for wi in tr.words_in(TimeRange::from_bounds(it.source_in, media_end.max(it.source_in))) {
                let w = &tr.words[wi];
                let (x, y) = (to_tl(w.start), to_tl(w.end.max(w.start)));
                let (a, b) = (x.min(y), x.max(y));
                let mid = Tick(a.0 + (b.0 - a.0) / 2);
                if mid < it.start || mid >= it.end() {
                    continue;
                }
                out.push(SeqWord {
                    text: w.text.clone(),
                    start: a.max(it.start),
                    end: b.min(it.end()).max(a.max(it.start)),
                    clip: it.id,
                    item: it.item,
                    index: wi,
                    track: ti,
                    track_id: track.id,
                    sound: sound.clone(),
                    reversed,
                    speaker: tr.speaker_name(w),
                    confidence: w.confidence,
                });
            }
        }
    }
    // (a stable order for words of several sources at the same time: by track, then clip and word)
    out.sort_by(|a, b| (a.start, a.track, a.end, a.clip, a.index).cmp(&(b.start, b.track, b.end, b.clip, b.index)));
    out
}

/// Index of a word being spoken at `t`: of the words around `t` (several sources can speak at
/// once) the one that started last.
pub fn word_at(words: &[SeqWord], t: Tick) -> Option<usize> {
    let n = words.partition_point(|w| w.start <= t);
    (0..n).rev().find(|&i| t < words[i].end)
}

/// The words of `words` picked by [`SeqWord::key`] (clip, index), as indices; None when one of
/// them is not in the list (the selection is out of date).
pub fn find_keys(words: &[SeqWord], keys: &[(ClipId, usize)]) -> Option<Vec<usize>> {
    keys.iter().map(|k| words.iter().position(|w| w.key() == *k)).collect()
}

/// Timeline range of the picked words (indices): from the earliest start to the latest end,
/// snapped outward to frames. Words of several sources can be picked; their order doesn't matter.
pub fn selection_range(words: &[SeqWord], picked: &[usize], rate: FrameRate) -> Option<TimeRange> {
    let ws: Vec<&SeqWord> = picked.iter().map(|&i| words.get(i)).collect::<Option<_>>()?;
    let s = ws.iter().map(|w| w.start).min()?;
    let e = ws.iter().map(|w| w.end).max()?;
    Some(snap_outward(s, e, rate))
}

fn snap_outward(s: Tick, e: Tick, rate: FrameRate) -> TimeRange {
    let s = rate.snap(s);
    let mut e2 = rate.snap(e);
    if e2 < e || e2 <= s {
        e2 += rate.frame_duration();
    }
    TimeRange::from_bounds(s, e2)
}

/// The words a cut of `range` on the tracks `cut` (audio track indices) takes away: those whose
/// middle lies in the range – of every source on those tracks, picked or not. (A word whose
/// middle is outside keeps its place in the list, shortened.)
pub fn words_cut(words: &[SeqWord], range: TimeRange, cut: impl Fn(usize) -> bool) -> Vec<usize> {
    (0..words.len()).filter(|&i| cut(words[i].track) && range.contains(words[i].mid())).collect()
}

/// Paragraphs (Text panel segments): runs of words split where the speaker changes or at a pause
/// of at least `gap`.
pub fn paragraphs(words: &[SeqWord], gap: Tick) -> Vec<std::ops::Range<usize>> {
    let mut out = Vec::new();
    let mut a = 0;
    for i in 1..=words.len() {
        if i == words.len() || words[i].speaker != words[i - 1].speaker || words[i].start - words[i - 1].end >= gap {
            if a < i {
                out.push(a..i);
            }
            a = i;
        }
    }
    out
}

/// Matches of `query` (one or more words, case and punctuation ignored; the last query word may be
/// a prefix) as word index ranges.
pub fn search(words: &[SeqWord], query: &str) -> Vec<std::ops::Range<usize>> {
    let q: Vec<String> = query.split_whitespace().map(filmcraft_project::transcript::normalize_word).filter(|s| !s.is_empty()).collect();
    if q.is_empty() {
        return Vec::new();
    }
    let norm: Vec<String> = words.iter().map(SeqWord::normalized).collect();
    let m = q.len();
    // The leading query words must match whole words; the last may be a prefix. Find every
    // occurrence of the leading words in one pass (KMP: a mismatch never restarts the query).
    let (lead, last) = (&q[..m - 1], &q[m - 1]);
    let mut fail = vec![0usize; lead.len()];
    for i in 1..lead.len() {
        let mut k = fail[i - 1];
        while k > 0 && lead[i] != lead[k] {
            k = fail[k - 1];
        }
        fail[i] = k + usize::from(lead[i] == lead[k]);
    }
    let mut starts = Vec::new();
    if lead.is_empty() {
        starts.extend(0..norm.len());
    } else {
        let mut k = 0;
        for (j, w) in norm.iter().enumerate() {
            while k > 0 && *w != lead[k] {
                k = fail[k - 1];
            }
            k += usize::from(*w == lead[k]);
            if k == lead.len() {
                starts.push(j + 1 - k);
                k = fail[k - 1];
            }
        }
    }
    starts.into_iter().filter(|&i| norm.get(i + m - 1).is_some_and(|w| w.starts_with(last.as_str()))).map(|i| i..i + m).collect()
}

/// Timeline range of words `a..=b`, snapped outward to frames (with words of several sources in
/// between, to the latest end among them).
pub fn word_range(words: &[SeqWord], a: usize, b: usize, rate: FrameRate) -> Option<TimeRange> {
    let (a, b) = (a.min(b), a.max(b));
    words.get(b)?;
    selection_range(words, &(a..=b).collect::<Vec<_>>(), rate)
}

/// Media range of words `a..=b` of a clip transcript, snapped outward to the media's frames (for
/// Source-monitor In/Out from a text selection).
pub fn media_word_range(t: &Transcript, a: usize, b: usize, rate: FrameRate) -> Option<TimeRange> {
    let (a, b) = (a.min(b), a.max(b));
    let (s, e) = (t.words.get(a)?.start, t.words.get(b)?.end);
    let s = rate.snap(s);
    let mut e2 = rate.snap(e);
    if e2 < e || e2 <= s {
        e2 += rate.frame_duration();
    }
    Some(TimeRange::from_bounds(s, e2))
}

/// Pauses of at least `min` where none of `words` is spoken (between consecutive words; with words
/// of several sources, where all of them are silent), as the ranges to remove: each keeps `keep` of
/// silence next to both words and is snapped inward to frames (pauses shorter than one frame after
/// that are skipped).
pub fn find_pauses(words: &[SeqWord], min: Tick, keep: Tick, rate: FrameRate) -> Vec<TimeRange> {
    let mut out = Vec::new();
    // (the latest end so far: a long word of another source can span the words after it)
    let mut spoken_to: Option<Tick> = None;
    for w in words {
        if let Some(a) = spoken_to {
            push_pause(&mut out, a, w.start, min, keep, rate);
        }
        spoken_to = Some(spoken_to.map_or(w.end, |a| a.max(w.end)));
    }
    out
}

/// The silence `a..b` as a range to remove, if it is at least `min` long (see [`find_pauses`]).
fn push_pause(out: &mut Vec<TimeRange>, a: Tick, b: Tick, min: Tick, keep: Tick, rate: FrameRate) {
    if b - a < min || b <= a {
        return;
    }
    let s = a + keep;
    let e = b - keep;
    let mut s2 = rate.snap(s);
    if s2 < s {
        s2 += rate.frame_duration();
    }
    let e2 = rate.snap(e);
    if e2 > s2 {
        out.push(TimeRange::from_bounds(s2, e2));
    }
}

/// The pause `gap` of one source (between two of its words) as ranges to remove, where `others` –
/// words of any other source – are silent too: the gap is split around their words, and each
/// silence of at least `min` is removed as [`find_pauses`] does (keeping `keep` next to the words on
/// both sides). Removing a pause never cuts into another source's word.
pub fn pause_without<'a>(gap: TimeRange, others: impl IntoIterator<Item = &'a SeqWord>, min: Tick, keep: Tick, rate: FrameRate) -> Vec<TimeRange> {
    let mut spoken: Vec<(Tick, Tick)> = others.into_iter().filter(|w| w.end > gap.start && w.start < gap.end()).map(|w| (w.start, w.end.max(w.start))).collect();
    spoken.sort_unstable();
    let mut out = Vec::new();
    let mut a = gap.start;
    for (s, e) in spoken {
        if s > a {
            push_pause(&mut out, a, s.min(gap.end()), min, keep, rate);
        }
        a = a.max(e);
    }
    if gap.end() > a {
        push_pause(&mut out, a, gap.end(), min, keep, rate);
    }
    out
}

/// The default filler words and phrases (configurable in preferences and per command).
pub const DEFAULT_FILLERS: &[&str] = &["um", "uh", "umm", "uhm", "erm", "er", "ah", "hmm", "mm", "mhm"];

/// Filler words: word index ranges matching one of `fillers` (each a word or a phrase such as
/// "you know"; case and punctuation ignored).
pub fn find_fillers(words: &[SeqWord], fillers: &[String]) -> Vec<std::ops::Range<usize>> {
    let norm: Vec<String> = words.iter().map(SeqWord::normalized).collect();
    let mut phrases: Vec<Vec<String>> = fillers
        .iter()
        .map(|f| f.split_whitespace().map(filmcraft_project::transcript::normalize_word).filter(|s| !s.is_empty()).collect::<Vec<_>>())
        .filter(|p| !p.is_empty())
        .collect();
    // longest phrases first, so "you know" wins over a lone "you"
    phrases.sort_by_key(|p| std::cmp::Reverse(p.len()));
    let mut out = Vec::new();
    let mut i = 0;
    while i < norm.len() {
        let hit = phrases.iter().find(|p| i + p.len() <= norm.len() && p.iter().enumerate().all(|(k, w)| norm[i + k] == *w));
        match hit {
            Some(p) => {
                out.push(i..i + p.len());
                i += p.len();
            }
            None => i += 1,
        }
    }
    out
}

/// Timeline ranges removing the filler words `hits`: each word range snapped to the nearest frames
/// (never into the neighbouring words' frames).
pub fn filler_ranges(words: &[SeqWord], hits: &[std::ops::Range<usize>], rate: FrameRate) -> Vec<TimeRange> {
    hits.iter().filter_map(|h| filler_range(words, h, rate)).collect()
}

/// The words of `words` grouped by source ([`SeqWord::source`]: track, item, sound), each group in
/// time order – what one speaker or microphone says, without the words of the others in between.
pub fn by_source(words: &[SeqWord]) -> Vec<Vec<usize>> {
    let mut groups: Vec<Vec<usize>> = Vec::new();
    let mut at: std::collections::HashMap<(TrackId, ItemId, &Sound), usize> = std::collections::HashMap::new();
    for (i, w) in words.iter().enumerate() {
        let g = *at.entry(w.source()).or_insert_with(|| {
            groups.push(Vec::new());
            groups.len() - 1
        });
        groups[g].push(i);
    }
    groups
}

/// Filler words of the sources `shown` picks, as the timeline ranges that remove them: a phrase is
/// matched within one source (never across two speakers' words), each range is snapped as
/// [`filler_ranges`] does against the neighbouring words of its source, and a filler is left alone
/// when its range would cut into a word of any other source that is not removed with it – the other
/// speaker talks over it (the same word heard on two tracks goes with it). Ranges in time order,
/// each once.
pub fn source_filler_ranges(words: &[SeqWord], fillers: &[String], shown: impl Fn(&SeqWord) -> bool, rate: FrameRate) -> Vec<TimeRange> {
    let mut found: Vec<(TimeRange, Vec<usize>)> = Vec::new();
    for group in by_source(words) {
        if !group.first().is_some_and(|&i| shown(&words[i])) {
            continue;
        }
        let own: Vec<SeqWord> = group.iter().map(|&i| words[i].clone()).collect();
        let hits = find_fillers(&own, fillers);
        for h in hits {
            if let Some(r) = filler_range(&own, &h, rate) {
                found.push((r, h.map(|k| group[k]).collect()));
            }
        }
    }
    // the words that go: the fillers, and the same words heard through another clip (same item, sound, index)
    let gone: std::collections::HashSet<(ItemId, &Sound, usize)> =
        found.iter().flat_map(|(_, h)| h.iter()).map(|&i| (words[i].item, &words[i].sound, words[i].index)).collect();
    let mut out: Vec<TimeRange> = found
        .into_iter()
        .filter(|(r, _)| !words.iter().any(|w| w.end > r.start && w.start < r.end() && !gone.contains(&(w.item, &w.sound, w.index))))
        .map(|(r, _)| r)
        .collect();
    out.sort_by_key(|r| (r.start, r.duration));
    out.dedup();
    out
}

/// One filler hit's range (see [`filler_ranges`]).
fn filler_range(words: &[SeqWord], h: &std::ops::Range<usize>, rate: FrameRate) -> Option<TimeRange> {
    let (a, b) = (h.start, h.end - 1);
    let mut s = rate.snap_nearest(words[a].start);
    let mut e = rate.snap_nearest(words[b].end);
    if a > 0 && s < words[a - 1].end {
        s = rate.snap(words[a - 1].end) + rate.frame_duration();
    }
    if let Some(n) = words.get(b + 1)
        && e > n.start
    {
        e = rate.snap(n.start);
    }
    (e > s).then(|| TimeRange::from_bounds(s, e))
}

/// Sort and merge ranges (overlapping or touching).
pub fn merge_ranges(mut r: Vec<TimeRange>) -> Vec<TimeRange> {
    r.sort_by_key(|x| x.start);
    let mut out: Vec<TimeRange> = Vec::new();
    for x in r {
        match out.last_mut() {
            Some(l) if x.start <= l.end() => *l = TimeRange::from_bounds(l.start, l.end().max(x.end())),
            _ => out.push(x),
        }
    }
    out
}

/// Ripple-delete every range on every unlocked track (and sync-locked caption tracks), right to
/// left so earlier ranges keep their positions. Returns the total time removed.
pub fn ripple_delete_ranges(seq: &mut Sequence, ranges: Vec<TimeRange>, ctx: &mut EditCtx) -> Tick {
    let tracks: Vec<TrackId> = seq.all_tracks().filter(|t| !t.locked).map(|t| t.id).collect();
    let mut total = Tick::ZERO;
    for r in merge_ranges(ranges).into_iter().rev() {
        if r.duration <= Tick::ZERO {
            continue;
        }
        crate::extract(seq, &tracks, r, ctx);
        total += r.duration;
    }
    total
}

/// Rules for Create Captions from a transcript (Premiere's dialog defaults).
#[derive(Clone, Debug, PartialEq)]
pub struct CaptionRules {
    /// Maximum characters per line.
    pub max_chars: usize,
    /// Lines per caption (1 = single, 2 = double).
    pub lines: usize,
    /// Minimum caption duration; a short caption is extended into the silence after it, never
    /// over the next one.
    pub min_duration: Tick,
    /// Longest caption.
    pub max_duration: Tick,
    /// Frames left empty between consecutive captions.
    pub gap_frames: i64,
    /// A pause at least this long starts a new caption.
    pub break_pause: Tick,
}

impl Default for CaptionRules {
    fn default() -> Self {
        Self {
            max_chars: 42,
            lines: 2,
            min_duration: Tick(TICKS_PER_SECOND),
            max_duration: Tick(7 * TICKS_PER_SECOND),
            gap_frames: 0,
            break_pause: Tick(TICKS_PER_SECOND),
        }
    }
}

/// A caption block made from words.
#[derive(Clone, Debug, PartialEq)]
pub struct CaptionBlock {
    pub start: Tick,
    pub end: Tick,
    /// Lines joined by `\n`.
    pub text: String,
    pub speaker: Option<String>,
    /// The word index range it shows.
    pub words: std::ops::Range<usize>,
}

/// Lay words out as caption blocks: words fill lines of at most `max_chars` (a longer single word
/// gets a line of its own) and blocks of `lines` lines; a new block starts at a speaker change,
/// at a pause of `break_pause`, after `max_duration`, or after sentence-ending punctuation once the
/// block is past half full. Times are snapped to frames, blocks never overlap and keep
/// `gap_frames` between them.
pub fn caption_blocks(words: &[SeqWord], rules: &CaptionRules, rate: FrameRate) -> Vec<CaptionBlock> {
    let max_chars = rules.max_chars.max(1);
    let max_lines = rules.lines.max(1);
    let cap_chars = max_chars * max_lines;
    let mut groups: Vec<std::ops::Range<usize>> = Vec::new();
    let mut a = 0;
    let mut lines: Vec<usize> = vec![0];
    for i in 0..words.len() {
        let w = &words[i];
        let len = w.text.chars().count();
        if i > a {
            let prev = &words[i - 1];
            let cur = *lines.last().unwrap_or(&0);
            let fits_line = cur + 1 + len <= max_chars;
            let fits = fits_line || lines.len() < max_lines;
            let used: usize = lines.iter().sum::<usize>() + lines.len() - 1;
            let sentence_end = prev.text.ends_with(['.', '?', '!']) && used * 2 >= cap_chars;
            let brk =
                !fits || w.speaker != prev.speaker || w.start - prev.end >= rules.break_pause || w.end - words[a].start > rules.max_duration || sentence_end;
            if brk {
                groups.push(a..i);
                a = i;
                lines = vec![len];
                continue;
            }
            if fits_line {
                if let Some(l) = lines.last_mut() {
                    *l += 1 + len;
                }
            } else {
                lines.push(len);
            }
        } else {
            lines = vec![len];
        }
    }
    if a < words.len() {
        groups.push(a..words.len());
    }
    // text, frame-snapped times
    let fd = rate.frame_duration();
    let gap = Tick(fd.0 * rules.gap_frames.max(0));
    let mut out: Vec<CaptionBlock> = Vec::new();
    for g in groups {
        let mut text_lines: Vec<String> = vec![String::new()];
        for w in &words[g.clone()] {
            let Some(l) = text_lines.last_mut() else { break };
            if l.is_empty() {
                l.push_str(&w.text);
            } else if l.chars().count() + 1 + w.text.chars().count() <= max_chars {
                l.push(' ');
                l.push_str(&w.text);
            } else {
                text_lines.push(w.text.clone());
            }
        }
        let start = rate.snap(words[g.start].start);
        let mut end = rate.snap(words[g.end - 1].end);
        if end < words[g.end - 1].end {
            end += fd;
        }
        out.push(CaptionBlock { start, end: end.max(start + fd), text: text_lines.join("\n"), speaker: words[g.start].speaker.clone(), words: g });
    }
    // no overlaps, minimum duration (into the silence after a block, never over the next one)
    for i in 0..out.len() {
        if i > 0 {
            let min_start = out[i - 1].end + gap;
            if out[i].start < min_start {
                out[i].start = min_start;
                out[i].end = out[i].end.max(min_start + fd);
            }
        }
        let next = out.get(i + 1).map(|n| n.start);
        let b = &mut out[i];
        if b.end - b.start < rules.min_duration {
            let want = b.start + rules.min_duration;
            let mut e = rate.snap(want);
            if e < want {
                e += fd;
            }
            b.end = e;
        }
        if let Some(n) = next {
            b.end = b.end.min(n - gap).max(b.start + fd);
        }
    }
    out
}

/// Caption blocks as captions (ids from `ctx`).
pub fn blocks_to_captions(blocks: &[CaptionBlock], ctx: &mut EditCtx) -> Vec<Caption> {
    blocks
        .iter()
        .map(|b| Caption {
            id: ClipId(ctx.alloc()),
            start: b.start,
            duration: b.end - b.start,
            text: b.text.clone(),
            speaker: b.speaker.clone(),
            cue_id: None,
            settings: String::new(),
        })
        .collect()
}

#[cfg(test)]
mod tests;
