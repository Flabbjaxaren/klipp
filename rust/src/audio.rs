//! Audio for Klipp's own playback: the clips' audio effects (the engine's effect instances → filmcraft-audio-dsp)
//! as a chain that Media3's audio processor runs, and loudness measurement (BS.1770) of a mixed WAV file.

use filmcraft_audio_dsp::AudioEffect;
use filmcraft_engine::project::{EffectInstance, ParamValue};
use filmcraft_engine::render::audio_fx;
use filmcraft_engine::time::Tick;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

/// The effects on an audio clip, in rack order. Created on the UI thread (from the session), run on the audio thread.
pub struct FxChain {
    /// (the effect's index in the clip's rack, copy of the instance)
    insts: Vec<(usize, EffectInstance)>,
    /// One slot per instance (None = the effect couldn't be built and is skipped), so the indices line up.
    dsp: Vec<Option<Box<dyn AudioEffect>>>,
    rate: u32,
    planar: [Vec<f32>; 2],
    /// Per slot: the effect learns from the signal and hasn't heard any yet (after a build, rate change or reset).
    cold: Vec<bool>,
    warm_buf: [Vec<f32>; 2],
    /// A continuous chain (F68: one chain for a clip's or a track's whole audio, never reset between pieces): an effect
    /// that learns warms up on a fixed number of first frames instead of the first call's block, so the output doesn't
    /// depend on how the audio is cut into calls. Per slot: the hold of a learning effect (None for the others).
    continuous: bool,
    held: Vec<Option<Hold>>,
}

/// Frames a learning effect collects in a continuous chain before its warm-up: the warm-up is made of exactly these,
/// whatever the calls' block sizes – at the cost of this much more latency for the slot.
pub const LEARN_FRAMES: usize = 2048;

/// A learning effect's input delayed by [`LEARN_FRAMES`]: the first frames are collected, the effect warmed up with them
/// (repeated for [`WARM_S`]) and only then fed – from the first frame on, delayed. Its first output frames are silence.
struct Hold {
    t: usize,
    first: [Vec<f32>; 2],
    ring: [Vec<f32>; 2],
    at: usize,
    warmed: bool,
}

impl Hold {
    fn new() -> Self {
        Hold { t: 0, first: [Vec::new(), Vec::new()], ring: [vec![0.0; LEARN_FRAMES], vec![0.0; LEARN_FRAMES]], at: 0, warmed: false }
    }

    /// `chans` (n frames) through the hold and the effect, in place.
    fn run(&mut self, d: &mut dyn AudioEffect, chans: &mut [&mut [f32]; 2], rate: u32, warm_buf: &mut [Vec<f32>; 2]) {
        let n = chans[0].len();
        let before = self.t;
        for f in 0..n {
            for c in 0..2 {
                let x = chans[c][f];
                if before + f < LEARN_FRAMES {
                    self.first[c].push(x);
                }
                chans[c][f] = self.ring[c][self.at];
                self.ring[c][self.at] = x;
            }
            self.at = (self.at + 1) % LEARN_FRAMES;
        }
        self.t += n;
        // output frames before LEARN_FRAMES are before the input's start: silence, not fed to the effect
        let s = n.min(LEARN_FRAMES.saturating_sub(before));
        for c in chans.iter_mut() {
            c[..s].fill(0.0);
        }
        if s == n {
            return;
        }
        if !self.warmed {
            self.warmed = true;
            let [wa, wb] = warm_buf;
            let mut fed = 0usize;
            while (fed as f32) < WARM_S * rate as f32 {
                wa.clear();
                wa.extend_from_slice(&self.first[0]);
                wb.clear();
                wb.extend_from_slice(&self.first[1]);
                d.process(&mut [&mut wa[..], &mut wb[..]]);
                fed += LEARN_FRAMES;
            }
        }
        let [a, b] = chans;
        d.process(&mut [&mut a[s..], &mut b[s..]]);
    }
}

/// Effects that learn the signal before they act. The noise reduction tracks each band's noise floor by minimum
/// statistics over 1.5 s and a cold one passes everything for the first 1.7 s: playback starts every piece and every
/// seek cold (an export feeds the audio before the clip first), so a short play heard nothing. Such an effect is
/// warmed with its first block of input, repeated for [`WARM_S`], before that block is processed – the warm-up's
/// output is thrown away, and what it leaves in the effect's window falls in the latency that playback skips. A noisy
/// first block gives the true floor at once; a loud one (speech from the first sample) gives a floor that is too high,
/// which minimum statistics lowers as soon as a quieter frame comes.
fn learns(effect: &str) -> bool {
    effect == "denoise"
}

/// Seconds of warm-up for an effect that [`learns`].
const WARM_S: f32 = 1.8;

/// The clip's active audio effects that have a DSP (not the built-in ones: volume, channel volume, panning).
pub fn active_effects(effects: &[EffectInstance]) -> Vec<(usize, EffectInstance)> {
    effects
        .iter()
        .enumerate()
        .filter(|(_, e)| e.enabled && !e.def().is_some_and(|d| d.intrinsic) && audio_fx::supported(&e.effect))
        .map(|(i, e)| (i, e.clone()))
        .collect()
}

/// Sets a parameter (without keyframes) in an effect instance. false = the parameter doesn't exist.
fn set_value(inst: &mut EffectInstance, param: &str, value: f64) -> bool {
    let Some(p) = inst.params.get_mut(param) else { return false };
    p.keyframes.clear();
    p.value = match p.value {
        ParamValue::Bool(_) => ParamValue::Bool(value > 0.5),
        ParamValue::Choice(_) => ParamValue::Choice(value.max(0.0).round() as u32),
        _ => ParamValue::Float(value),
    };
    true
}

/// An effect's DSP with the instance's values. The compressor's rack is run in two parts, see [`LimiterLast`].
fn configured(inst: &EffectInstance, t: Tick, rate: u32) -> Option<Box<dyn AudioEffect>> {
    let d = audio_fx::configured(inst, t, rate)?;
    if inst.effect != "dynamics_rack" {
        return Some(d);
    }
    Some(Box::new(LimiterLast::new(d, audio_fx::configured(inst, t, rate)?)))
}

/// The dynamics rack with its limiter last. The engine's rack limits first and puts the make-up gain on afterwards, so
/// a ceiling of −26.5 dB with 19.9 dB of make-up let −6.6 dB through ("Limiter after" in the app). Two racks in a row
/// instead: gate, expander and compressor with the make-up in the first, the limiter and the output level in the second.
struct LimiterLast {
    comp: Box<dyn AudioEffect>,
    lim: Box<dyn AudioEffect>,
}

impl LimiterLast {
    fn new(mut comp: Box<dyn AudioEffect>, mut lim: Box<dyn AudioEffect>) -> Self {
        comp.set_param("lim_on", 0.0);
        comp.set_param("output", 0.0);
        for part in ["gate_on", "exp_on", "comp_on"] {
            lim.set_param(part, 0.0);
        }
        // (the levels are in place from the first sample, as in a rack made with them)
        comp.reset();
        lim.reset();
        LimiterLast { comp, lim }
    }

    fn in_limiter(id: &str) -> bool {
        id.starts_with("lim_") || id == "soft_clip" || id == "output"
    }
}

impl AudioEffect for LimiterLast {
    fn id(&self) -> &'static str {
        self.comp.id()
    }
    fn params(&self) -> &'static [filmcraft_audio_dsp::ParamSpec] {
        self.comp.params()
    }
    fn set_param(&mut self, id: &str, value: f32) -> bool {
        if Self::in_limiter(id) { self.lim.set_param(id, value) } else { self.comp.set_param(id, value) }
    }
    fn param(&self, id: &str) -> Option<f32> {
        if Self::in_limiter(id) { self.lim.param(id) } else { self.comp.param(id) }
    }
    fn reset(&mut self) {
        self.comp.reset();
        self.lim.reset();
    }
    fn process(&mut self, channels: &mut [&mut [f32]]) {
        self.comp.process(channels);
        self.lim.process(channels);
    }
    fn latency(&self) -> usize {
        self.comp.latency() + self.lim.latency()
    }
    fn transfer_db(&self, band: usize, input_db: f32) -> Option<f32> {
        self.comp.transfer_db(band, input_db).and_then(|x| self.lim.transfer_db(band, x))
    }
}

impl FxChain {
    /// From the snapshot's description: `[{"i": rack index, "id": "denoise", "on": true, "p": {param: value}}]`.
    /// Needs no session (can be created on any thread).
    pub fn from_json(v: &serde_json::Value) -> Option<Self> {
        let mut insts = Vec::new();
        for e in v.as_array()? {
            if e["on"].as_bool() == Some(false) {
                continue;
            }
            let id = e["id"].as_str()?;
            if !audio_fx::supported(id) {
                continue;
            }
            let Some(def) = filmcraft_engine::project::find_effect(id) else { continue };
            let mut inst = def.instance();
            if let Some(p) = e["p"].as_object() {
                for (k, x) in p {
                    if let (Some(prm), Some(f)) = (inst.params.get_mut(k), x.as_f64()) {
                        prm.value = match prm.value {
                            ParamValue::Bool(_) => ParamValue::Bool(f > 0.5),
                            ParamValue::Choice(_) => ParamValue::Choice(f.max(0.0).round() as u32),
                            ParamValue::Float(_) => ParamValue::Float(f),
                            ref other => other.clone(),
                        };
                    }
                }
            }
            insts.push((e["i"].as_u64().unwrap_or(0) as usize, inst));
        }
        Self::new(insts)
    }

    /// Strictly (the continuous chains, F68): every effect asked for is in the chain, or there is no chain – an unknown
    /// or unsupported effect, a slot given twice, an unknown or non-numeric parameter is an error, never skipped. (The
    /// effects that are off are left out by the caller.)
    pub fn from_json_strict(v: &serde_json::Value) -> Result<Self, String> {
        let list = v.as_array().ok_or("not a list")?;
        let mut insts = Vec::new();
        for e in list {
            let id = e["id"].as_str().ok_or_else(|| format!("no effect id: {e}"))?;
            if e["on"].as_bool() == Some(false) {
                return Err(format!("{id}: an effect that is off was asked for"));
            }
            let i = e["i"].as_u64().ok_or_else(|| format!("{id}: no slot"))? as usize;
            if insts.iter().any(|(j, _)| *j == i) {
                return Err(format!("{id}: slot {i} given twice"));
            }
            if !audio_fx::supported(id) {
                return Err(format!("{id}: not an effect that can be played"));
            }
            let def = filmcraft_engine::project::find_effect(id).ok_or_else(|| format!("{id}: unknown effect"))?;
            let mut inst = def.instance();
            if let Some(p) = e["p"].as_object() {
                for (k, x) in p {
                    let f = x.as_f64().ok_or_else(|| format!("{id}.{k}: not a number"))?;
                    let prm = inst.params.get_mut(k).ok_or_else(|| format!("{id}.{k}: unknown parameter"))?;
                    prm.value = match prm.value {
                        ParamValue::Bool(_) => ParamValue::Bool(f > 0.5),
                        ParamValue::Choice(_) => ParamValue::Choice(f.max(0.0).round() as u32),
                        ParamValue::Float(_) => ParamValue::Float(f),
                        _ => return Err(format!("{id}.{k}: not a number parameter")),
                    };
                }
            }
            insts.push((i, inst));
        }
        Self::new(insts).ok_or_else(|| "no effects".to_string())
    }

    /// How many of the chain's effects have no DSP at `rate` (configures it): a continuous chain must have none.
    pub fn missing_at(&mut self, rate: u32) -> usize {
        self.configure(rate);
        self.dsp.iter().filter(|d| d.is_none()).count()
    }

    pub fn new(insts: Vec<(usize, EffectInstance)>) -> Option<Self> {
        if insts.is_empty() {
            return None;
        }
        Some(FxChain {
            insts, dsp: Vec::new(), rate: 0, planar: [Vec::new(), Vec::new()], cold: Vec::new(), warm_buf: [Vec::new(), Vec::new()],
            continuous: false, held: Vec::new(),
        })
    }

    /// A continuous chain (see [`FxChain::continuous`]): learning effects warm up on a fixed hold, not the first block.
    pub fn continuous(mut self) -> Self {
        self.continuous = true;
        self.rate = 0;
        self
    }

    /// A parameter's value in the chain (the effect with rack index `index`), as set from the snapshot or live.
    pub fn get_param(&self, index: usize, param: &str) -> Option<f64> {
        let (_, inst) = self.insts.iter().find(|(i, _)| *i == index)?;
        match inst.params.get(param)?.value {
            ParamValue::Float(f) => Some(f),
            ParamValue::Choice(c) => Some(c as f64),
            ParamValue::Bool(b) => Some(if b { 1.0 } else { 0.0 }),
            _ => None,
        }
    }

    fn configure(&mut self, rate: u32) {
        if rate == self.rate && self.dsp.len() == self.insts.len() {
            return;
        }
        self.rate = rate;
        self.dsp = self.insts.iter().map(|(_, e)| configured(e, Tick::ZERO, rate)).collect();
        self.cold = self.insts.iter().map(|(_, e)| learns(&e.effect) && !self.continuous).collect();
        self.held = self.insts.iter().map(|(_, e)| (self.continuous && learns(&e.effect)).then(Hold::new)).collect();
    }

    /// Changes a parameter while dragging (the effect with rack index `index`). The state (filters, noise profile)
    /// is kept: a freshly configured copy provides the DSP values, which are transferred to the live effect.
    ///
    /// From JNI the same thing is done in three steps so the copy is built without the chain's lock (otherwise the audio thread waits):
    /// [`prepare_param`](Self::prepare_param) (under the lock), [`configure_inst`](Self::configure_inst) (without),
    /// [`apply_param`](Self::apply_param) (under the lock).
    pub fn set_param(&mut self, index: usize, param: &str, value: f64) -> bool {
        let Some((pos, inst, rate)) = self.prepare_param(index, param, value) else { return false };
        let fresh = Self::configure_inst(&inst, rate);
        self.apply_param(pos, index, param, value, fresh, rate)
    }

    /// Step 1 (cheap, under the lock): the slot in the chain, a copy of the instance with the new value and
    /// the sample rate the DSP is configured for (0 = not yet). None = unknown effect/parameter.
    pub fn prepare_param(&self, index: usize, param: &str, value: f64) -> Option<(usize, EffectInstance, u32)> {
        let pos = self.insts.iter().position(|(i, _)| *i == index)?;
        let mut inst = self.insts[pos].1.clone();
        if !set_value(&mut inst, param, value) {
            return None;
        }
        Some((pos, inst, self.rate))
    }

    /// Step 2 (expensive, without the lock): a freshly configured DSP with the new values.
    pub fn configure_inst(inst: &EffectInstance, rate: u32) -> Option<Box<dyn AudioEffect>> {
        if rate == 0 {
            return None;
        }
        configured(inst, Tick::ZERO, rate)
    }

    /// Step 3 (under the lock): writes the value into the instance and the DSP values from `fresh` into the live effect.
    pub fn apply_param(&mut self, pos: usize, index: usize, param: &str, value: f64, fresh: Option<Box<dyn AudioEffect>>, rate: u32) -> bool {
        if self.insts.get(pos).map(|(i, _)| *i) != Some(index) {
            return false;
        }
        if !set_value(&mut self.insts[pos].1, param, value) {
            return false;
        }
        if self.rate == 0 || pos >= self.dsp.len() {
            return true;
        }
        if rate != self.rate {
            // the rate changed while the copy was being built: reconfigure on the next processing call
            self.rate = 0;
            return true;
        }
        if let (Some(fresh), Some(live)) = (fresh, self.dsp[pos].as_mut()) {
            for spec in fresh.params() {
                if let Some(v) = fresh.param(spec.id) {
                    if live.param(spec.id) != Some(v) {
                        live.set_param(spec.id, v);
                    }
                }
            }
        }
        true
    }

    /// The first effect's DSP, configured for `rate` (the rendered chains run the engine's effects one by one).
    pub fn first_dsp(mut self, rate: u32) -> Option<Box<dyn AudioEffect>> {
        self.configure(rate);
        self.dsp.into_iter().next().flatten()
    }

    pub fn reset(&mut self) {
        for d in self.dsp.iter_mut().flatten() {
            d.reset();
        }
        for (c, (_, e)) in self.cold.iter_mut().zip(&self.insts) {
            *c = learns(&e.effect) && !self.continuous;
        }
        for h in self.held.iter_mut().flatten() {
            *h = Hold::new();
        }
    }

    pub fn latency(&self) -> usize {
        let held = self.dsp.iter().zip(&self.held).filter(|(d, h)| d.is_some() && h.is_some()).count();
        self.dsp.iter().flatten().map(|d| d.latency()).sum::<usize>() + held * LEARN_FRAMES
    }

    /// The latency (samples) at a given sample rate – playback compensates for it.
    pub fn latency_at(&mut self, rate: u32) -> usize {
        self.configure(rate);
        self.latency()
    }

    /// Processes interleaved audio (1 or 2 channels) in place. With more channels only the first two
    /// are processed; the rest pass through unchanged.
    pub fn process(&mut self, data: &mut [f32], channels: usize, rate: u32) {
        if channels == 0 || data.is_empty() {
            return;
        }
        self.configure(rate);
        let n = data.len() / channels;
        for c in &mut self.planar {
            c.resize(n, 0.0);
        }
        for f in 0..n {
            let l = data[f * channels];
            let r = if channels >= 2 { data[f * channels + 1] } else { l };
            self.planar[0][f] = l;
            self.planar[1][f] = r;
        }
        {
            let [a, b] = &mut self.planar;
            let mut chans: [&mut [f32]; 2] = [&mut a[..n], &mut b[..n]];
            for (i, d) in self.dsp.iter_mut().enumerate() {
                let Some(d) = d else { continue };
                if let Some(Some(h)) = self.held.get_mut(i) {
                    h.run(d.as_mut(), &mut chans, rate, &mut self.warm_buf);
                    continue;
                }
                if self.cold.get(i).copied().unwrap_or(false) {
                    self.cold[i] = false;
                    let [wa, wb] = &mut self.warm_buf;
                    let mut fed = 0usize;
                    while (fed as f32) < WARM_S * rate as f32 {
                        wa.clear();
                        wa.extend_from_slice(chans[0]);
                        wb.clear();
                        wb.extend_from_slice(chans[1]);
                        d.process(&mut [&mut wa[..], &mut wb[..]]);
                        fed += n;
                    }
                }
                d.process(&mut chans);
            }
        }
        for f in 0..n {
            if channels >= 2 {
                data[f * channels] = self.planar[0][f];
                data[f * channels + 1] = self.planar[1][f];
            } else {
                data[f] = (self.planar[0][f] + self.planar[1][f]) * 0.5;
            }
        }
    }
}

/// Curves for the graphical effect editors, from the engine's own DSP (the same one that is heard): `"response"` =
/// frequency response in dB at the frequencies `xs` (EQ), `"transfer"` = output level in dB for the input levels `xs` (compressor).
/// `effect` = an effect in the snapshot's form (`{"id", "p"}`).
pub fn curve(effect: &serde_json::Value, kind: &str, xs: &[f64]) -> Option<Vec<f64>> {
    let mut e = effect.clone();
    e["on"] = serde_json::Value::Bool(true);
    let chain = FxChain::from_json(&serde_json::Value::Array(vec![e]))?;
    let (_, inst) = chain.insts.first()?;
    let d = configured(inst, Tick::ZERO, 48_000)?;
    Some(match kind {
        "response" => xs.iter().map(|&f| d.response_db(f).unwrap_or(0.0)).collect(),
        "transfer" => xs.iter().map(|&x| d.transfer_db(0, x as f32).map(|v| v as f64).unwrap_or(x)).collect(),
        _ => return None,
    })
}

/// The chains Kotlin has open, by id. An unknown (already freed) id does nothing – so an
/// audio processor that happens to run after the chain was released can never reach freed memory.
fn chains() -> &'static Mutex<HashMap<u64, Arc<Mutex<FxChain>>>> {
    static C: OnceLock<Mutex<HashMap<u64, Arc<Mutex<FxChain>>>>> = OnceLock::new();
    C.get_or_init(Default::default)
}

pub fn chain_new(c: FxChain) -> u64 {
    static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    let id = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    chains().lock().unwrap_or_else(|e| e.into_inner()).insert(id, Arc::new(Mutex::new(c)));
    id
}

pub fn chain_get(id: u64) -> Option<Arc<Mutex<FxChain>>> {
    chains().lock().unwrap_or_else(|e| e.into_inner()).get(&id).cloned()
}

pub fn chain_free(id: u64) {
    // the chain (e.g. the noise reduction's buffers) is freed after the lock is released – the audio thread must never wait for
    // a deallocation while it fetches another chain
    let removed = chains().lock().unwrap_or_else(|e| e.into_inner()).remove(&id);
    drop(removed);
}

pub fn chain_count() -> usize {
    chains().lock().unwrap_or_else(|e| e.into_inner()).len()
}

/// Loudness (BS.1770 / EBU R128) of a WAV file: integrated LUFS, true peak (dBTP), LRA. The file is read and measured a
/// block at a time – a long mix is hundreds of MB, and the whole file plus its samples were held at once (the alpha.15
/// review's F01: a 30-minute float mix took 1.29 GiB).
pub fn measure_wav(path: &str) -> Result<(f64, f64, f64), String> {
    use std::io::{Read, Seek, SeekFrom};
    let file = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let len = file.metadata().map_err(|e| e.to_string())?.len();
    let mut r = std::io::BufReader::with_capacity(1 << 16, file);
    let mut head = [0u8; 12];
    if r.read_exact(&mut head).is_err() || &head[0..4] != b"RIFF" || &head[8..12] != b"WAVE" {
        return Err("not a WAV file".into());
    }
    let (mut fmt, mut chans, mut rate, mut bits) = (0u16, 0usize, 0u32, 0u16);
    let mut at = 12u64;
    loop {
        let mut ch = [0u8; 8];
        if at + 8 > len || r.read_exact(&mut ch).is_err() {
            return Err("WAV without data".into());
        }
        let size = u32::from_le_bytes([ch[4], ch[5], ch[6], ch[7]]) as u64;
        let body = at + 8;
        if &ch[0..4] == b"fmt " {
            if size < 16 || body + 16 > len {
                return Err("corrupt WAV (fmt too short)".into());
            }
            let mut f = vec![0u8; size.min(64) as usize];
            r.read_exact(&mut f).map_err(|_| "corrupt WAV (fmt too short)".to_string())?;
            let u16le = |i: usize| u16::from_le_bytes([f[i], f[i + 1]]);
            fmt = u16le(0);
            chans = u16le(2) as usize;
            rate = u32::from_le_bytes([f[4], f[5], f[6], f[7]]);
            bits = u16le(14);
            if fmt == 0xFFFE && f.len() >= 26 {
                fmt = u16le(24); // WAVE_FORMAT_EXTENSIBLE: the subtype
            }
        } else if &ch[0..4] == b"data" {
            if chans == 0 {
                return Err("WAV without fmt".into());
            }
            if rate == 0 || chans > 8 {
                return Err(format!("WAV with {chans} channels / {rate} Hz is not supported"));
            }
            let width = match (fmt, bits) {
                (1, 16) => 2,
                (1, 24) => 3,
                (1, 32) | (3, 32) => 4,
                _ => return Err(format!("WAV format {fmt}/{bits}-bit is not supported")),
            };
            let mut m = filmcraft_audio_dsp::loudness::LoudnessMeter::new(rate as f64, chans);
            // what the chunk says, but no further than the file goes (a mix being written may say more)
            let mut left = size.min(len.saturating_sub(body));
            let block = chans * 4800;
            let mut bytes = vec![0u8; block * width];
            let mut samples = vec![0f32; block];
            while left >= (chans * width) as u64 {
                let want = (bytes.len() as u64).min(left) as usize / (chans * width) * (chans * width);
                if r.read_exact(&mut bytes[..want]).is_err() {
                    break;
                }
                left -= want as u64;
                let n = want / width;
                for (s, c) in samples[..n].iter_mut().zip(bytes[..want].chunks_exact(width)) {
                    *s = match (fmt, width) {
                        (1, 2) => i16::from_le_bytes([c[0], c[1]]) as f32 / 32768.0,
                        (1, 3) => ((i32::from_le_bytes([0, c[0], c[1], c[2]]) >> 8) as f32) / 8_388_608.0,
                        (1, _) => i32::from_le_bytes([c[0], c[1], c[2], c[3]]) as f32 / 2_147_483_648.0,
                        _ => f32::from_le_bytes([c[0], c[1], c[2], c[3]]),
                    };
                }
                m.process_interleaved(&samples[..n]);
            }
            return Ok((m.integrated(), m.true_peak_dbtp(), m.loudness_range()));
        } else {
            let next = body.saturating_add(size).saturating_add(size & 1);
            if next > len {
                return Err("WAV without data".into());
            }
            r.seek(SeekFrom::Start(next)).map_err(|e| e.to_string())?;
            at = next;
            continue;
        }
        let next = body.saturating_add(size).saturating_add(size & 1);
        r.seek(SeekFrom::Start(next)).map_err(|e| e.to_string())?;
        at = next;
    }
}
