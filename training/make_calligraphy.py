#!/usr/bin/env python3
"""
Builds the hand that writes down what is dictated (android/app/src/main/assets/calligraphy/hand.bin, read by Calligraphy.kt) from
two typefaces: the small letters, digits and signs of Pinyon Script, and the plainer capitals of Petit Formal Script, slanted alike.

A typeface knows outlines, a pen needs the way it takes. training/calligraphy/strokes.txt says in which order and direction a hand
writes each character and roughly where. For each stroke this script finds a smooth curve (a cubic B-spline of x, y and half the
width) whose ink matches the outline of the typeface, to about a thousandth of the size of a letter. Then it presses harder on the
shades, as thin letters look thinner on a screen than on paper.

The typefaces are pinned by checksum and cached in training/data/calligraphy. They and what is made of them are under the SIL Open
Font License (assets/calligraphy/OFL.txt). It needs numpy, scipy, shapely, fonttools and brotli and takes about a minute:

  python3 training/make_calligraphy.py [--sheet comparison.svg]

hand.bin, all numbers big endian, in units of 2048 to the em, y upwards from the baseline:

  "HAND"  u8 version  u16 characters
  for each character   u16 code  i16 advance  i16 middle, where an accent belongs  u8 joins the next letter  u8 strokes
    for each stroke    u8 flags (1 starts and 2 ends with a level cut, 4 way out, 8 late)  u8 points
      for each point   i16 x  i16 y  u8 half of the width, in half units
  for each character   u8 pairs, for each pair u8 index of the character that follows  i8 correction of the advance, in 6 units
"""

import hashlib
import io
import math
import os
import pathlib
import struct
import sys
import tarfile
import urllib.request

os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")

import numpy as np
import shapely
from fontTools.pens.basePen import decomposeQuadraticSegment
from fontTools.pens.recordingPen import DecomposingRecordingPen
from fontTools.ttLib import TTFont
from scipy.interpolate import BSpline
from scipy.ndimage import gaussian_filter1d
from scipy.spatial import cKDTree
from shapely.geometry import MultiPolygon, Polygon
from shapely.ops import unary_union

ROOT = pathlib.Path(__file__).resolve().parent.parent
CACHE = ROOT / "training/data/calligraphy"
STROKES = ROOT / "training/calligraphy/strokes.txt"
OUT = ROOT / "android/app/src/main/assets/calligraphy"

NPM = "https://registry.npmjs.org/@fontsource/"
SOURCES = {
    "pinyon": (
        NPM + "pinyon-script/-/pinyon-script-5.3.1.tgz",
        "package/files/pinyon-script-latin-400-normal.woff2",
        "3e1f69a201572cad4aabea7ccf720f093a7dbc005380b2a1b89e0b94476d3e42",
        "29f8e1ec512ca39afb6adc6e9d84e831b2e9a968ca5120c6d4f4b6e7b0141c71",
    ),
    "petit": (
        NPM + "petit-formal-script/-/petit-formal-script-5.3.1.tgz",
        "package/files/petit-formal-script-latin-400-normal.woff2",
        "15aca35ee16a8de0130b4ec764488af3d02ef7b90f5a3cd7407e2dc10e203d17",
        "380ee711461dc0e82f2d38c43cf8bbf9bccd2a703d1b916c6354d67f35ae349f",
    ),
}

# What comes from Petit Formal Script: the capitals of Pinyon Script are read as other letters (S as L) by who is not used to them.
PLAIN = "ABCDEFGHIJKLMNOPQRSTUVWXYZ&4z"
SLANT = math.tan(math.radians(17))
# Their heights at one size of Pinyon Script, relative to Petit Formal Script.
CAPITALS = 0.8757763975155279 * 2048
SMALL = 0.5689368770764119 * 2048

# Every small letter of Pinyon Script ends its way out here, behind its advance, and the next one takes over.
OUT_X, OUT_Y, OUT_RADIUS, OUT_ANGLE = 116, 390, 13.7, math.radians(49.5)
JOINS = "abcdefghijklmnopqrstuvwxyzACEGHJKLMNRUXYZ"
MARKS = {0x300: "`", 0x301: "\u00b4", 0x302: "\u02c6", 0x303: "\u02dc", 0x308: "\u00a8", 0x30A: "\u02da", 0x327: "\u00b8"}
STEP = 4.0
HAIRLINE = 14.0


def fetch():
    CACHE.mkdir(parents=True, exist_ok=True)
    fonts, licences = {}, {}
    for name, (url, member, font_sum, licence_sum) in SOURCES.items():
        archive = CACHE / url.rsplit("/", 1)[1]
        if not archive.exists():
            with urllib.request.urlopen(url) as response:
                archive.write_bytes(response.read())
        with tarfile.open(archive) as tar:
            font, licence = (tar.extractfile(m).read() for m in (member, "package/LICENSE"))
        for data, expected in ((font, font_sum), (licence, licence_sum)):
            if hashlib.sha256(data).hexdigest() != expected:
                sys.exit(f"{archive}: wrong checksum")
        fonts[name], licences[name] = TTFont(io.BytesIO(font)), licence.decode()
    return fonts, licences


# Outlines


def outline(fonts, char):
    """The ink of a character and its advance."""
    font, slant, scale = fonts["pinyon"], 0.0, 1.0
    if char in PLAIN:
        font, slant = fonts["petit"], SLANT
        scale = (SMALL if char == "z" else CAPITALS) / font["head"].unitsPerEm
    name = font.getBestCmap()[ord(char)]
    if char.isdigit() and font is fonts["pinyon"]:
        name += ".lf"
    glyphs = font.getGlyphSet()
    pen = DecomposingRecordingPen(glyphs)
    glyphs[name].draw(pen)
    rings, ring = [], []
    for operator, points in pen.value:
        if operator == "moveTo":
            ring = [points[0]]
        elif operator == "lineTo":
            ring.append(points[0])
        elif operator == "qCurveTo":
            start = ring[-1]
            for control, end in decomposeQuadraticSegment(points):
                for i in range(1, 13):
                    t = i / 12
                    ring.append(tuple((1 - t) ** 2 * start[d] + 2 * t * (1 - t) * control[d] + t * t * end[d] for d in (0, 1)))
                start = end
        elif operator == "closePath":
            rings.append(np.array(ring, float) @ np.array([[scale, 0], [scale * slant, scale]]))
        else:
            sys.exit(f"{char}: {operator} in the outline")
    ink, holes = [], []
    for ring in rings:
        x, y = ring.T
        turn = np.sum(x * np.roll(y, -1) - y * np.roll(x, -1))
        (ink if turn < 0 else holes).append(shapely.make_valid(Polygon(ring)))
    shape = unary_union(ink)
    if holes:
        shape = shape.difference(unary_union(holes))
    parts = [p for p in getattr(shape, "geoms", [shape]) if p.geom_type == "Polygon" and p.area > 50]
    return MultiPolygon(parts), glyphs[name].width * scale


class Outline:
    def __init__(self, shape):
        self.shape = shape
        points = []
        for part in shape.geoms:
            for ring in (part.exterior, *part.interiors):
                at = np.linspace(0, ring.length, max(8, int(ring.length / 6)), endpoint=False)
                points.append(shapely.get_coordinates(shapely.line_interpolate_point(ring, at)))
        self.points = np.concatenate(points)
        self.tree = cKDTree(self.points)
        shapely.prepare(shape)

    def depth(self, at):
        """How deep in the ink these places are, negative outside, and the way deeper."""
        distance, nearest = self.tree.query(at)
        sign = np.where(shapely.contains_xy(self.shape, at[:, 0], at[:, 1]), 1, -1)
        return distance * sign, (at - self.points[nearest]) / (distance[:, None] + 1e-6) * sign[:, None]


# Lines


def resample(line, step=STEP):
    along = np.r_[0, np.cumsum(np.hypot(*np.diff(line, axis=0).T))]
    keep = np.r_[True, np.diff(along) > 0]
    line, along = line[keep], along[keep]
    at = np.linspace(0, along[-1], max(2, int(along[-1] / step) + 1))
    return np.stack([np.interp(at, along, line[:, d]) for d in range(line.shape[1])], 1)


def smooth(line, sigma):
    if len(line) < 5:
        return line
    before, after = 2 * line[0] - line[1:40][::-1], 2 * line[-1] - line[-40:-1][::-1]
    return gaussian_filter1d(np.r_[before, line, after], sigma, axis=0)[len(before) : len(before) + len(line)]


def basis(count, at):
    """The weights of the points of a clamped, uniform, cubic B-spline. Calligraphy.kt has the same."""
    degree = min(3, count - 1)
    knots = np.r_[[0] * degree, np.linspace(0, 1, count - degree + 1), [1] * degree]
    return BSpline.design_matrix(np.clip(at, 0, 1 - 1e-12), knots, degree).toarray()


class Stroke:
    def __init__(self, flags, line):
        self.starts_cut, self.ends_cut = "s" in flags, "e" in flags
        self.out, self.late = "x" in flags, "l" in flags
        self.line, self.cuts, self.points, self.given = line, [None, None], None, False

    def curve(self, count=None):
        n = len(self.points)
        return basis(n, np.linspace(0, 1, count or n * 16)) @ self.points

    def flags(self):
        return self.starts_cut | self.ends_cut << 1 | self.out << 2 | self.late << 3


def read_strokes():
    characters, current = {}, None
    for line in STROKES.read_text().splitlines():
        if not line.strip() or current is None and line.startswith("#"):
            continue
        if not line.startswith(" "):
            current = characters.setdefault(int(line[2:], 16) if line.startswith("U+") else ord(line), [])
            continue
        flags, *points = line.split()
        flags, given, radius = flags.partition("=")
        stroke = Stroke(flags, np.array([p.split(",") for p in points], float))
        if radius:
            a, b = stroke.line
            stroke.points = np.array([[*(a + (b - a) * t), float(radius)] for t in (0, 1 / 3, 2 / 3, 1)])
        elif given:
            stroke.points = stroke.line
        stroke.given = stroke.points is not None
        current.append(stroke)
    return characters


# Fitting


def prepare(stroke, others, outline):
    """A first guess of the curve: the given line, with its ends put right, and how deep in the ink it runs."""
    line = resample(stroke.line)
    radius = np.abs(outline.depth(line)[0])
    for end, cut in enumerate((stroke.starts_cut, stroke.ends_cut)):
        if end:
            line, radius = line[::-1], radius[::-1]
        if cut:
            # The middle of a stroke bends to a corner of its cut end. A hand goes straight on.
            half = radius[:45].max()
            near = outline.points[np.hypot(*(outline.points - line[0]).T) < 2.5 * half]
            above = line[0][1] > line[min(20, len(line) - 1)][1]
            level = near[:, 1].max() - 3 if above else near[:, 1].min() + 3
            rest = line[int(3 * half / STEP) + 1 :]
            way = rest[0] - rest[min(25, len(rest) - 1)]
            line = resample(np.r_[[rest[0] + way * (level - rest[0][1]) / way[1]], rest])
            stroke.cuts[end] = level
        elif len(line) >= 40:
            # The same where it begins or ends in another stroke.
            reach = max(22, 1.05 * np.abs(outline.depth(line[:12])[0]).max())
            if any(np.hypot(*(other - line[0]).T).min() < reach for other in others + ([line[60:]] if len(line) > 120 else [])):
                k = min(len(line) // 4, int(max(24, 1.1 * np.abs(outline.depth(line[:40])[0]).max()) / STEP))
                rest = line[k:]
                way = rest[0] - rest[min(12, len(rest) - 1)]
                line = resample(np.r_[[rest[0] + way / np.hypot(*way) * k * STEP * 0.8], rest])
        radius = np.abs(outline.depth(line)[0])
        if end:
            line, radius = line[::-1], radius[::-1]
    line = resample(smooth(line, 5))
    radius = gaussian_filter1d(np.maximum(np.abs(outline.depth(line)[0]), 6), 2, mode="nearest")
    for end in (0, 1):
        if stroke.cuts[end] is not None and len(radius) > 30:
            radius = radius[::-1].copy() if end else radius.copy()
            k = min(int(2 * radius[:60].max() / STEP), len(radius) // 3)
            radius[:k] = radius[k : k + 10].mean()
            radius = radius[::-1] if end else radius

    # More points where it bends or swells.
    n = len(line)
    if n < 6:
        count, at = 2 if n < 3 else 3, np.linspace(0, 1, max(6, n))
        old = np.linspace(0, 1, n)
        line, radius = np.stack([np.interp(at, old, line[:, d]) for d in (0, 1)], 1), np.interp(at, old, radius)
    else:
        way = smooth(np.gradient(line, axis=0), 3)
        bend = np.abs(gaussian_filter1d(np.gradient(np.unwrap(np.arctan2(way[:, 1], way[:, 0]))), 3, mode="nearest")) / STEP
        swell = np.abs(gaussian_filter1d(np.gradient(radius), 3, mode="nearest")) / STEP
        apart = np.minimum(np.clip(0.6 / (bend + 1e-6), 24, 170), np.clip(26 / (swell + 1e-6), 34, 190))
        apart = np.minimum(apart, 60 + np.minimum(np.arange(n), np.arange(n)[::-1]) * STEP * 0.6)
        density = gaussian_filter1d(1 / apart, 8, mode="nearest")
        at = np.r_[0, np.cumsum((density[1:] + density[:-1]) / 2 * STEP)]
        count = max(4, round(at[-1]) + 3)
        at /= at[-1]
    guess = np.c_[line, radius]
    weights, little = basis(count, at), 1e-3 * np.eye(count)
    even = np.stack([np.interp(np.linspace(0, 1, count), at, guess[:, d]) for d in range(3)], 1)
    stroke.points = np.linalg.solve(weights.T @ weights + little, weights.T @ guess + little @ even)
    stroke.first_ends = stroke.points[[0, -1], :2].copy()


def penalty(count, indices, factors):
    row = np.zeros(count)
    row[indices] = factors
    return row


def fit(strokes, outline, rounds=60):
    """
    Moves the points of all strokes at once until every place of the outline touches ink and no ink is outside, as smooth as can
    be. Each round is a linear least squares problem.
    """
    lines = [resample(s.line) for s in strokes]
    for i, stroke in enumerate(strokes):
        prepare(stroke, lines[:i] + lines[i + 1 :], outline)
        at = np.linspace(0, 1, max(8, len(stroke.points) * 10))
        n = len(stroke.points)
        stroke.weights = basis(n, at)
        stroke.slopes = basis(n, np.clip(at + 1e-4, 0, 1)) - basis(n, np.clip(at - 1e-4, 0, 1))
    offsets = np.cumsum([0] + [3 * len(s.points) for s in strokes])

    # Round ink cannot reach the corners of a level cut.
    reachable = np.ones(len(outline.points), bool)
    for stroke in strokes:
        for end in (0, 1):
            if stroke.cuts[end] is not None:
                x, _, radius = stroke.points[-end]
                reachable &= ~(
                    (np.abs(outline.points[:, 1] - stroke.cuts[end]) < max(14, 0.85 * radius))
                    & (np.abs(outline.points[:, 0] - x) < 2.6 * radius)
                )
    rim = outline.points[reachable]

    for _ in range(rounds):
        matrix, vector = np.zeros((offsets[-1], offsets[-1])), np.zeros(offsets[-1])
        ink = [s.weights @ s.points for s in strokes]
        everything = np.concatenate(ink)
        owner = np.concatenate([np.full(len(v), i) for i, v in enumerate(ink)])
        index = np.concatenate([np.arange(len(v)) for v in ink])
        distance = np.hypot(rim[:, None, 0] - everything[None, :, 0], rim[:, None, 1] - everything[None, :, 1])
        nearest = np.argmin(distance - everything[None, :, 2], 1)
        distance = distance[np.arange(len(rim)), nearest]
        miss = distance - everything[nearest, 2]
        trust = 1 / (1 + (miss / 25) ** 2)
        towards = (rim - everything[nearest, :2]) / (distance[:, None] + 1e-6)
        for i, stroke in enumerate(strokes):
            part = slice(offsets[i], offsets[i + 1])
            points, n = stroke.points, len(stroke.points)

            def add(rows, residual, weight):
                matrix[part, part] += (rows * weight[:, None]).T @ rows
                vector[part] -= (rows * weight[:, None]).T @ residual

            def prefer(dimension, row, weight):
                piece = slice(offsets[i] + dimension * n, offsets[i] + (dimension + 1) * n)
                matrix[piece, piece] += weight * np.outer(row, row)
                vector[piece] -= weight * row * (row @ points[:, dimension])

            mine = owner[nearest] == i
            if mine.any():
                w = stroke.weights[index[nearest[mine]]]
                add(np.c_[-towards[mine, 0, None] * w, -towards[mine, 1, None] * w, -w], miss[mine], trust[mine])

            way = stroke.slopes @ points[:, :2]
            way /= np.hypot(*way.T)[:, None] + 1e-9
            left = np.c_[-way[:, 1], way[:, 0]]
            all_of_it = np.ones(len(way), bool)
            edges = [(left, all_of_it), (-left, all_of_it)]
            for end, sign in ((0, -1), (-1, 1)):
                if stroke.cuts[end] is None:
                    tip = np.zeros(len(way), bool)
                    tip[end] = True
                    edges.append((np.repeat(sign * way[[end]], len(way), 0), tip))
            for direction, valid in edges:
                edge = ink[i][:, :2] + direction * ink[i][:, 2:]
                depth, deeper = outline.depth(edge)
                valid = valid & (depth < 0)
                for end in (0, 1):
                    if stroke.cuts[end] is not None:
                        above = points[-end][1] > points[end - 1][1]
                        valid &= edge[:, 1] < stroke.cuts[end] if above else edge[:, 1] > stroke.cuts[end]
                if valid.any():
                    w, g, d = stroke.weights[valid], deeper[valid], direction[valid]
                    rows = np.c_[g[:, :1] * w, g[:, 1:] * w, (g * d).sum(1)[:, None] * w]
                    add(rows, depth[valid], 0.6 / (1 + (depth[valid] / 25) ** 2))

            for dimension in range(3):
                piece = slice(offsets[i] + dimension * n, offsets[i] + (dimension + 1) * n)
                for order, weight in ((3, 0.10), (2, 0.004)) if dimension < 2 else ((2, 0.08),):
                    if n > order:
                        rows = np.diff(np.eye(n), order, axis=0)
                        matrix[piece, piece] += weight * rows.T @ rows
                        vector[piece] -= weight * rows.T @ rows @ points[:, dimension]
            for end in (0, 1):
                near = [n - 1 - k if end else k for k in range(min(n, 4))]
                if stroke.cuts[end] is None:
                    for dimension in (0, 1):
                        row = penalty(n, near[:1], [1])
                        prefer(dimension, row, 0.15)
                        k = offsets[i] + dimension * n + near[0]
                        vector[k] += 0.15 * stroke.first_ends[end, dimension]
                    # A hairline ends straight and as thin as it is.
                    if n > 5 and points[near[0], 2] < 20:
                        for dimension in range(3):
                            prefer(dimension, penalty(n, near[:3], [1, -1, 0] if dimension == 2 else [1, -1.5, 0.5]), 1.5)
                else:
                    for dimension in range(3):
                        prefer(dimension, penalty(n, near[:3], [1, -1, 0] if dimension == 2 else [1, -1.5, 0.5]), 30)
                        prefer(dimension, penalty(n, near[1:4], [1, -1, 0] if dimension == 2 else [1, -2, 1]), 30)
                    k = offsets[i] + n + near[0]
                    matrix[k, k] += 1e4
                    vector[k] += 1e4 * (stroke.cuts[end] - points[near[0], 1])
        matrix[np.diag_indices(offsets[-1])] += 0.3
        change = np.clip(np.linalg.solve(matrix, vector), -15, 15)
        for i, stroke in enumerate(strokes):
            stroke.points = stroke.points + change[offsets[i] : offsets[i + 1]].reshape(3, -1).T
            stroke.points[:, 2] = np.clip(stroke.points[:, 2], 3, 127)
    return math.sqrt(np.mean(miss**2)), np.abs(miss).max()


def refit(stroke, curve):
    """The same number of points for another curve."""
    along = np.r_[0, np.cumsum(np.hypot(*np.diff(curve[:, :2], axis=0).T))]
    old = stroke.curve(len(curve))
    n = len(stroke.points)
    # Parameters stay as they were spread over the length.
    before = np.r_[0, np.cumsum(np.hypot(*np.diff(old[:, :2], axis=0).T))]
    at = np.interp(along / along[-1], before / before[-1], np.linspace(0, 1, len(curve)))
    weights, little = basis(n, at), 1e-6 * np.eye(n)
    row = 1e3 * np.r_[[basis(n, np.array([t]))[0] for t in (0, 1)]]
    left = np.r_[weights, row]
    right = np.r_[curve, 1e3 * curve[[0, -1]]]
    stroke.points = np.linalg.solve(left.T @ left + little, left.T @ right + little @ stroke.points)


def lead_out(stroke):
    """Every way out ends at one height, in one direction and with one width."""
    curve = stroke.curve(600)
    high = OUT_Y if stroke.points[-1, 1] > OUT_Y else stroke.points[-1, 1]
    low = high - 110
    last = len(curve) - 1 - np.argmax(curve[::-1, 1] < low)
    curve = curve[: last + 1]
    way = curve[-1, :2] - curve[-6, :2]
    way /= np.hypot(*way)
    goal = np.array([math.cos(OUT_ANGLE), math.sin(OUT_ANGLE)])
    rise = OUT_Y - low
    # From the direction it has to the direction it needs.
    run = rise / ((way[1] / way[0] + goal[1] / goal[0]) / 2)
    length = math.hypot(run, rise)
    t = np.linspace(0, 1, 40)[1:, None]
    start, end = curve[-1, :2], curve[-1, :2] + [run, rise]
    bend = (
        (2 * t**3 - 3 * t**2 + 1) * start + (t**3 - 2 * t**2 + t) * way * length
        + (3 * t**2 - 2 * t**3) * end + (t**3 - t**2) * goal * length
    )
    radius = curve[-1, 2] + (OUT_RADIUS - curve[-1, 2]) * t
    refit(stroke, resample(np.r_[curve, np.c_[bend, radius]], 5.0))


def press(stroke, beside):
    """
    A pen presses harder than the typeface, which is made for paper: shades 1.3 times as wide, hairlines as they are. Less so in
    dots and in the round ends of strokes, and not where a turn would swallow its own inner edge.
    """
    points = stroke.points
    before = points[:, 2].copy()
    size = np.ptp(points[:, 0]) + np.ptp(points[:, 1])
    if size < 90:
        points[:, :2] = np.linspace(0.75 * points[0, :2] + 0.25 * points[-1, :2], 0.25 * points[0, :2] + 0.75 * points[-1, :2], len(points))
        points[:, 2] = 1.15 * np.median(before)
        return
    curve = stroke.curve(len(points) * 24)
    way = np.gradient(curve[:, :2], axis=0)
    speed = np.hypot(*way.T) + 1e-6
    bend = np.abs(np.gradient(np.unwrap(np.arctan2(way[:, 1], way[:, 0])))) / speed
    r = curve[:, 2]
    along = np.r_[0, np.cumsum(speed[1:])]
    gain = np.maximum(r * 1.42 - 5.7, np.minimum(r, 12)) - r
    # Balls at the ends.
    for end, cut, distance in ((0, stroke.starts_cut, along), (-1, stroke.ends_cut, along[-1] - along)):
        near = distance < 160
        if not cut and r[near].max() > 28 and r[end] > 20:
            gain = np.where(near, np.minimum(gain, 0.1 * r), gain)
    if along[-1] < 700:
        gain = 0.12 * r
    gain = np.minimum(gain, np.maximum(0.8 / (bend + 1e-6), HAIRLINE) - r)
    steps = max(1.0, 22 / speed.mean())
    gain = gaussian_filter1d(gain, steps, mode="nearest")
    n = len(points)
    weights, little = basis(n, np.linspace(0, 1, len(curve))), 1e-3 * np.eye(n)
    change = np.linalg.solve(weights.T @ weights + little, weights.T @ gain)
    points[:, 2] = np.clip(before + change, 3, 127)
    if beside:
        # Only to the right: on the left is the narrow gap to the stroke up.
        points[:, 0] += 1.29 * np.maximum(change, 0)


# Spacing


def ink_of(strokes):
    """The outline of the strokes as they will be drawn, for measuring."""
    parts = []
    for stroke in strokes:
        curve = stroke.curve()
        parts += [shapely.Point(x, y).buffer(r, 6) for x, y, r in curve]
        for a, b in zip(curve, curve[1:]):
            way = b[:2] - a[:2]
            left = np.array([-way[1], way[0]]) / (np.hypot(*way) + 1e-9)
            parts.append(shapely.MultiPoint([a[:2] + left * a[2], a[:2] - left * a[2], b[:2] - left * b[2], b[:2] + left * b[2]]).convex_hull)
    return unary_union(parts)


BANDS = np.arange(-300, 1650, 50)


def sides(shape):
    left, right = np.full(len(BANDS), np.inf), np.full(len(BANDS), -np.inf)
    x0, _, x1, _ = shape.bounds
    for i, y in enumerate(BANDS):
        band = shape.intersection(shapely.box(x0 - 1, y - 25, x1 + 1, y + 25))
        if not band.is_empty:
            left[i], _, right[i], _ = band.bounds
    return left, right


def spread(sides_, reach=1):
    left, right = sides_
    n = len(BANDS)
    near = [slice(max(0, i - reach), min(n, i + reach + 1)) for i in range(n)]
    return np.array([left[s].min() for s in near]), np.array([right[s].max() for s in near])


def optical(first, second, small, clearance=80):
    """The advance that puts even space between two characters: how far apart they are at each height, far apart counting as open."""
    gaps = spread(second)[0] - first[1]
    top = 760 if small else 1250
    seen = (BANDS >= 0) & (BANDS <= top)
    shift = 0.0
    gaps_seen = np.where(np.isfinite(gaps[seen]), gaps[seen], 1e6)
    if (gaps_seen < 1e5).any():
        low, high = -3000.0, 3000.0
        for _ in range(40):
            shift = (low + high) / 2
            if np.minimum(gaps_seen + shift, 330).mean() > 185:
                high = shift
            else:
                low = shift
    # Ascenders may come near what hangs over, not touch it.
    close = np.isfinite(gaps)
    if close.any():
        shift = max(shift, clearance - gaps[close & (BANDS >= -50) & (BANDS <= 1650)].min(initial=1e6))
    return shift


def kerning_of(font):
    """The pairs of Pinyon Script among the characters taken from it."""
    table = font["GPOS"].table
    pairs, lookups = {}, []
    for record in table.FeatureList.FeatureRecord:
        if record.FeatureTag == "kern":
            lookups = record.Feature.LookupListIndex
    def value(record):
        return getattr(record, "XAdvance", 0) or 0 if record else 0
    names = {name: code for code, name in font.getBestCmap().items() if code < 0x2100}
    names.update({name + ".lf": code for name, code in list(names.items()) if chr(code).isdigit()})
    for name in list(names):
        if chr(names[name]).isdigit() and not name.endswith(".lf"):
            del names[name]
    for index in lookups:
        done = set()
        for table_ in table.LookupList.Lookup[index].SubTable:
            table_ = getattr(table_, "ExtSubTable", table_)
            for a in table_.Coverage.glyphs:
                if a not in names:
                    continue
                if table_.Format == 1:
                    for record in table_.PairSet[table_.Coverage.glyphs.index(a)].PairValueRecord:
                        key = (names[a], names.get(record.SecondGlyph))
                        if key[1] and key not in done:
                            done.add(key)
                            pairs[key] = pairs.get(key, 0) + value(record.Value1)
                else:
                    row = table_.Class1Record[table_.ClassDef1.classDefs.get(a, 0)].Class2Record
                    for b in names:
                        key = (names[a], names[b])
                        if key not in done:
                            done.add(key)
                            pairs[key] = pairs.get(key, 0) + value(row[table_.ClassDef2.classDefs.get(b, 0)].Value1)
    return pairs


def fit_all(fonts, characters):
    """The strokes of every character as the typeface has them."""
    advances, shapes = {}, {}
    worst = 0
    for code, strokes in characters.items():
        char = MARKS.get(code, chr(code)) if code >= 0x300 and code < 0x370 else chr(code)
        shapes[code], advances[code] = outline(fonts, char)
        if strokes[0].points is not None:
            continue
        mean, most = fit(strokes, Outline(shapes[code]))
        worst = max(worst, most)
        print(f"{char} {mean:.1f} {most:.0f}", end="   ", flush=True)
    print(f"\nworst miss {worst:.0f} units")
    return advances, shapes


def finish(characters, advances, shapes):
    """Makes them the strokes of a pen, joined to each other. Returns their ink."""
    drawn = {}
    for code, strokes in characters.items():
        char = chr(code)
        if char in JOINS:
            way_out = next(s for s in strokes if s.out)
            lead_out(way_out)
            advances[code] = round(way_out.points[-1, 0]) - OUT_X
        if char in "kK":
            # The typeface leaves a gap too small to see on paper, and half a pixel on a phone. A pen would touch.
            arm, gap = (strokes[1], 34) if char == "k" else (strokes[2], 95)
            arm.points[-2:, 0] -= gap
        shift = 0
        if 0x300 <= code < 0x370:
            x0, _, x1, _ = shapes[code].bounds
            shift, advances[code] = -(x0 + x1) / 2, 0
        elif char == "z":
            # Its way in lies on the way out of the letter before.
            way_in = strokes[0].curve(400)
            shift = OUT_X - way_in[np.argmax(way_in[:, 1] > OUT_Y), 0]
            advances[code] += round(shift)
        for stroke in strokes:
            stroke.points[:, 0] += shift
            if stroke is strokes[0] and char in "adgq":
                # The bowl begins inside the stem.
                stroke.points[0, :2] += [10, -45]
            if not stroke.given:
                press(stroke, char in "mn" and not stroke.out)
        drawn[code] = ink_of(strokes)
    return drawn


def main():
    fonts, licences = fetch()
    characters = read_strokes()
    advances, shapes = fit_all(fonts, characters)
    build(characters, advances, shapes, fonts, licences)


def build(characters, advances, shapes, fonts, licences):
    drawn = finish(characters, advances, shapes)
    codes = sorted(characters)
    side = {code: sides(drawn[code]) for code in codes}
    known = kerning_of(fonts["pinyon"])
    pairs = {}
    for a in codes:
        for b in codes:
            if 0x300 <= a < 0x370 or 0x300 <= b < 0x370:
                continue
            first, second = chr(a), chr(b)
            if first in JOINS and second.islower():
                continue
            if first in PLAIN and first != "z" or second in PLAIN and second != "z":
                clearance = 130 if first in "0123456789.,:$" and second.isdigit() else 80
                kern = optical(side[a], side[b], second.islower(), clearance) - advances[a] + 60 * (second == "&")
            else:
                kern = known.get((a, b), 0)
                if first in ".,:" and second.isdigit():
                    kern = 90 if first == "," else 30
                elif first in "'\u2019" and second in "rsmtv":
                    kern -= 110
                elif first == "e" and second == "'":
                    kern -= 60
                elif first in ")]" and second in ".,":
                    kern -= 170
                elif second == "!" and first in "bdfhkl":
                    kern += 70
                elif first.isdigit() and second == "%" or first == "#":
                    kern += 90
                elif first.isdigit() and second.isdigit():
                    kern += 30 + 40 * (second == "5") + 20 * (first == "2")
                elif first.isdigit() and second == "/" or first == "/" and second.isdigit():
                    kern += 70
                elif first == "+" and second == "+":
                    kern += 60
            kern = max(-127, min(127, round(kern / 6)))
            if kern:
                pairs.setdefault(a, []).append((codes.index(b), kern))

    out = bytearray(b"HAND" + struct.pack(">BH", 1, len(codes)))
    for code in codes:
        shape = ink_of([s for s in characters[code] if not s.late and not s.out] or characters[code])
        low, high = (250, 550) if chr(code).islower() else (500, 900)
        band = shape.intersection(shapely.box(-5000, low, 5000, high))
        x0, _, x1, _ = band.bounds if not band.is_empty else shape.bounds
        middle = (x0 + x1) / 2 + 0.6 * (980 - (low + high) / 2)
        joins = chr(code) in JOINS
        out += struct.pack(">HhhBB", code, round(advances[code]), round(middle), joins, len(characters[code]))
        for stroke in characters[code]:
            out += struct.pack(">BB", stroke.flags(), len(stroke.points))
            for x, y, radius in stroke.points:
                out += struct.pack(">hhB", round(x), round(y), min(255, max(1, round(radius * 2))))
    for code in codes:
        row = pairs.get(code, [])
        out += struct.pack("B", len(row))
        for index, kern in row:
            out += struct.pack(">Bb", index, kern)
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "hand.bin").write_bytes(out)

    pinyon, petit = licences["pinyon"], licences["petit"]
    credit, text = pinyon.split("\n", 1)
    if petit.split("\n", 1)[1] != text:
        sys.exit("The licences differ")
    (OUT / "OFL.txt").write_text(
        "hand.bin holds pen strokes that training/make_calligraphy.py derived from two typefaces, changed by it: the small letters,\n"
        "digits and signs of Pinyon Script and the capitals of Petit Formal Script. It is under the same licence as they are.\n\n"
        + credit + "\n" + petit.split("\n", 1)[0] + "\n" + text
    )
    print(f"{len(codes)} characters, {sum(map(len, pairs.values()))} pairs, {len(out)} bytes")

    if "--sheet" in sys.argv:
        sheet(characters, shapes, pathlib.Path(sys.argv[sys.argv.index("--sheet") + 1]))


def sheet(characters, shapes, path):
    """The typefaces in red under the strokes, half transparent, to look at."""
    parts, x, y = [], 0, 0
    for code, strokes in characters.items():
        x0, _, x1, _ = shapes[code].bounds
        if x + x1 - x0 > 16000:
            x, y = 0, y + 2700
        parts.append(f'<g transform="translate({x - x0 + 100:.0f} {y + 1800})"><g transform="scale(1 -1)">')
        for part in shapes[code].geoms:
            rings = "".join("M" + "L".join(f"{a:.0f} {b:.0f}" for a, b in ring.coords) + "Z" for ring in (part.exterior, *part.interiors))
            parts.append(f'<path fill="#e00000" fill-rule="evenodd" d="{rings}"/>')
        for part in getattr(ink_of(strokes), "geoms", [ink_of(strokes)]):
            rings = "".join("M" + "L".join(f"{a:.0f} {b:.0f}" for a, b in ring.coords) + "Z" for ring in (part.exterior, *part.interiors))
            parts.append(f'<path fill="#0030c0" opacity=".6" fill-rule="evenodd" d="{rings}"/>')
        parts.append("</g></g>")
        x += x1 - x0 + 200
    path.write_text(f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16200 {y + 2700}">' + "".join(parts) + "</svg>")


if __name__ == "__main__":
    main()
