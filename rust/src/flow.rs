//! Dense optical flow for per-pixel motion blur: DIS, dense inverse search (Kroeger, Timofte, Dai, Van Gool, "Fast
//! Optical Flow using Dense Inverse Search", ECCV 2016), written from the paper.
//!
//! Per pyramid level, coarse to fine: overlapping patches (PATCH px, every STRIDE px) are each aligned by
//! inverse-compositional Lucas-Kanade on translation – the patch's gradients and Hessian are taken once from the
//! reference image, so an iteration is one bilinear read of the other image per pixel. Patches are mean-normalized
//! (a change of light is not motion). The patches are then made dense: each pixel is the mean of the patches over it,
//! weighted by how well each patch's motion explains that pixel. The result starts the next finer level.
//!
//! [Flow] keeps the last two frames and, for each frame, gives its velocity: the mean of the flow to the next frame
//! and the negated flow to the previous one (centered on the frame, as a shutter is), on a grid of GRID px cells.

use crate::track::{Level, gradients, pyr_down};

/// Patch side (px).
const PATCH: usize = 8;
/// Patch spacing (px); PATCH − STRIDE is the overlap.
const STRIDE: usize = 4;
/// Gauss-Newton iterations per patch at most.
const ITERS: usize = 16;
/// Converged when the update is smaller (px).
const EPS: f32 = 0.01;
/// The smallest pyramid side a level may have.
const MIN_SIDE: usize = 16;
/// The most levels (480 → 30 px wide: about ±100 px of motion at the working size).
const MAX_LEVELS: usize = 5;
/// A patch whose Hessian is weaker (flat, no texture) keeps the motion it started with.
const MIN_DET: f32 = 1e-3;
/// The output grid's cell (px at the working size).
pub const GRID: usize = 4;

pub struct Flow {
    w: usize,
    h: usize,
    frames: [Vec<Level>; 2],
    cur: usize,
    loaded: u32,
    tmp: Vec<f32>,
    acc: Vec<f32>,
    /// The previous frame's velocity from its backward flow only (negated), waiting for its forward flow.
    pending: Option<Vec<[f32; 2]>>,
}

impl Flow {
    pub fn new(work_w: usize, work_h: usize) -> Self {
        let (w, h) = (work_w.clamp(2 * PATCH, 4096), work_h.clamp(2 * PATCH, 4096));
        let mk = || {
            let mut v = Vec::new();
            let (mut lw, mut lh) = (w, h);
            loop {
                let n = lw * lh;
                v.push(Level { w: lw, h: lh, img: vec![0.0; n], gx: vec![0.0; n], gy: vec![0.0; n] });
                let (nw, nh) = (lw / 2, lh / 2);
                if v.len() >= MAX_LEVELS || nw.min(nh) < MIN_SIDE {
                    break;
                }
                (lw, lh) = (nw, nh);
            }
            v
        };
        Flow { w, h, frames: [mk(), mk()], cur: 0, loaded: 0, tmp: Vec::new(), acc: Vec::new(), pending: None }
    }

    /// The output grid's size.
    pub fn grid(&self) -> (usize, usize) {
        (self.w.div_ceil(GRID), self.h.div_ceil(GRID))
    }

    /// Downscales an 8-bit luma plane (box filter) into the new current frame. False on invalid sizes.
    pub fn load(&mut self, src: &[u8], row_stride: usize, pixel_stride: usize, src_w: usize, src_h: usize) -> bool {
        if src_w == 0 || src_h == 0 || pixel_stride == 0 {
            return false;
        }
        let need = (src_h - 1)
            .checked_mul(row_stride)
            .and_then(|a| (src_w - 1).checked_mul(pixel_stride).and_then(|b| a.checked_add(b)))
            .and_then(|a| a.checked_add(1));
        if need.is_none_or(|n| n > src.len()) {
            return false;
        }
        self.cur ^= 1;
        let (w, h) = (self.w, self.h);
        self.acc.resize(src_w, 0.0);
        let lv0 = &mut self.frames[self.cur][0];
        for oy in 0..h {
            let y0 = oy * src_h / h;
            let y1 = ((oy + 1) * src_h / h).clamp(y0 + 1, src_h);
            // at most ~4 rows per output row, all columns
            let ystep = ((y1 - y0) / 4).max(1);
            let acc = &mut self.acc[..src_w];
            acc.fill(0.0);
            let mut nr = 0u32;
            let mut y = y0;
            while y < y1 {
                let row = &src[y * row_stride..];
                for (a, v) in acc.iter_mut().zip(row.iter().step_by(pixel_stride)) {
                    *a += *v as f32;
                }
                nr += 1;
                y += ystep;
            }
            let out = &mut lv0.img[oy * w..(oy + 1) * w];
            for (x, o) in out.iter_mut().enumerate() {
                let x0 = x * src_w / w;
                let x1 = ((x + 1) * src_w / w).clamp(x0 + 1, src_w);
                let s: f32 = acc[x0..x1].iter().sum();
                *o = s / (nr as f32 * (x1 - x0) as f32);
            }
        }
        let lv = &mut self.frames[self.cur];
        for l in 1..lv.len() {
            let (a, b) = lv.split_at_mut(l);
            pyr_down(&a[l - 1], &mut b[0], &mut self.tmp);
        }
        for l in lv.iter_mut() {
            gradients(l);
        }
        self.loaded = self.loaded.saturating_add(1);
        true
    }

    /// After a frame is loaded: the velocity of the frame before it (px per frame at the working size, on the grid, `[dx, dy]`
    /// interleaved), None for the first frame.
    pub fn step(&mut self) -> Option<Vec<f32>> {
        if self.loaded < 2 {
            return None;
        }
        let (prev, cur) = (&self.frames[self.cur ^ 1], &self.frames[self.cur]);
        // forward (previous → current) and backward (current → previous) at once
        let (fwd, bwd) = std::thread::scope(|s| {
            let b = s.spawn(|| dis(cur, prev));
            let f = dis(prev, cur);
            (f, b.join().unwrap_or_default())
        });
        let v: Vec<[f32; 2]> = match self.pending.take() {
            Some(p) => fwd.iter().zip(&p).map(|(f, b)| [(f[0] + b[0]) * 0.5, (f[1] + b[1]) * 0.5]).collect(),
            None => fwd,
        };
        self.pending = (bwd.len() == self.w * self.h).then(|| bwd.into_iter().map(|b| [-b[0], -b[1]]).collect());
        Some(self.to_grid(&v))
    }

    /// The last frame's velocity (from its backward flow alone), after the last frame was loaded and stepped.
    pub fn finish(&mut self) -> Option<Vec<f32>> {
        let p = self.pending.take()?;
        Some(self.to_grid(&p))
    }

    fn to_grid(&self, v: &[[f32; 2]]) -> Vec<f32> {
        let (gw, gh) = self.grid();
        let mut out = vec![0.0f32; gw * gh * 2];
        if v.len() != self.w * self.h {
            return out;
        }
        for gy in 0..gh {
            for gx in 0..gw {
                let (mut sx, mut sy, mut n) = (0.0, 0.0, 0.0);
                for y in gy * GRID..((gy + 1) * GRID).min(self.h) {
                    for x in gx * GRID..((gx + 1) * GRID).min(self.w) {
                        let p = v[y * self.w + x];
                        sx += p[0];
                        sy += p[1];
                        n += 1.0;
                    }
                }
                let i = (gy * gw + gx) * 2;
                out[i] = sx / n;
                out[i + 1] = sy / n;
            }
        }
        out
    }
}

/// Bilinear read, clamped to the image.
#[inline]
fn bilinear(img: &[f32], w: usize, h: usize, x: f32, y: f32) -> f32 {
    let x = x.clamp(0.0, (w - 1) as f32);
    let y = y.clamp(0.0, (h - 1) as f32);
    let (x0, y0) = (x as usize, y as usize);
    let (x1, y1) = ((x0 + 1).min(w - 1), (y0 + 1).min(h - 1));
    let (fx, fy) = (x - x0 as f32, y - y0 as f32);
    let a = img[y0 * w + x0] + (img[y0 * w + x1] - img[y0 * w + x0]) * fx;
    let b = img[y1 * w + x0] + (img[y1 * w + x1] - img[y1 * w + x0]) * fx;
    a + (b - a) * fy
}

/// The patches' top-left corners along a side of `n` px: every STRIDE, the last flush with the edge.
fn starts(n: usize) -> Vec<usize> {
    let mut v: Vec<usize> = (0..=n - PATCH).step_by(STRIDE).collect();
    if *v.last().unwrap_or(&0) != n - PATCH {
        v.push(n - PATCH);
    }
    v
}

/// Dense flow from `a` (where it is defined) to `b`, at the finest level: px per pixel, `[dx, dy]`.
pub(crate) fn dis(a: &[Level], b: &[Level]) -> Vec<[f32; 2]> {
    let levels = a.len().min(b.len());
    if levels == 0 {
        return Vec::new();
    }
    let mut flow: Vec<[f32; 2]> = Vec::new();
    for l in (0..levels).rev() {
        let (la, lb) = (&a[l], &b[l]);
        let (w, h) = (la.w, la.h);
        // the start: the coarser level's flow, twice as long, or none at the coarsest
        let init: Vec<[f32; 2]> = if flow.is_empty() {
            vec![[0.0, 0.0]; w * h]
        } else {
            let (cw, ch) = (a[l + 1].w, a[l + 1].h);
            let mut v = Vec::with_capacity(w * h);
            for y in 0..h {
                let cy = ((y as f32 + 0.5) * ch as f32 / h as f32 - 0.5).clamp(0.0, (ch - 1) as f32);
                for x in 0..w {
                    let cx = ((x as f32 + 0.5) * cw as f32 / w as f32 - 0.5).clamp(0.0, (cw - 1) as f32);
                    let (x0, y0) = (cx as usize, cy as usize);
                    let (x1, y1) = ((x0 + 1).min(cw - 1), (y0 + 1).min(ch - 1));
                    let (fx, fy) = (cx - x0 as f32, cy - y0 as f32);
                    let mut o = [0.0f32; 2];
                    for (k, ok) in o.iter_mut().enumerate() {
                        let p = flow[y0 * cw + x0][k] + (flow[y0 * cw + x1][k] - flow[y0 * cw + x0][k]) * fx;
                        let q = flow[y1 * cw + x0][k] + (flow[y1 * cw + x1][k] - flow[y1 * cw + x0][k]) * fx;
                        *ok = (p + (q - p) * fy) * 2.0;
                    }
                    v.push(o);
                }
            }
            v
        };
        if w < PATCH || h < PATCH {
            flow = init;
            continue;
        }
        flow = level(la, lb, &init);
    }
    flow
}

/// One level: inverse search for every patch, then densification.
fn level(a: &Level, b: &Level, init: &[[f32; 2]]) -> Vec<[f32; 2]> {
    let (w, h) = (a.w, a.h);
    let xs = starts(w);
    let ys = starts(h);
    let mut found: Vec<(usize, usize, [f32; 2])> = Vec::with_capacity(xs.len() * ys.len());
    let mut t = [0.0f32; PATCH * PATCH];
    let mut gx = [0.0f32; PATCH * PATCH];
    let mut gy = [0.0f32; PATCH * PATCH];
    let n = (PATCH * PATCH) as f32;
    for &y0 in &ys {
        for &x0 in &xs {
            // the template, mean-free, and its gradients
            let mut mean = 0.0;
            let (mut hxx, mut hxy, mut hyy) = (0.0f32, 0.0f32, 0.0f32);
            for j in 0..PATCH {
                for i in 0..PATCH {
                    let k = (y0 + j) * w + x0 + i;
                    let p = j * PATCH + i;
                    t[p] = a.img[k];
                    gx[p] = a.gx[k];
                    gy[p] = a.gy[k];
                    mean += t[p];
                    hxx += gx[p] * gx[p];
                    hxy += gx[p] * gy[p];
                    hyy += gy[p] * gy[p];
                }
            }
            mean /= n;
            let c = ((y0 + PATCH / 2).min(h - 1)) * w + (x0 + PATCH / 2).min(w - 1);
            let start = init[c];
            let det = hxx * hyy - hxy * hxy;
            if det < MIN_DET * n * n {
                found.push((x0, y0, start));
                continue;
            }
            let (ixx, ixy, iyy) = (hyy / det, -hxy / det, hxx / det);
            let mut u = start;
            let mut s = [0.0f32; PATCH * PATCH];
            for _ in 0..ITERS {
                let mut m = 0.0;
                for j in 0..PATCH {
                    for i in 0..PATCH {
                        let v = bilinear(&b.img, w, h, (x0 + i) as f32 + u[0], (y0 + j) as f32 + u[1]);
                        s[j * PATCH + i] = v;
                        m += v;
                    }
                }
                m /= n;
                let (mut bx, mut by) = (0.0f32, 0.0f32);
                for p in 0..PATCH * PATCH {
                    let r = (s[p] - m) - (t[p] - mean);
                    bx += gx[p] * r;
                    by += gy[p] * r;
                }
                let dx = ixx * bx + ixy * by;
                let dy = ixy * bx + iyy * by;
                u[0] -= dx;
                u[1] -= dy;
                if dx * dx + dy * dy < EPS * EPS {
                    break;
                }
            }
            // a patch that ran off (further than its own size from where it started) is not trusted
            if !u[0].is_finite() || !u[1].is_finite() || (u[0] - start[0]).hypot(u[1] - start[1]) > PATCH as f32 {
                u = start;
            }
            found.push((x0, y0, u));
        }
    }
    // densify: every pixel takes the patches over it, each weighted by how well its motion fits that pixel
    let mut acc = vec![[0.0f32; 3]; w * h];
    for &(x0, y0, u) in &found {
        for j in 0..PATCH {
            let y = y0 + j;
            for i in 0..PATCH {
                let x = x0 + i;
                let k = y * w + x;
                let e = (bilinear(&b.img, w, h, x as f32 + u[0], y as f32 + u[1]) - a.img[k]).abs();
                let wt = 1.0 / e.max(1.0);
                acc[k][0] += wt * u[0];
                acc[k][1] += wt * u[1];
                acc[k][2] += wt;
            }
        }
    }
    acc.iter().zip(init).map(|(a, i)| if a[2] > 0.0 { [a[0] / a[2], a[1] / a[2]] } else { *i }).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A textured test image shifted by (dx, dy) px (smooth noise, so every patch has structure).
    fn image(w: usize, h: usize, dx: f32, dy: f32) -> Vec<u8> {
        let f = |x: f32, y: f32| {
            128.0 + 40.0 * (x * 0.21 + y * 0.07).sin() + 30.0 * (y * 0.17 - x * 0.05).cos() + 25.0 * ((x * 0.11) * (y * 0.13)).sin().sin()
        };
        let mut v = vec![0u8; w * h];
        for y in 0..h {
            for x in 0..w {
                v[y * w + x] = f(x as f32 - dx, y as f32 - dy).clamp(0.0, 255.0) as u8;
            }
        }
        v
    }

    fn median(mut v: Vec<f32>) -> f32 {
        v.sort_by(|a, b| a.partial_cmp(b).unwrap());
        v[v.len() / 2]
    }

    #[test]
    fn a_shift_is_found_everywhere() {
        let (w, h) = (480, 270);
        let mut f = Flow::new(w, h);
        for k in 0..3 {
            let img = image(w, h, 6.0 * k as f32, -3.0 * k as f32);
            assert!(f.load(&img, w, 1, w, h));
            if k == 0 {
                assert!(f.step().is_none());
                continue;
            }
            let g = f.step().unwrap();
            let (gw, gh) = f.grid();
            assert_eq!(g.len(), gw * gh * 2);
            // away from the edges (where the shifted image is clamped), the flow is the shift
            let mut xs = Vec::new();
            let mut ys = Vec::new();
            for gy in 4..gh - 4 {
                for gx in 4..gw - 4 {
                    xs.push(g[(gy * gw + gx) * 2]);
                    ys.push(g[(gy * gw + gx) * 2 + 1]);
                }
            }
            let (mx, my) = (median(xs), median(ys));
            assert!((mx - 6.0).abs() < 0.3 && (my + 3.0).abs() < 0.3, "median flow {mx}, {my}");
        }
        assert!(f.finish().is_some());
    }

    #[test]
    fn a_moving_square_moves_alone() {
        let (w, h) = (240, 160);
        let bg = image(w, h, 0.0, 0.0);
        let frame = |off: usize| {
            let mut v = bg.clone();
            let sq = image(w, h, 50.0, 20.0);
            for y in 60..100 {
                for x in 40 + off..100 + off {
                    v[y * w + x] = sq[y * w + x - off];
                }
            }
            v
        };
        let mut f = Flow::new(w, h);
        assert!(f.load(&frame(0), w, 1, w, h));
        assert!(f.step().is_none());
        assert!(f.load(&frame(8), w, 1, w, h));
        let g = f.step().unwrap();
        let (gw, _) = f.grid();
        let at = |x: usize, y: usize| [g[((y / GRID) * gw + x / GRID) * 2], g[((y / GRID) * gw + x / GRID) * 2 + 1]];
        // inside the square: moving right; far from it: still
        let inside = at(70, 80);
        let outside = at(200, 20);
        assert!((inside[0] - 8.0).abs() < 1.5 && inside[1].abs() < 1.0, "inside {inside:?}");
        assert!(outside[0].abs() < 0.5 && outside[1].abs() < 0.5, "outside {outside:?}");
    }
}
