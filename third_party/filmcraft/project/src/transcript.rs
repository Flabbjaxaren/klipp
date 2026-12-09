//! Transcripts of media clips (Text panel ▸ Transcript).
//!
//! A [`Transcript`] belongs to one media item (`Project::transcripts`, keyed by the item id) and
//! lists the spoken [`Word`]s with their **media-time** bounds, so it stays valid however the clip
//! is trimmed, moved or reused: the sequence transcript is derived from the clip transcripts by
//! mapping each word through the track items that show it (`filmcraft_edit::transcript`).
//!
//! Speakers are numbered per transcript (`Word::speaker` indexes [`Transcript::speakers`]); the
//! Text panel shows and renames them by name, so two clips whose speakers share a name read as one
//! speaker in the sequence transcript.
//!
//! **Sounds** (Klipp): one media file can hold several sounds – audio streams (a camera's second
//! microphone), or channels of a stream that clips play apart – and clips of one item that play
//! different sounds speak different words. A transcript can name the [`Sound`] it was heard in
//! ([`Project::set_transcript`]); [`Project::transcript_for`] gives a clip the transcript of the
//! sound it plays. An item whose sounds are not told apart (every project made before, and a
//! transcript stored without a sound) has its one transcript read for every clip, as before. The
//! sounds are kept in [`Project::transcript_sounds`], a field older files don't have: they load
//! unchanged, and older builds reading a newer file see each item's main transcript.

use std::sync::Arc;

use filmcraft_time::{Tick, TimeRange};
use serde::{Deserialize, Serialize};

use crate::{ItemId, Project, TrackItem};

/// A sound of a media item: one of its audio streams (0 = the primary one) and the channels of it
/// that a clip plays (empty = the stream as a clip plays it by default) – `TrackItem::audio_stream`
/// and `TrackItem::source_channels`.
#[derive(Clone, Debug, Default, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(default)]
pub struct Sound {
    #[serde(skip_serializing_if = "is_zero")]
    pub stream: usize,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub channels: Vec<u16>,
}

fn is_zero(v: &usize) -> bool {
    *v == 0
}

impl Sound {
    pub fn new(stream: usize, channels: Vec<u16>) -> Self {
        Self { stream, channels }
    }

    /// The sound a clip plays.
    pub fn of_clip(clip: &TrackItem) -> Self {
        Self { stream: clip.audio_stream, channels: clip.source_channels.clone() }
    }

    /// The primary stream as clips play it by default.
    pub fn is_default(&self) -> bool {
        self.stream == 0 && self.channels.is_empty()
    }
}

/// A transcript of one of an item's sounds.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct SoundTranscript {
    pub sound: Sound,
    pub transcript: Arc<Transcript>,
}

/// How an item's transcripts are told apart by sound (`Project::transcript_sounds`).
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct TranscriptSounds {
    /// The sound the item's transcript in `Project::transcripts` was heard in.
    pub main: Sound,
    /// Transcripts of the item's other sounds (never `main`, each sound once).
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub others: Vec<SoundTranscript>,
}

impl Project {
    /// The transcript a clip of `item` that plays `sound` reads: the one heard in that sound; for an
    /// item whose sounds are not told apart, its one transcript, whatever the clip plays.
    pub fn transcript_for(&self, item: ItemId, sound: &Sound) -> Option<&Arc<Transcript>> {
        match self.transcript_sounds.get(&item) {
            None => self.transcripts.get(&item),
            Some(s) if s.main == *sound => self.transcripts.get(&item),
            Some(s) => s.others.iter().find(|o| o.sound == *sound).map(|o| &o.transcript),
        }
    }

    /// Store `t` as the transcript of `item`'s `sound`, replacing the one of the same sound. Without
    /// a sound it is the item's transcript for every clip: the item's other sounds' transcripts go.
    /// The first transcript stored with a sound for an item that has one without takes that one as
    /// the primary stream's (what every transcript made before sounds were told apart listened to).
    pub fn set_transcript(&mut self, item: ItemId, sound: Option<Sound>, t: Arc<Transcript>) {
        let Some(sound) = sound else {
            self.transcript_sounds.remove(&item);
            self.transcripts.insert(item, t);
            return;
        };
        let main_free = !self.transcripts.contains_key(&item);
        let s = self.transcript_sounds.entry(item).or_insert_with(|| TranscriptSounds {
            main: if main_free { sound.clone() } else { Sound::default() },
            others: Vec::new(),
        });
        if s.main == sound {
            self.transcripts.insert(item, t);
        } else if let Some(o) = s.others.iter_mut().find(|o| o.sound == sound) {
            o.transcript = t;
        } else {
            s.others.push(SoundTranscript { sound, transcript: t });
            s.others.sort_by(|a, b| a.sound.cmp(&b.sound));
        }
    }

    /// Remove `item`'s transcripts: of one sound, or (None) all of them. Returns how many went.
    pub fn remove_transcripts(&mut self, item: ItemId, sound: Option<&Sound>) -> usize {
        let Some(sound) = sound else {
            let n = usize::from(self.transcripts.remove(&item).is_some());
            return n + self.transcript_sounds.remove(&item).map_or(0, |s| s.others.len());
        };
        if !self.transcripts.contains_key(&item) && !self.transcript_sounds.contains_key(&item) {
            return 0;
        }
        // (an item whose sounds were not told apart: its transcript is the primary stream's from now on)
        let s = self.transcript_sounds.entry(item).or_default();
        let n = if s.main == *sound {
            usize::from(self.transcripts.remove(&item).is_some())
        } else {
            let before = s.others.len();
            s.others.retain(|o| o.sound != *sound);
            before - s.others.len()
        };
        // an item left without transcripts needs no sounds told apart
        if !self.transcripts.contains_key(&item) && self.transcript_sounds.get(&item).is_some_and(|s| s.others.is_empty()) {
            self.transcript_sounds.remove(&item);
        }
        n
    }

    /// Every transcript with its item and sound (None: not told apart), the main ones first.
    pub fn all_transcripts(&self) -> impl Iterator<Item = (ItemId, Option<&Sound>, &Arc<Transcript>)> + '_ {
        let main = self.transcripts.iter().map(|(i, t)| (*i, self.transcript_sounds.get(i).map(|s| &s.main), t));
        let others = self.transcript_sounds.iter().flat_map(|(i, s)| s.others.iter().map(move |o| (*i, Some(&o.sound), &o.transcript)));
        main.chain(others)
    }

    /// Whether the project has any transcript.
    pub fn has_transcripts(&self) -> bool {
        !self.transcripts.is_empty() || self.transcript_sounds.values().any(|s| !s.others.is_empty())
    }

    /// Change every transcript (copy-on-write: the undo history keeps the old ones).
    pub fn transcripts_mut(&mut self, mut f: impl FnMut(ItemId, &mut Transcript)) {
        for (i, t) in self.transcripts.iter_mut() {
            f(*i, Arc::make_mut(t));
        }
        for (i, s) in self.transcript_sounds.iter_mut() {
            for o in &mut s.others {
                f(*i, Arc::make_mut(&mut o.transcript));
            }
        }
    }
}

/// One transcribed word.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Word {
    /// The word as written, with attached punctuation (`"Hello,"`). No surrounding spaces.
    pub text: String,
    /// Media time of the word's first sample.
    pub start: Tick,
    /// Media time just after the word (exclusive).
    pub end: Tick,
    /// Index into [`Transcript::speakers`].
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub speaker: Option<u32>,
    /// Recogniser confidence 0..1 (1 for hand-made or corrected words).
    #[serde(default = "one", skip_serializing_if = "is_one")]
    pub confidence: f32,
}

fn one() -> f32 {
    1.0
}
fn is_one(v: &f32) -> bool {
    *v == 1.0
}

impl Word {
    pub fn new(text: impl Into<String>, start: Tick, end: Tick) -> Self {
        Self { text: text.into(), start, end, speaker: None, confidence: 1.0 }
    }
    pub fn range(&self) -> TimeRange {
        TimeRange::from_bounds(self.start, self.end.max(self.start))
    }
    /// Lower-case text without leading/trailing punctuation (`"Um,"` → `"um"`), for search and
    /// filler-word matching.
    pub fn normalized(&self) -> String {
        normalize_word(&self.text)
    }
}

/// Lower-case `s` and trim punctuation and symbols from both ends (apostrophes inside a word stay:
/// `"Don't!"` → `"don't"`).
pub fn normalize_word(s: &str) -> String {
    s.trim_matches(|c: char| !c.is_alphanumeric()).to_lowercase()
}

/// A speaker label.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Speaker {
    pub name: String,
}

/// Longest speaker name [`Transcript::speaker_name`] hands out, in bytes.
pub const MAX_SPEAKER_NAME_BYTES: usize = 256;

/// Distinct speakers one transcript can label; [`Transcript::normalize`] drops larger indices.
pub const MAX_SPEAKERS: u32 = 1024;

/// The transcript of one media item.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Transcript {
    /// ISO 639-1 code of the spoken language (`"en"`).
    pub language: String,
    /// What produced it: a model id (`"whisper-base"`), `"imported"` or `"manual"`.
    pub source: String,
    pub speakers: Vec<Speaker>,
    /// Words in time order, non-overlapping.
    pub words: Vec<Word>,
}

impl Transcript {
    /// The speaker name of `word` (`"Speaker 2"` when the label list is short; `None` when the word
    /// has no speaker).
    ///
    /// The name is cut to [`MAX_SPEAKER_NAME_BYTES`]: every word of a derived transcript carries a
    /// copy, so one huge stored name must not be copied into thousands of words.
    pub fn speaker_name(&self, word: &Word) -> Option<String> {
        let i = word.speaker? as usize;
        Some(match self.speakers.get(i) {
            Some(s) => {
                let end = (0..=MAX_SPEAKER_NAME_BYTES.min(s.name.len())).rev().find(|&e| s.name.is_char_boundary(e)).unwrap_or(0);
                s.name[..end].to_string()
            }
            None => format!("Speaker {}", i + 1),
        })
    }

    /// The text of all words joined by spaces.
    pub fn text(&self) -> String {
        self.words.iter().map(|w| w.text.as_str()).collect::<Vec<_>>().join(" ")
    }

    /// Indices of the words overlapping the media range.
    pub fn words_in(&self, r: TimeRange) -> std::ops::Range<usize> {
        let a = self.words.partition_point(|w| w.end <= r.start);
        let b = self.words.partition_point(|w| w.start < r.end());
        a..b.max(a)
    }

    /// Sort words by time and make the transcript well formed: empty words dropped, `end >= start`,
    /// no overlaps (a word ends at the next one's start at the latest), speaker indices in range
    /// (missing labels are added as "Speaker N").
    pub fn normalize(&mut self) {
        self.words.retain(|w| !w.text.trim().is_empty());
        for w in &mut self.words {
            w.text = w.text.trim().to_string();
            if w.end < w.start {
                w.end = w.start;
            }
            w.confidence = w.confidence.clamp(0.0, 1.0);
        }
        self.words.sort_by_key(|w| (w.start, w.end));
        for i in 1..self.words.len() {
            let s = self.words[i].start;
            if self.words[i - 1].end > s {
                self.words[i - 1].end = s.max(self.words[i - 1].start);
            }
        }
        // The largest index sizes the label table, so a single hostile word must not make it
        // allocate billions of labels: indices past the ceiling lose their speaker.
        for w in &mut self.words {
            if w.speaker.is_some_and(|s| s >= MAX_SPEAKERS) {
                w.speaker = None;
            }
        }
        let max = self.words.iter().filter_map(|w| w.speaker).max();
        if let Some(m) = max {
            while self.speakers.len() <= m as usize {
                let n = self.speakers.len() + 1;
                self.speakers.push(Speaker { name: format!("Speaker {n}") });
            }
        }
    }

    /// Validate the invariants [`Transcript::normalize`] establishes.
    pub fn check(&self) -> Result<(), String> {
        for (i, w) in self.words.iter().enumerate() {
            if w.end < w.start {
                return Err(format!("word {i} ({:?}) ends before it starts", w.text));
            }
            if i > 0 && self.words[i - 1].end > w.start {
                return Err(format!("word {i} ({:?}) overlaps the word before it", w.text));
            }
            if let Some(s) = w.speaker
                && s as usize >= self.speakers.len()
            {
                return Err(format!("word {i} has speaker {s}, but there are {} speakers", self.speakers.len()));
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn w(t: &str, a: i64, b: i64) -> Word {
        Word::new(t, Tick(a), Tick(b))
    }

    #[test]
    fn normalize_sorts_clamps_and_labels() {
        let mut t = Transcript { words: vec![w("b", 10, 30), w(" a ", 0, 15), w("", 40, 50), w("c", 35, 20)], ..Default::default() };
        t.words[0].speaker = Some(1);
        t.normalize();
        assert_eq!(t.words.iter().map(|w| w.text.as_str()).collect::<Vec<_>>(), ["a", "b", "c"]);
        assert_eq!(t.words[0].end, Tick(10));
        assert_eq!(t.words[2].end, Tick(35));
        assert_eq!(t.speakers.len(), 2);
        assert_eq!(t.speaker_name(&t.words[1]).as_deref(), Some("Speaker 2"));
        t.check().unwrap();
    }

    #[test]
    fn a_huge_speaker_name_is_cut_at_a_character_boundary() {
        let name = "é".repeat(MAX_SPEAKER_NAME_BYTES); // two bytes each: the cut lands on a boundary
        let mut t = Transcript { words: vec![w("a", 0, 10)], speakers: vec![Speaker { name: name.clone() }], ..Default::default() };
        t.words[0].speaker = Some(0);
        let got = t.speaker_name(&t.words[0]).unwrap();
        assert_eq!(got.len(), MAX_SPEAKER_NAME_BYTES);
        assert!(name.starts_with(&got));
        t.speakers[0].name = "Ann".into();
        assert_eq!(t.speaker_name(&t.words[0]).as_deref(), Some("Ann"));
    }

    #[test]
    fn hostile_speaker_index_does_not_size_the_label_table() {
        let mut t = Transcript { words: vec![w("a", 0, 10), w("b", 10, 20)], ..Default::default() };
        t.words[0].speaker = Some(u32::MAX);
        t.words[1].speaker = Some(MAX_SPEAKERS - 1);
        t.normalize();
        assert_eq!(t.words[0].speaker, None);
        assert_eq!(t.speakers.len(), MAX_SPEAKERS as usize);
        t.check().unwrap();
    }

    #[test]
    fn words_in_range_and_normalized() {
        let t = Transcript { words: vec![w("Um,", 0, 10), w("Don't!", 10, 20), w("go", 25, 30)], ..Default::default() };
        assert_eq!(t.words_in(TimeRange::from_bounds(Tick(5), Tick(24))), 0..2);
        assert_eq!(t.words_in(TimeRange::from_bounds(Tick(20), Tick(25))), 2..2);
        assert_eq!(t.words[0].normalized(), "um");
        assert_eq!(t.words[1].normalized(), "don't");
        assert_eq!(t.text(), "Um, Don't! go");
    }

    fn one(text: &str) -> Arc<Transcript> {
        Arc::new(Transcript { words: vec![w(text, 0, 10)], ..Default::default() })
    }

    fn heard(p: &Project, item: ItemId, sound: &Sound) -> Option<String> {
        p.transcript_for(item, sound).map(|t| t.words[0].text.clone())
    }

    /// Klipp (A15-F27): two clips of one file that play two of its streams read their own words; an item whose sounds
    /// are not told apart reads its one transcript for every clip.
    #[test]
    fn sounds_of_one_item_keep_their_own_transcripts() {
        let mut p = Project::new("t");
        let item = ItemId(7);
        let (s0, s1, s2) = (Sound::default(), Sound::new(1, vec![]), Sound::new(2, vec![]));
        let left = Sound::new(0, vec![0]);
        // not told apart: one transcript, read whatever the clip plays
        p.set_transcript(item, None, one("all"));
        assert!(p.transcript_sounds.is_empty());
        for s in [&s0, &s1, &left] {
            assert_eq!(heard(&p, item, s).as_deref(), Some("all"));
        }
        // a second stream's transcript: the older one becomes the first stream's
        p.set_transcript(item, Some(s1.clone()), one("lav"));
        assert_eq!(heard(&p, item, &s0).as_deref(), Some("all"));
        assert_eq!(heard(&p, item, &s1).as_deref(), Some("lav"));
        assert_eq!(heard(&p, item, &s2), None, "a sound nobody listened to has no words");
        assert_eq!(heard(&p, item, &left), None, "nor has one channel of the first stream");
        p.set_transcript(item, Some(s0.clone()), one("camera"));
        p.set_transcript(item, Some(left.clone()), one("left"));
        p.set_transcript(item, Some(s1.clone()), one("lav 2"));
        assert_eq!((heard(&p, item, &s0), heard(&p, item, &s1), heard(&p, item, &left)), (Some("camera".into()), Some("lav 2".into()), Some("left".into())));
        assert_eq!(p.all_transcripts().count(), 3);
        assert_eq!(p.transcript_sounds[&item].others.len(), 2, "each sound once");
        // removing one sound leaves the others
        assert_eq!(p.remove_transcripts(item, Some(&s1)), 1);
        assert_eq!(heard(&p, item, &s1), None);
        assert_eq!(heard(&p, item, &s0).as_deref(), Some("camera"));
        // without a sound: the item's one transcript again, for every clip
        p.set_transcript(item, None, one("whole"));
        assert_eq!(heard(&p, item, &left).as_deref(), Some("whole"));
        assert!(p.transcript_sounds.is_empty());
        assert_eq!(p.remove_transcripts(item, None), 1);
        assert!(!p.has_transcripts());
        // a sound stored first is the item's main transcript (an older build reads it for every clip)
        p.set_transcript(item, Some(s2.clone()), one("third"));
        assert_eq!(p.transcripts[&item].words[0].text, "third");
        assert_eq!(heard(&p, item, &s0), None);
        assert_eq!(p.remove_transcripts(item, Some(&s2)), 1);
        assert!(!p.has_transcripts() && p.transcript_sounds.is_empty());
        assert_eq!(p.remove_transcripts(ItemId(99), Some(&s1)), 0);
        assert!(p.transcript_sounds.is_empty(), "nothing made for an item without transcripts");
    }

    /// A project file from before sounds were told apart has no `transcript_sounds`, and a file without sounds is
    /// written exactly as before; the sounds survive a save and a load.
    #[test]
    fn sounds_are_kept_in_the_file_and_old_files_load() {
        let mut p = Project::new("t");
        p.set_transcript(ItemId(3), None, one("old"));
        let old = serde_json::to_value(&p).unwrap();
        assert!(old.get("transcript_sounds").is_none(), "{old}");
        let back: Project = serde_json::from_value(old.clone()).unwrap();
        assert_eq!(back.transcript_for(ItemId(3), &Sound::new(1, vec![1])).unwrap().words[0].text, "old");
        p.set_transcript(ItemId(3), Some(Sound::new(1, vec![0, 1])), one("lav"));
        let new = serde_json::to_value(&p).unwrap();
        assert_eq!(new["transcript_sounds"]["3"]["others"][0]["sound"], serde_json::json!({"stream": 1, "channels": [0, 1]}), "{new}");
        let back: Project = serde_json::from_value(new).unwrap();
        assert_eq!(back, p);
        assert_eq!(back.transcript_for(ItemId(3), &Sound::new(1, vec![0, 1])).unwrap().words[0].text, "lav");
        assert!(back.max_id() >= 3);
    }
}
