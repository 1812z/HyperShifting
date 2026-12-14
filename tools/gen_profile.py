"""Generate the Java and native app-to-island profiles from the same frame measurements.

Run without arguments to generate both module sources. Use --check to verify them.
The original `gen_profile.py <ios_profile.json> <out.java>` form writes only Java.
"""
import argparse
import json
from pathlib import Path


MODULE = Path(__file__).resolve().parents[1]
DEFAULT_JSON = MODULE.parent / 'analysis/video/ios_profile.json'
MOTION_JSON = MODULE.parent / 'island-motion.json'
DEFAULT_JAVA = MODULE / 'app/src/main/java/dev/island/iosanim/anim/IosProfile.java'
DEFAULT_HEADER = MODULE / 'app/src/main/cpp/ios_profile.h'
INTERVALS = 40  # 4 samples per 30 Hz real-time interval, approximately 120 Hz
NATIVE_FIELDS = ('scale', 'offsetX', 'offsetY', 'aspect', 'stretchY',
                 'rightX', 'leftX', 'rightAngle', 'leftAngle')


def lerp(start, end, fraction):
    return start + (end - start) * fraction


def interpolate(series, position):
    index = min(int(position), len(series) - 2)
    return lerp(series[index], series[index + 1], position - index)


def side_motion(rows, phase):
    position = phase * (len(rows) - 1)
    centers = [row[1] - rows[0][1] for row in rows]
    angles = [row[2] for row in rows]
    return interpolate(centers, position), interpolate(angles, position)


def measured_stretch(calibration, effects, source_height):
    # A bottom-anchored app leaves the space below the playback row visible
    # after the top has been clipped. Preserve the last fit once the row vanishes.
    play = effects['play_center_y_px']
    source_gap = source_height - play[0]
    stretch = []
    for i, (_, _, width, _, _, bottom) in enumerate(calibration['straight']):
        if bottom is None:
            stretch.append(1.0)
        elif i < len(play):
            stretch.append((bottom - play[i]) / (source_gap * width / effects['reference_width']))
        else:
            stretch.append(stretch[-1])
    return stretch


def build_samples(profile, calibration, effects=None):
    start = profile['start_rect_px']
    end = profile['end_rect_px']
    width0, height0 = start['width'], start['height']
    width1, height1 = end['width'], end['height']
    center_y1 = end['top'] + height1 / 2
    straight = calibration['straight']
    stretch = measured_stretch(calibration, effects, height0) if effects else None
    # Match the slowed take to the measured real-time frames. Optical-flow artifacts in
    # this edit make the slowed clip unsuitable as an independent clock.
    slow = {row['frame']: row['width_px'] for row in profile['curves_raw']}
    slow.update({frame: width for frame, width, _ in calibration['slow_tail']})
    slow[straight[0][1]] = width0
    slow[straight[-1][1]] = slow[max(slow)]
    first = min(slow)
    slow_width = [slow[n] for n in range(first, max(slow) + 1)]
    samples = []
    for i in range(INTERVALS + 1):
        t = i / INTERVALS
        frame = t * (len(straight) - 1)
        index = min(int(frame), len(straight) - 2)
        a, b = straight[index:index + 2]
        u = frame - index
        slow_frame = lerp(a[1], b[1], u)
        slow_a = interpolate(slow_width, a[1] - first)
        slow_b = interpolate(slow_width, b[1] - first)
        slow_w = interpolate(slow_width, slow_frame - first)
        # Retain the undershoot until the window has disappeared behind the pill.
        if index == len(straight) - 2 and i < INTERVALS:
            width = a[2] + slow_w - slow_a
        elif slow_a > slow_b:
            width = lerp(a[2], b[2], (slow_a - slow_w) / (slow_a - slow_b))
        else:
            width = lerp(a[2], b[2], u)
        center_x = lerp(a[3], b[3], u)
        top = lerp(a[4], b[4], u)
        full_height = width * height0 / width0
        bottom_a = a[5] if a[5] is not None else a[4] + a[2] * height0 / width0
        bottom_b = b[5] if b[5] is not None else b[4] + b[2] * height0 / width0
        height = full_height if b[5] is None else min(full_height, lerp(bottom_a, bottom_b, u) - top)
        width_progress = (width0 - width) / (width0 - width1)
        top_progress = min(1.0, width_progress)
        crop = (full_height - height) / (full_height - width * height1 / width1)
        crop = max(0.0, min(1.0, crop))
        fade_start = calibration['last_opaque_fraction']
        right_x, right_degrees = side_motion(calibration['right'], t)
        left_x, left_degrees = side_motion(calibration['left'], t)
        samples.append({
            'width': width_progress,
            'left': (center_x - width / 2) / end['left'],
            'top': top_progress,
            'centerY': (height0 / 2 - top - height / 2) / (height0 / 2 - center_y1),
            'radius': top_progress,  # blurred corners preclude a pixel-accurate radius fit
            'crop': crop,
            'alphaFade': max(0.0, (t - fade_start) / (1 - fade_start)),
            'topOffset': (top - top_progress * end['top']) / height0,
            'sideOffset': (right_x - left_x) / (2 * width0),
            'rotationDeg': (right_degrees - left_degrees) / 2,
            'scale': width / width0,
            'offsetX': (center_x - width0 / 2) / width0,
            'offsetY': top / height0,
            'aspect': height / width,
            'stretchY': interpolate(stretch, frame) if stretch else 1.0,
            'rightX': right_x / width0,
            'leftX': left_x / width0,
            'rightAngle': right_degrees,
            'leftAngle': left_degrees,
        })
    return samples


def literal(value):
    return f'{value:.7f}f'


def array_lines(values, indent):
    return ',\n'.join(indent + ', '.join(literal(value) for value in values[i:i + 6])
                       for i in range(0, len(values), 6))


def generate_java(profile, calibration, samples, duration):
    spring = calibration['spring']
    pill = profile['pill']
    fields = ('width', 'left', 'centerY', 'top', 'topOffset', 'radius', 'crop', 'alphaFade',
              'sideOffset', 'rotationDeg')
    curves = []
    for field in fields:
        values = array_lines([sample[field] for sample in samples], '            ')
        curves.append(f'    public final Curve {field} = Curve.of(\n{values});')
    curve_text = '\n\n'.join(curves)
    return f'''package dev.island.iosanim.anim;

/**
 * Generated by tools/gen_profile.py from ios_profile.json and entry_calibration.json.
 * Width and left travel past the target as the app slips under the pill. The final
 * hidden sample restores the exact destination. Offsets use screen height (top) and
 * width (side). Rotation is clockwise in degrees for a rightward gesture.
 */
public final class IosProfile {{
    private static final IosProfile MEASURED = new IosProfile();

    public final float durationMs = {duration}.0f;
    public final SpringModel spring = new SpringModel({spring['damping']}, {spring['response_seconds']});
    public final float cropStartProgress = 0.9f;
    public final float alphaFadeStartProgress = 1.0f;
    public final float pillWidthDp = {pill['width_dp']}f;
    public final float pillHeightDp = {pill['height_dp']}f;

{curve_text}

    private IosProfile() {{}}

    public static IosProfile load() {{
        return MEASURED;
    }}
}}
'''


def effect_points(times, values):
    return '\n'.join(f'        {{{literal(time)}, {literal(value)}}},'
                     for time, value in zip(times, values, strict=True))


def opacity_points(track, duration):
    # Keep the opaque hold. Densely sample the short inferred fade with monotone
    # Hermite interpolation so 120 Hz displays see a continuous hand-off.
    points = [(row[0], row[7]) for row in track['P']]
    first, last = points[0][0], points[-1][0]
    slopes = [(b - a) / (fb - fa) for (fa, a), (fb, b) in zip(points, points[1:])]
    tangents = [0.0]
    for left, right in zip(slopes, slopes[1:]):
        tangents.append(2 * left * right / (left + right) if left * right > 0 else 0.0)
    tangents.append(0.0)
    times, values = [], []
    for i, ((fa, a), (fb, b)) in enumerate(zip(points, points[1:])):
        if a == b:
            continue
        span = fb - fa
        for step in range(4):
            t = step / 4
            times.append((fa - first + span * t) * duration / (last - first))
            value = lerp(a, b, t * t * (3 - 2 * t))
            value += t * (1 - t) * span * ((1 - t) * tangents[i] - t * tangents[i + 1])
            values.append(value)
    return effect_points(times + [duration], values + [points[-1][1]])


def impact_samples(track):
    # The recording bubble splits off near 600 ms. Stop at that boundary and let
    # the measured outward motion control the subsequent width independently.
    rows = [row for row in track['I'] if row[0] <= track['splitOrJoin']]
    if any(row[0] != track['start'] + i for i, row in enumerate(rows)):
        raise ValueError('Expected contiguous frame indices for up.I')
    initial_height = rows[0][4] - rows[0][3]
    initial_center = (rows[0][3] + rows[0][4]) / 2
    widths = [row[2] - row[1] for row in rows]
    minimum = min(widths)
    narrowest = widths.index(minimum)
    samples = []
    for i, row in enumerate(rows):
        width = widths[i] / minimum if i < narrowest else 1.0
        height = (row[4] - row[3]) / initial_height
        offset = ((row[3] + row[4]) / 2 - initial_center) / initial_height
        samples.append((width, height, offset))
    # The split frame differs from rest by just one pixel in the measured top edge.
    samples[-1] = (1.0, 1.0, 0.0)
    return '\n'.join('        {' + ', '.join(map(literal, sample)) + '},' for sample in samples)


def generate_header(calibration, samples, duration, effects, motion):
    spring = calibration['spring']
    up = motion['tracks']['up']
    impact_intervals = up['splitOrJoin'] - up['start']
    settle = round(impact_intervals * 1000 / motion['fps'])
    if effects['first_frame'] != calibration['straight'][0][0] or effects['video'] != calibration['video']:
        raise ValueError('Window and effect samples must share the same video and starting frame')
    times = [pts - effects['pts_ms'][0] for pts in effects['pts_ms']]
    sigmas = effects['blur_sigma_px']
    blur = effect_points(times[:len(sigmas)], sigmas)
    start, end = (frame - effects['first_frame'] for frame in effects['open_frames'])
    widths = effects['pill_width_px'][start:end + 1]
    progress = [(width - widths[0]) / (widths[-1] - widths[0]) for width in widths]
    opening = effect_points(times[start:end + 1], progress)
    fields = '\n'.join(f'    float {name};' for name in NATIVE_FIELDS)
    rows = '\n'.join('    {' + ', '.join(literal(s[name]) for name in NATIVE_FIELDS) + '},'
                     for s in samples)
    blend = '\n'.join(f'        a.{k} + (b.{k} - a.{k}) * fraction,' for k in NATIVE_FIELDS)
    return f'''// Generated by tools/gen_profile.py from ios_profile.json, entry_calibration.json,
// entry_effects.json and island-motion.json.
#pragma once

namespace island::profile {{

inline constexpr float kDurationMs = {duration}.0f;
inline constexpr float kSettleMs = {settle}.0f;
inline constexpr float kReferenceWidth = {literal(effects['reference_width'])};
inline constexpr float kOpenEndMs = {times[end]}.0f;
inline constexpr float kMinPillWidthRatio = {literal(widths[0] / widths[-1])};
inline constexpr float kDampingRatio = {literal(spring['damping'])};
inline constexpr float kResponseSeconds = {literal(spring['response_seconds'])};

// Scale and signed center offsets use screen width. offsetY is the top edge in
// screen heights. aspect is visible height / width, stretchY scales the content.
// Each side trace already includes its own sign. Positive angles turn clockwise.
struct Sample {{
{fields}
}};

inline constexpr Sample kSamples[] = {{
{rows}
}};
inline constexpr int kIntervals = {len(samples) - 1};

inline Sample sample(float t) {{
    if (!(t > 0.0f)) return kSamples[0];
    if (t >= 1.0f) return kSamples[kIntervals];
    const float position = t * kIntervals;
    const int index = static_cast<int>(position);
    const float fraction = position - index;
    const Sample& a = kSamples[index];
    const Sample& b = kSamples[index + 1];
    return {{
{blend}
    }};
}}

// The hidden hand-off sample snaps back to the island width. Only the first
// descending branch describes the visible app at release.
inline float phaseForScale(float scale) {{
    if (!(scale < kSamples[0].scale)) return 0.0f;
    for (int i = 1; i < kIntervals; ++i) {{
        const float before = kSamples[i - 1].scale;
        const float after = kSamples[i].scale;
        if (after <= scale && before > after) {{
            return (i - 1 + (before - scale) / (before - after)) / kIntervals;
        }}
    }}
    return static_cast<float>(kIntervals - 1) / kIntervals;
}}

// The 60 Hz up.I track supplies the main pill's silhouette during absorption.
// Width is relative to the narrowest main pill. Height and vertical displacement
// are in units of the initial height, with positive displacement pointing down.
struct Impact {{ float width, height, offsetY; }};

inline Impact impactAt(float timeMs) {{
    static constexpr Impact points[] = {{
{impact_samples(up)}
    }};
    constexpr int intervals = {impact_intervals};
    if (!(timeMs > 0.0f)) return points[0];
    const float position = timeMs / kSettleMs * intervals;
    if (position >= intervals) return points[intervals];
    const int index = static_cast<int>(position);
    const float u = position - index;
    const auto& a = points[index];
    const auto& b = points[index + 1];
    return {{a.width + (b.width - a.width) * u,
            a.height + (b.height - a.height) * u,
            a.offsetY + (b.offsetY - a.offsetY) * u}};
}}

inline float pillWidthAtImpact(float timeMs) {{
    return impactAt(timeMs).width;
}}

inline float pillHeightScale(float timeMs) {{
    return impactAt(timeMs).height;
}}

inline float pillCenterOffsetY(float timeMs) {{
    return impactAt(timeMs).offsetY;
}}

// All effect tracks share the same flight clock, in milliseconds.
struct EffectPoint {{ float timeMs, value; }};

template <int N>
inline float sampleEffect(const EffectPoint (&points)[N], float timeMs) {{
    if (!(timeMs > points[0].timeMs)) return points[0].value;
    for (int i = 1; i < N; ++i) {{
        const auto& a = points[i - 1];
        const auto& b = points[i];
        if (timeMs <= b.timeMs) {{
            const float u = (timeMs - a.timeMs) / (b.timeMs - a.timeMs);
            return a.value + (b.value - a.value) * u;
        }}
    }}
    return points[N - 1].value;
}}

// The short fade beneath the island is estimated in up.P, frames 381–401.
inline float appOpacity(float timeMs) {{
    static constexpr EffectPoint points[] = {{
{opacity_points(up, duration)}
    }};
    return sampleEffect(points, timeMs);
}}

// Gaussian sigma in reference screen pixels. The caller clears blur on hand-off.
inline float blurSigma(float timeMs) {{
    static constexpr EffectPoint points[] = {{
{blur}
    }};
    return sampleEffect(points, timeMs);
}}

// Expand only after the main pill has absorbed the app and reached its narrowest width.
inline float pillOpenProgress(float timeMs) {{
    static constexpr EffectPoint points[] = {{
{opening}
    }};
    return sampleEffect(points, timeMs);
}}

}}  // namespace island::profile
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path, nargs='?', default=DEFAULT_JSON)
    parser.add_argument('java', type=Path, nargs='?')
    parser.add_argument('header', type=Path, nargs='?')
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    profile = json.loads(args.source.read_text(encoding='utf-8'))
    calibration = json.loads(args.source.with_name('entry_calibration.json').read_text(encoding='utf-8'))
    frames = calibration['straight']
    duration = round(1000 * (frames[-1][0] - frames[0][0]) / calibration['fps'])
    effects = None
    if args.header or not args.java:
        effects = json.loads(args.source.with_name('entry_effects.json').read_text(encoding='utf-8'))
    samples = build_samples(profile, calibration, effects)
    outputs = {args.java or DEFAULT_JAVA: generate_java(profile, calibration, samples, duration)}
    if effects is not None:
        motion = json.loads(MOTION_JSON.read_text(encoding='utf-8'))
        outputs[args.header or DEFAULT_HEADER] = generate_header(calibration, samples, duration, effects, motion)
    for path, code in outputs.items():
        if args.check:
            if not path.exists() or path.read_text(encoding='utf-8') != code:
                raise SystemExit(f'{path} requires regeneration')
            print('verified', path)
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(code, encoding='utf-8', newline='\n')
            print('wrote', path)


if __name__ == '__main__':
    main()
