//! Biometric spatial touch physics:
//! - Posture-aware per-key 2D Gaussian touch distributions
//! - Online Bayesian / EMA adaptation per key
//! - Session-level 2D Kalman filter for dynamic grip-drift compensation

use crate::press;
use crate::types::{idx_letter, letter_idx, KeyGaussianDebug, KeyGeom, Posture, TapPoint};

/// Default QWERTY geometry normalized to `[0, 1] x [0, 1]` across the 3 letter rows.
pub fn default_qwerty_layout() -> [KeyGeom; 26] {
    let mut out = [KeyGeom {
        ch: 'a',
        x: 0.0,
        y: 0.0,
        w: 0.1,
        h: 1.0 / 3.0,
    }; 26];

    let row0 = "qwertyuiop";
    let row1 = "asdfghjkl";
    let row2 = "zxcvbnm";

    let key_w = 1.0_f32 / 10.0;
    let key_h = 1.0_f32 / 3.0;

    for (i, ch) in row0.chars().enumerate() {
        if let Some(idx) = letter_idx(ch) {
            out[idx] = KeyGeom {
                ch,
                x: (i as f32 + 0.5) * key_w,
                y: 0.5 * key_h,
                w: key_w,
                h: key_h,
            };
        }
    }
    for (i, ch) in row1.chars().enumerate() {
        if let Some(idx) = letter_idx(ch) {
            out[idx] = KeyGeom {
                ch,
                x: (i as f32 + 1.0) * key_w,
                y: 1.5 * key_h,
                w: key_w,
                h: key_h,
            };
        }
    }
    for (i, ch) in row2.chars().enumerate() {
        if let Some(idx) = letter_idx(ch) {
            out[idx] = KeyGeom {
                ch,
                x: (i as f32 + 1.5) * key_w,
                y: 2.5 * key_h,
                w: key_w,
                h: key_h,
            };
        }
    }
    out
}

/// Typical scatter of a thumb around the point it aims for, in key widths / heights.
const TYPICAL_SPREAD_X: f32 = 0.2875;
const TYPICAL_SPREAD_Y: f32 = 0.3125;

/// Key likelihoods are flattened by this power before they meet the language model and the edit
/// penalties: errors of neighbouring taps are correlated, so a word's taps carry less evidence than
/// independent ones would. The factor belongs here and not in the variances. Those are learned from
/// the user's taps, and a variance that starts out inflated shrinks to the real scatter within a few
/// hundred words, which silently makes every fixed edit penalty two to three times cheaper.
pub(crate) const EVIDENCE_TEMPERATURE: f32 = 2.56;

/// Weight of one tap in `SpatialModel::recent_scatter`, and the most that one tap counts.
const SCATTER_RATE: f32 = 0.03;
const MAX_SCATTER: f32 = 4.0;

/// Quadratic core up to `m2 = 13`, linear Huber tail beyond.
#[inline]
fn soft_tail(m2: f32) -> f32 {
    if m2 <= 13.0 {
        m2
    } else {
        13.0 + 2.0 * (13.0_f32 * (m2 - 13.0) + 1.0).sqrt() - 2.0
    }
}

/// Per-key 2D Gaussian distribution `N(mean, Sigma)` in normalized coordinates.
#[derive(Debug, Clone, Copy)]
pub struct KeyGaussian {
    pub mean_x: f32,
    pub mean_y: f32,
    pub var_x: f32,
    pub var_y: f32,
    pub cov_xy: f32,
    pub samples: u32,
}

impl KeyGaussian {
    pub fn from_geom(g: KeyGeom) -> Self {
        Self::from_geom_for_posture(g, Posture::TwoThumbPortrait)
    }

    /// Initialize per-key 2D Gaussian with an anatomical tilted thumb-arc covariance prior:
    /// - Left-hand reach pivots from bottom-left (`+x, -y` -> negative `cov_xy`).
    /// - Right-hand reach pivots from bottom-right (`-x, -y` -> positive `cov_xy`).
    pub fn from_geom_for_posture(g: KeyGeom, posture: Posture) -> Self {
        let sx = (g.w * TYPICAL_SPREAD_X).max(0.0156);
        let sy = (g.h * TYPICAL_SPREAD_Y).max(0.0375);
        let rho = match posture {
            Posture::TwoThumbPortrait | Posture::Landscape => {
                ((g.x - 0.50) / 0.36).clamp(-1.0, 1.0) * 0.22
            }
            Posture::OneHandedRight => 0.24,
            Posture::OneHandedLeft => -0.24,
        };
        Self {
            mean_x: g.x,
            mean_y: g.y,
            var_x: sx * sx,
            var_y: sy * sy,
            cov_xy: rho * sx * sy,
            samples: 0,
        }
    }

    /// `((min, max) of var_x, (min, max) of var_y)` that learning may reach on a key of this size.
    pub fn variance_limits(g: KeyGeom) -> ((f32, f32), (f32, f32)) {
        (
            ((g.w * 0.15).powi(2), (g.w * 0.72).powi(2)),
            ((g.h * 0.15).powi(2), (g.h * 0.75).powi(2)),
        )
    }

    #[inline]
    fn ln_det(&self) -> f32 {
        let vx = self.var_x.max(1e-5);
        let vy = self.var_y.max(1e-5);
        let max_cov = 0.65 * (vx * vy).sqrt();
        let c = self.cov_xy.clamp(-max_cov, max_cov);
        (vx * vy - c * c).max(1e-9).ln()
    }

    /// Squared Mahalanobis distance `(p - mu)^T Sigma^-1 (p - mu)` relative to a given center.
    #[inline]
    pub fn mahalanobis_sq_at(&self, x: f32, y: f32, cx: f32, cy: f32) -> f32 {
        let dx = x - cx;
        let dy = y - cy;
        let vx = self.var_x.max(1e-5);
        let vy = self.var_y.max(1e-5);
        let max_cov = 0.65 * (vx * vy).sqrt();
        let c = self.cov_xy.clamp(-max_cov, max_cov);
        let det = (vx * vy - c * c).max(1e-9);
        (vy * dx * dx - 2.0 * c * dx * dy + vx * dy * dy) / det
    }

    /// Squared Mahalanobis distance `(p - mu)^T Sigma^-1 (p - mu)`.
    #[inline]
    pub fn mahalanobis_sq(&self, x: f32, y: f32) -> f32 {
        self.mahalanobis_sq_at(x, y, self.mean_x, self.mean_y)
    }

    /// Log-likelihood of a tap for a key centred at `(cx, cy)`, up to a constant shared by all keys.
    #[inline]
    pub fn log_likelihood_at(&self, x: f32, y: f32, cx: f32, cy: f32) -> f32 {
        -0.5 * (soft_tail(self.mahalanobis_sq_at(x, y, cx, cy)) + self.ln_det())
    }

    /// Tempered log-likelihood on the scale the decoder's penalties are written in: `0.0` for a
    /// dead-centre hit on a key with the typical spread (`typical`). Keeping the determinant makes keys
    /// comparable: a sharply learned key gains at its centre what it loses further out.
    #[inline]
    fn evidence_at(&self, x: f32, y: f32, cx: f32, cy: f32, typical: &KeyGaussian) -> f32 {
        let m2 = self.mahalanobis_sq_at(x, y, cx, cy) / EVIDENCE_TEMPERATURE;
        -0.5 * (soft_tail(m2) + (self.ln_det() - typical.ln_det()) / EVIDENCE_TEMPERATURE)
    }

    /// Log-likelihood (up to an additive constant), with Huber-style soft tail clamping
    /// so extreme blind-typing misses remain recoverable instead of collapsing to -inf.
    #[inline]
    pub fn log_likelihood(&self, x: f32, y: f32) -> f32 {
        self.log_likelihood_at(x, y, self.mean_x, self.mean_y)
    }

    /// Online EMA update with 2D 3-sigma Mahalanobis outlier gate (`m2 <= 9.0`, ~98.9% of chi-sq(2))
    /// and physical clamping so a single awkward reach never corrupts learned calibration without
    /// starving legitimate variance adaptation!
    pub fn update_online(&mut self, obs_x: f32, obs_y: f32, base: KeyGeom) {
        self.update_online_scaled(obs_x, obs_y, base, 1.0, 1.0);
    }

    /// `widen` is the factor by which the user currently types more sloppily than this key has learned.
    fn update_online_scaled(&mut self, obs_x: f32, obs_y: f32, base: KeyGeom, lr_scale: f32, widen: f32) {
        let dist_x = (obs_x - base.x).abs();
        let dist_y = (obs_y - base.y).abs();
        if dist_x > base.w * 1.35 || dist_y > base.h * 1.15 {
            return;
        }
        // 2D chi-squared(2) 3-sigma outlier gate (`P(m2 > 9.0) ≈ 1.1%`).
        if self.samples >= 6 && self.mahalanobis_sq(obs_x, obs_y) > 9.0 * widen {
            return;
        }

        // Bounded forgetting window (`min(64)`) keeps adaptation responsive if grip/case changes.
        let lr = (lr_scale / ((self.samples.min(64) as f32) + 16.0)).min(0.25);
        let dx = obs_x - self.mean_x;
        let dy = obs_y - self.mean_y;

        self.mean_x = (self.mean_x + lr * dx).clamp(base.x - base.w * 0.42, base.x + base.w * 0.42);
        self.mean_y = (self.mean_y + lr * dy).clamp(base.y - base.h * 0.38, base.y + base.h * 0.38);

        let ((min_vx, max_vx), (min_vy, max_vy)) = Self::variance_limits(base);
        self.var_x = (self.var_x + lr * (dx * dx - self.var_x)).clamp(min_vx, max_vx);
        self.var_y = (self.var_y + lr * (dy * dy - self.var_y)).clamp(min_vy, max_vy);

        let max_cov = 0.55 * (self.var_x * self.var_y).sqrt();
        self.cov_xy = (self.cov_xy + lr * (dx * dy - self.cov_xy)).clamp(-max_cov, max_cov);
        self.samples = self.samples.saturating_add(1);
    }
}

/// 2D session-level Kalman filter tracking temporary hand/grip shift.
#[derive(Debug, Clone, Copy)]
pub struct KalmanGripDrift {
    pub dx: f32,
    pub dy: f32,
    pub px: f32,
    pub py: f32,
    pub last_update_ms: u64,
}

impl Default for KalmanGripDrift {
    fn default() -> Self {
        Self {
            dx: 0.0,
            dy: 0.0,
            px: 1e-4,
            py: 1e-4,
            last_update_ms: 0,
        }
    }
}

impl KalmanGripDrift {
    /// Decay drift back toward neutral after idle pauses (user changed grip or put phone down).
    pub fn predict(&mut self, now_ms: u64) {
        if self.last_update_ms == 0 || now_ms <= self.last_update_ms {
            return;
        }
        let dt_sec = ((now_ms - self.last_update_ms) as f32) / 1000.0;
        if dt_sec > 30.0 {
            // Fast decay after 30s idle.
            let decay = (-dt_sec / 45.0).exp();
            self.dx *= decay;
            self.dy *= decay;
            self.px = (self.px + 2e-4).min(8e-4);
            self.py = (self.py + 2e-4).min(8e-4);
        } else {
            // Small process noise during active typing.
            self.px = (self.px + 2e-6 * dt_sec).min(6e-4);
            self.py = (self.py + 2e-6 * dt_sec).min(6e-4);
        }
    }

    /// Update global grip offset from the average residual across an accepted word.
    pub fn observe(&mut self, avg_res_x: f32, avg_res_y: f32, now_ms: u64) {
        self.predict(now_ms);
        let r = 8e-4_f32; // measurement noise
        let kx = self.px / (self.px + r);
        let ky = self.py / (self.py + r);
        self.dx = (self.dx + kx * (avg_res_x - self.dx)).clamp(-0.048, 0.048);
        self.dy = (self.dy + ky * (avg_res_y - self.dy)).clamp(-0.065, 0.065);
        self.px = (1.0 - kx) * self.px;
        self.py = (1.0 - ky) * self.py;
        self.last_update_ms = now_ms;
    }

    pub fn reset(&mut self) {
        *self = Self::default();
    }
}

/// Online posture classifier using aspect ratio, inter-tap overlap timing, and contact orientation.
#[derive(Debug, Clone)]
pub struct PostureTracker {
    pub current: Posture,
    two_thumb_score: f32,
    right_hand_bias: f32,
    last_tap: Option<TapPoint>,
    is_landscape: bool,
    /// Explicit UI dock hint: `0 = auto`, `1 = OneHandedLeft`, `2 = OneHandedRight`.
    explicit_one_handed: u8,
}

impl Default for PostureTracker {
    fn default() -> Self {
        Self {
            current: Posture::TwoThumbPortrait,
            two_thumb_score: 0.6,
            right_hand_bias: 0.0,
            last_tap: None,
            is_landscape: false,
            explicit_one_handed: 0,
        }
    }
}

impl PostureTracker {
    pub fn set_landscape(&mut self, landscape: bool) {
        self.is_landscape = landscape;
        self.recompute();
    }

    /// Set explicit one-handed dock hint from UI (`0 = auto`, `1 = left`, `2 = right`).
    pub fn set_one_handed_mode(&mut self, mode: u8) {
        self.explicit_one_handed = mode;
        self.recompute();
    }

    pub fn observe_tap(&mut self, tap: TapPoint) {
        if self.is_landscape {
            self.current = Posture::Landscape;
            self.last_tap = Some(tap);
            return;
        }
        if self.explicit_one_handed == 1 {
            self.current = Posture::OneHandedLeft;
            self.last_tap = Some(tap);
            return;
        }
        if self.explicit_one_handed == 2 {
            self.current = Posture::OneHandedRight;
            self.last_tap = Some(tap);
            return;
        }

        if let Some(prev) = self.last_tap {
            let dt = tap.timestamp_ms.saturating_sub(prev.timestamp_ms);
            let span_x = (tap.x - prev.x).abs();
            if dt > 0 && dt < 90 && span_x > 0.34 {
                // Physically impossible for a single thumb to jump >34% of width in <90ms.
                self.two_thumb_score = (self.two_thumb_score + 0.18).min(1.0);
            } else if dt > 130 && span_x > 0.40 {
                self.two_thumb_score = (self.two_thumb_score - 0.03).max(-1.0);
            }
        }

        // Android MotionEvent.getOrientation():
        // Right thumb typically tilts slightly left (-0.15..-0.9 rad), left thumb right (+0.15..+0.9 rad).
        if tap.orientation.abs() > 0.12 && tap.orientation.abs() < 1.35 {
            if tap.x < 0.45 && tap.orientation < -0.15 {
                // Right thumb reaching across to the left side!
                self.right_hand_bias = (self.right_hand_bias + 0.14).min(1.0);
                self.two_thumb_score = (self.two_thumb_score - 0.10).max(-1.0);
            } else if tap.x > 0.55 && tap.orientation > 0.15 {
                // Left thumb reaching across to the right side!
                self.right_hand_bias = (self.right_hand_bias - 0.14).max(-1.0);
                self.two_thumb_score = (self.two_thumb_score - 0.10).max(-1.0);
            } else if (tap.x < 0.45 && tap.orientation > 0.15)
                || (tap.x > 0.55 && tap.orientation < -0.15)
            {
                // Natural bilateral thumb orientations.
                self.two_thumb_score = (self.two_thumb_score + 0.08).min(1.0);
            }
        }

        self.last_tap = Some(tap);
        self.recompute();
    }

    fn recompute(&mut self) {
        if self.is_landscape {
            self.current = Posture::Landscape;
        } else if self.explicit_one_handed == 1 {
            self.current = Posture::OneHandedLeft;
        } else if self.explicit_one_handed == 2 {
            self.current = Posture::OneHandedRight;
        } else if self.two_thumb_score >= 0.0 {
            self.current = Posture::TwoThumbPortrait;
        } else if self.right_hand_bias >= 0.0 {
            self.current = Posture::OneHandedRight;
        } else {
            self.current = Posture::OneHandedLeft;
        }
    }
}

/// Complete spatial model managing physical layout, posture-specific Gaussians, and decoupled
/// left/right-thumb + unified Kalman grip drift compensation.
#[derive(Debug, Clone)]
pub struct SpatialModel {
    pub layout: [KeyGeom; 26],
    pub gaussians: [[KeyGaussian; 26]; Posture::COUNT],
    pub drift: KalmanGripDrift,
    pub drift_left: KalmanGripDrift,
    pub drift_right: KalmanGripDrift,
    pub posture: PostureTracker,
    /// Mean squared distance of recent taps from their keys, relative to the learned spread (1 = as usual).
    recent_scatter: f32,
}

impl Default for SpatialModel {
    fn default() -> Self {
        Self::new(default_qwerty_layout())
    }
}

impl SpatialModel {
    pub fn new(layout: [KeyGeom; 26]) -> Self {
        let postures = [
            Posture::TwoThumbPortrait,
            Posture::OneHandedRight,
            Posture::OneHandedLeft,
            Posture::Landscape,
        ];
        let mut gaussians = [[KeyGaussian::from_geom(layout[0]); 26]; Posture::COUNT];
        for p in postures {
            for k in 0..26 {
                gaussians[p as usize][k] = KeyGaussian::from_geom_for_posture(layout[k], p);
            }
        }
        Self {
            layout,
            gaussians,
            drift: KalmanGripDrift::default(),
            drift_left: KalmanGripDrift::default(),
            drift_right: KalmanGripDrift::default(),
            posture: PostureTracker::default(),
            recent_scatter: 1.0,
        }
    }

    /// Sharp keys learned at a desk would turn sloppy taps on the move into confident mistakes, long before
    /// each key has relearned its own spread.
    #[inline]
    fn recent_widening(&self) -> f32 {
        self.recent_scatter.max(1.0)
    }

    /// The active posture's Gaussian for `key_idx`, as wide as recent typing calls for.
    #[inline]
    fn active_gaussian(&self, key_idx: usize) -> KeyGaussian {
        let mut g = self.gaussians[self.posture.current as usize][key_idx];
        let widen = self.recent_widening();
        g.var_x *= widen;
        g.var_y *= widen;
        g.cov_xy *= widen;
        g
    }

    /// Decay all session Kalman grip drifts after idle pauses before decoding a new word.
    #[inline]
    pub fn predict_drifts(&mut self, now_ms: u64) {
        self.drift.predict(now_ms);
        self.drift_left.predict(now_ms);
        self.drift_right.predict(now_ms);
    }

    /// Reset all session grip drifts (called on posture/layout transitions or brain reload).
    #[inline]
    pub fn reset_drifts(&mut self) {
        self.drift.reset();
        self.drift_left.reset();
        self.drift_right.reset();
    }

    /// Update physical key geometry (e.g. after keyboard height/orientation/split changes).
    pub fn update_layout(&mut self, new_layout: &[KeyGeom]) {
        let mut material_shift = false;
        for g in new_layout {
            if let Some(idx) = letter_idx(g.ch) {
                let old = self.layout[idx];
                self.layout[idx] = *g;
                // Shift learned means proportionally to the new physical center.
                let shift_x = g.x - old.x;
                let shift_y = g.y - old.y;
                if shift_x.abs() > 0.015 || shift_y.abs() > 0.015 || (g.w - old.w).abs() > 0.012 {
                    material_shift = true;
                }
                for p in 0..Posture::COUNT {
                    self.gaussians[p][idx].mean_x = (self.gaussians[p][idx].mean_x + shift_x)
                        .clamp(g.x - g.w * 0.42, g.x + g.w * 0.42);
                    self.gaussians[p][idx].mean_y = (self.gaussians[p][idx].mean_y + shift_y)
                        .clamp(g.y - g.h * 0.38, g.y + g.h * 0.38);
                }
            }
        }
        if material_shift {
            self.reset_drifts();
        }
    }

    /// Return the active Kalman grip drift `(dx, dy)` for `key_idx`:
    /// - Two-thumb postures decouple left-hand (`x < 0.50`) and right-hand (`x >= 0.50`) thumb drift!
    /// - One-handed postures use the unified single-thumb drift.
    #[inline]
    pub fn drift_for_key(&self, key_idx: usize) -> (f32, f32) {
        match self.posture.current {
            Posture::TwoThumbPortrait | Posture::Landscape => {
                if self.layout[key_idx].x < 0.50 {
                    (self.drift_left.dx, self.drift_left.dy)
                } else {
                    (self.drift_right.dx, self.drift_right.dy)
                }
            }
            Posture::OneHandedRight | Posture::OneHandedLeft => (self.drift.dx, self.drift.dy),
        }
    }

    /// Remove live session grip drift from a raw tap coordinate (for global spacebar/layout checks).
    #[inline]
    pub fn adjusted_coords(&self, tap: TapPoint) -> (f32, f32) {
        (tap.x - self.drift.dx, tap.y - self.drift.dy)
    }

    /// Remove hand-specific grip drift for a candidate `key_idx`.
    #[inline]
    pub fn adjusted_coords_for_key(&self, tap: TapPoint, key_idx: usize) -> (f32, f32) {
        let (dx, dy) = self.drift_for_key(key_idx);
        (tap.x - dx, tap.y - dy)
    }

    /// The active posture's Gaussian for `key_idx` as it was before any learning.
    #[inline]
    fn typical_gaussian(&self, key_idx: usize) -> KeyGaussian {
        KeyGaussian::from_geom_for_posture(self.layout[key_idx], self.posture.current)
    }

    /// Log-evidence of tapping `tap` while intending letter index `key_idx` (0.0 at the exact mean of
    /// an uncalibrated key, negative as distance grows).
    #[inline]
    pub fn key_log_prob(&self, tap: TapPoint, key_idx: usize) -> f32 {
        if let Some(p) = tap.press {
            return press::cost(p.key, key_idx);
        }
        let (ax, ay) = self.adjusted_coords_for_key(tap, key_idx);
        let g = self.active_gaussian(key_idx);
        g.evidence_at(ax, ay, g.mean_x, g.mean_y, &self.typical_gaussian(key_idx))
    }

    /// Co-articulation-aware log-evidence: models same-thumb sequential spring pull
    /// (`mu_expected = mu_k + alpha * (prev_tap - mu_k)`) during rapid consecutive taps (`dt < 220ms`)
    /// so fast thumb undershoot toward the previous key becomes a dead-center hit!
    #[inline]
    pub fn key_log_prob_with_prev(
        &self,
        tap: TapPoint,
        key_idx: usize,
        prev_tap: Option<TapPoint>,
    ) -> f32 {
        if let Some(p) = tap.press {
            return press::cost(p.key, key_idx);
        }
        let (ax, ay) = self.adjusted_coords_for_key(tap, key_idx);
        let g = self.active_gaussian(key_idx);
        let mut ex = g.mean_x;
        let mut ey = g.mean_y;

        if let Some(pt) = prev_tap.filter(|t| t.press.is_none()) {
            let dt = tap.timestamp_ms.saturating_sub(pt.timestamp_ms);
            if dt > 0 && dt < 220 {
                let (px, py) = self.adjusted_coords_for_key(pt, key_idx);
                let dx_prev = px - g.mean_x;
                let dy_prev = py - g.mean_y;
                if dx_prev.abs() <= 0.38 {
                    let speed_factor = ((220 - dt) as f32 / 220.0).clamp(0.0, 1.0);
                    let alpha = 0.085 * speed_factor;
                    let base = self.layout[key_idx];
                    ex += (dx_prev * alpha).clamp(-base.w * 0.16, base.w * 0.16);
                    ey += (dy_prev * alpha).clamp(-base.h * 0.14, base.h * 0.14);
                }
            }
        }

        g.evidence_at(ax, ay, ex, ey, &self.typical_gaussian(key_idx))
    }

    /// Physical distance in key-widths between two keys (used for transposition/cognitive heuristics).
    #[inline]
    pub fn key_distance(&self, a: usize, b: usize) -> f32 {
        let ga = self.layout[a];
        let gb = self.layout[b];
        let dx = (ga.x - gb.x) / ga.w.max(0.05);
        let dy = (ga.y - gb.y) / ga.h.max(0.1);
        (dx * dx + dy * dy).sqrt()
    }

    /// Log-likelihood of `tap` when aiming for letter `key_idx`, up to a constant shared by all keys. Unlike
    /// [`Self::key_log_prob`] it is not flattened, so differences are real odds.
    #[inline]
    pub fn key_log_likelihood(&self, tap: TapPoint, key_idx: usize) -> f32 {
        if let Some(p) = tap.press {
            return press::cost(p.key, key_idx);
        }
        let (ax, ay) = self.adjusted_coords_for_key(tap, key_idx);
        self.active_gaussian(key_idx).log_likelihood(ax, ay)
    }

    /// Nearest physical key to a tap (hand-drift-compensated, log-likelihood maximizing so
    /// high-variance keys cannot steal taps from low-variance neighbors), used for raw literal echo.
    /// A real key is what it is.
    pub fn nearest_char(&self, tap: TapPoint) -> char {
        if let Some(p) = tap.press {
            return idx_letter(p.key as usize);
        }
        let mut best_idx = 0usize;
        let mut best_ll = f32::NEG_INFINITY;
        for k in 0..26 {
            let ll = self.key_log_likelihood(tap, k);
            if ll > best_ll {
                best_ll = ll;
                best_idx = k;
            }
        }
        idx_letter(best_idx)
    }

    /// True if the tap landed on the bottom row near the spacebar (`v`, `b`, `n`, `m`, `c`),
    /// which indicates a plausible accidental letter instead of space (`inbthe` -> `in the`).
    #[inline]
    pub fn is_near_spacebar(&self, tap: TapPoint) -> bool {
        if let Some(p) = tap.press {
            return press::is_above_space(p.key);
        }
        let (_, ay) = self.adjusted_coords(tap);
        ay > 0.66 && tap.x > 0.16 && tap.x < 0.84
    }

    /// Online adaptation when a word is accepted and its tap sequence aligns 1:1 with letters.
    /// Independently tracks left-thumb and right-thumb Kalman drift vectors! A word with a press of a real key in
    /// it says nothing reliable about touch.
    pub fn adapt_accepted_word(&mut self, taps: &[TapPoint], accepted: &str) {
        if taps.iter().any(|t| t.press.is_some()) {
            return;
        }
        let letters: Vec<usize> = accepted
            .chars()
            .filter_map(letter_idx)
            .collect();
        if letters.is_empty() || letters.len() != taps.len() {
            return;
        }

        let p = self.posture.current as usize;
        let mut sum_res_x = 0.0_f32;
        let mut sum_res_y = 0.0_f32;
        let mut count = 0usize;
        let mut sum_lx = 0.0_f32;
        let mut sum_ly = 0.0_f32;
        let mut cnt_l = 0usize;
        let mut sum_rx = 0.0_f32;
        let mut sum_ry = 0.0_f32;
        let mut cnt_r = 0usize;

        for (&tap, &k) in taps.iter().zip(letters.iter()) {
            let g = &self.gaussians[p][k];
            let base = self.layout[k];
            let res_x = tap.x - g.mean_x;
            let res_y = tap.y - g.mean_y;
            if res_x.abs() < base.w * 1.1 && res_y.abs() < base.h * 0.9 {
                sum_res_x += res_x;
                sum_res_y += res_y;
                count += 1;
                if base.x < 0.50 {
                    sum_lx += res_x;
                    sum_ly += res_y;
                    cnt_l += 1;
                } else {
                    sum_rx += res_x;
                    sum_ry += res_y;
                    cnt_r += 1;
                }
            }
        }

        // Update unified + decoupled left/right Kalman session grip drifts first (decaying any idle side!).
        let now = taps.last().map(|t| t.timestamp_ms).unwrap_or(0);
        if count > 0 {
            self.drift
                .observe(sum_res_x / count as f32, sum_res_y / count as f32, now);
        } else {
            self.drift.predict(now);
        }
        if cnt_l > 0 {
            self.drift_left
                .observe(sum_lx / cnt_l as f32, sum_ly / cnt_l as f32, now);
        } else {
            self.drift_left.predict(now);
        }
        if cnt_r > 0 {
            self.drift_right
                .observe(sum_rx / cnt_r as f32, sum_ry / cnt_r as f32, now);
        } else {
            self.drift_right.predict(now);
        }

        // Then update long-term per-key Gaussians using hand-specific drift-adjusted coordinates.
        for (&tap, &k) in taps.iter().zip(letters.iter()) {
            let base = self.layout[k];
            let (dx, dy) = self.drift_for_key(k);
            let (x, y) = (tap.x - dx, tap.y - dy);
            let scatter = 0.5 * self.gaussians[p][k].mahalanobis_sq(x, y);
            // Further out it is not scatter but another letter than the user typed.
            if (x - base.x).abs() < base.w * 1.1 && (y - base.y).abs() < base.h * 0.9 {
                self.recent_scatter += SCATTER_RATE * (scatter.min(MAX_SCATTER) - self.recent_scatter);
            }
            let widen = self.recent_widening();
            self.gaussians[p][k].update_online_scaled(x, y, base, 1.0, widen);
        }
    }

    /// Supervised calibration update (used by the 1-Minute Blind Typing Calibration mini-game):
    /// applies a faster, clean Bayesian convergence step since ground truth is 100% known!
    pub fn adapt_supervised_calibration(&mut self, taps: &[TapPoint], expected_word: &str) -> usize {
        let letters: Vec<usize> = expected_word.chars().filter_map(letter_idx).collect();
        if letters.is_empty() || letters.len() != taps.len() {
            return 0;
        }
        let p = self.posture.current as usize;
        let mut updated = 0usize;
        for (&tap, &k) in taps.iter().zip(letters.iter()) {
            let base = self.layout[k];
            // Single 2x-weighted step speeds up calibration while keeping `samples` accurate!
            self.gaussians[p][k].update_online_scaled(tap.x, tap.y, base, 2.0, 1.0);
            updated += 1;
        }
        updated
    }

    /// Reset a single key's Gaussian back to default layout geometry (used when deserializing zero-sample slots).
    pub fn reset_gaussian(&mut self, posture_idx: usize, key_idx: usize) {
        if posture_idx < Posture::COUNT && key_idx < 26 {
            let posture = match posture_idx {
                1 => Posture::OneHandedRight,
                2 => Posture::OneHandedLeft,
                3 => Posture::Landscape,
                _ => Posture::TwoThumbPortrait,
            };
            self.gaussians[posture_idx][key_idx] =
                KeyGaussian::from_geom_for_posture(self.layout[key_idx], posture);
        }
    }

    /// Count how many of the 26 keys in the active posture have learned calibration samples.
    pub fn calibrated_key_count(&self) -> usize {
        let p = self.posture.current as usize;
        self.gaussians[p].iter().filter(|g| g.samples > 0).count()
    }

    /// Report `(calibrated_keys, posture)` choosing the active posture if it has samples,
    /// otherwise the posture with the most calibrated keys (so One-Handed / Landscape users
    /// see their real calibration count inside Brain Inspector!).
    pub fn best_calibrated_posture(&self) -> (usize, Posture) {
        let cur_p = self.posture.current;
        let cur_cnt = self.gaussians[cur_p as usize]
            .iter()
            .filter(|g| g.samples > 0)
            .count();
        if cur_cnt > 0 {
            return (cur_cnt, cur_p);
        }
        let postures = [
            Posture::TwoThumbPortrait,
            Posture::OneHandedRight,
            Posture::OneHandedLeft,
            Posture::Landscape,
        ];
        let mut best_cnt = 0usize;
        let mut best_samples = 0u64;
        let mut best_p = cur_p;
        for p in postures {
            let cnt = self.gaussians[p as usize]
                .iter()
                .filter(|g| g.samples > 0)
                .count();
            let tot: u64 = self.gaussians[p as usize]
                .iter()
                .map(|g| g.samples as u64)
                .sum();
            if cnt > best_cnt || (cnt == best_cnt && tot > best_samples) {
                best_cnt = cnt;
                best_samples = tot;
                best_p = p;
            }
        }
        (best_cnt, best_p)
    }

    /// Snapshot current posture's Gaussians for the on-device Debug X-Ray Overlay.
    pub fn debug_gaussians(&self) -> Vec<KeyGaussianDebug> {
        let p = self.posture.current as usize;
        (0..26)
            .map(|k| {
                let g = self.gaussians[p][k];
                let (dx, dy) = self.drift_for_key(k);
                KeyGaussianDebug {
                    ch: idx_letter(k),
                    mean_x: g.mean_x + dx,
                    mean_y: g.mean_y + dy,
                    std_x: g.var_x.sqrt(),
                    std_y: g.var_y.sqrt(),
                    samples: g.samples,
                }
            })
            .collect()
    }
}
