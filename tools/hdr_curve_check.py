"""Validate the shared video transform against decoded device output."""
import math
import re
import subprocess
import sys
from pathlib import Path

from hdr_grades import analyze_grades, light709
from hdr_preview import analyze as analyze_preview
from hdr_signal import measure, nits


def ramp_code(i):
    # Table 4 for a neutral 8-bit limited-range patch, then BT.2100 HLG.
    v = round(219 * min(i, 9) / 9) * 255 / 219
    power = (1.8712e-5*v*v - 2.7334e-3*v + 1.3141 if v <= 70
             else 2.8305e-6*v*v - 7.4622e-4*v + 1.2528)
    scene = (v**power / 1000)**2
    code = (math.sqrt(3*scene) if scene <= 1/12
            else .17883277*math.log(12*scene-.28466892)+.55991073)
    return 64 + 876*code



def check_film_pairs(folder):
    # Compare patch means across the cut, excluding the first and last three frames.
    # Wide film intentionally retains HDR highlights above the SDR reference white.
    for source in ('hlg', 'pq'):
        for mode in ('film', 'full', 'match', 'sdr', 'wide'):
            frames = measure(folder/f'{source}-pair-{mode}.mp4',
                             'sdr' if mode == 'sdr' else 'hlg', 60)
            count = 6 if mode == 'wide' else 20
            def mean(start, patch, channel):
                return sum(f[patch][channel] for f in frames[start+3:start+27])/24
            worst = max(abs(mean(0, i, c)-mean(30, i, c))
                        for i in range(count) for c in range(3))
            print(source, mode, 'film pair max code difference', round(worst, 2))
            if mode == 'wide':
                # Compare colour independently of restored HDR luminance.
                def ratios(start, patch):
                    rgb = light709([mean(start, patch, c) for c in range(3)])
                    return [value / sum(rgb) for value in rgb]
                error = max(abs(a-b) for i in range(10, 20)
                            for a, b in zip(ratios(0, i), ratios(30, i)))
                if error > 0.03:
                    raise ValueError(f'{source} film hue shifted: normalized RGB error {error}')
            if worst > 8:
                raise ValueError(f'{source} {mode} mismatched film renders')


def check_dolby(folder):
    for source in ('hlg', 'pq'):
        reference = measure(folder/f'{source}-hlg.mp4', 'hlg', 30)
        for route in ('vision', 'roundtrip'):
            path = folder/f'{source}-{route}.mp4'
            actual = measure(path, 'hlg', 30)
            worst = max(abs(a-b) for ref, out in zip(reference, actual)
                        for x, y in zip(ref, out) for a, b in zip(x, y))
            if worst > 8:
                raise ValueError(f'{path} HLG base layer differs by {worst} codes')
            if route == 'vision':
                stream = subprocess.check_output(['ffmpeg', '-v', 'error', '-i', str(path),
                    '-map', '0:v:0', '-c', 'copy', '-bsf:v', 'hevc_mp4toannexb', '-f', 'hevc', '-'])
                # Each of the 30 chart frames should have a Dolby Vision RPU NAL.
                count = sum(len(nal) > 2 and ((nal[0] >> 1) & 63) == 62
                            for nal in re.split(b'\x00\x00\x01', stream))
                if count != 30:
                    raise ValueError(f'{path} expected 30 RPUs, found {count}')
            print(source, route, 'max 10-bit difference', round(worst, 2))


def check_white(folder, fmt):
    def ramp(name, target):
        frames = measure(folder/f'white-{name}-{target}.mp4', 'sdr' if target == 'sdr' else 'hlg', 30)
        return [sum(f[i][0] for f in frames[3:27])/24 for i in range(20)]

    film = ramp('film', fmt)
    for name in ('film', 'full', 'wide'):
        y = film if name == 'film' else ramp(name, fmt)
        print(fmt, name, 'SDR film highlights in cd/m²', [round(nits(v, 'hlg'), 1) for v in y[-5:]])
        if y[-1]-y[-5] < 30 or min(b-a for a,b in zip(y[-5:], y[-4:])) <= 2:
            raise ValueError(f'{fmt} {name} lost highlight separation')
        if name == 'wide' and max(abs(a-b) for a,b in zip(y,film)) > 3:
            raise ValueError(f'{fmt} HDR film toggle changed SDR input')
    for name in ('log', 'apple', 'slog3'):
        source = ramp(name, 'sdr')
        output = ramp(name, fmt)
        # Compare the same film stock at low exposure, then check the
        # brightest patches for preserved scene detail above diffuse white.
        for a,b in zip(output[:5], source[:5]):
            if abs(nits(a, 'hlg') - 203*(max(0,b-64)/876)**2.4) > 3:
                raise ValueError(f'{fmt} {name} film shadows or midtones shifted')
        if nits(output[-1], 'hlg') < 300 or output[-1]-output[10] < 15:
            raise ValueError(f'{fmt} {name} film lost Log highlights')
        if any(b < a-2 for a,b in zip(output[6:],output[7:])):
            raise ValueError(f'{fmt} {name} reversed highlights')
        print(fmt, name, 'Log highlights in cd/m²', [round(nits(y,'hlg'),1) for y in output[6::3]])
    plain = ramp('plain', fmt)
    for name, tolerance in [('off', 4), ('low', 8)]:
        if max(abs(a-b) for a,b in zip(plain, ramp(name, fmt))) > tolerance:
            raise ValueError(f'{fmt} discontinuous film mix near zero')
    if not plain[-1] > ramp('mix', fmt)[-1] > film[-1]:
        raise ValueError(f'{fmt} non-monotone white at half strength')
    for a,b in zip(film[:6], ramp('film', 'sdr')[:6]):
        if abs(nits(a, 'hlg') - 203*(max(0,b-64)/876)**2.4) > 2.5:
            raise ValueError(f'{fmt} film midtones shifted')


def check(folder):
    if (folder/'curve.txt').read_text().strip() != '-video2446a1':
        raise ValueError('Unexpected video transform version')
    frames = measure(folder/'sdr-hlg.mp4', 'hlg', 30)
    for frame in frames:
        for i, (y, u, v) in enumerate(frame):
            # Allow for quantization of the 8-bit AVC source and HEVC output.
            if abs(y-ramp_code(i)) > 7 or max(abs(u-512), abs(v-512)) > 3:
                raise ValueError(f'SDR ramp patch {i} outside tolerance: {y}, {u}, {v}')
    print('SDR ramp in cd/m²', [round(nits(y,'hlg'), 1) for y, _, _ in frames[0][:10]])
    if (folder/'HdrRoundTripTest.log').exists():
        check_dolby(folder)
        check_white(folder, "dv")
    check_white(folder, "hlg")
    check_film_pairs(folder)
    analyze_preview(folder)
    analyze_grades(folder, wide=True, wide_film=True, film_preview=True)


if __name__ == '__main__':
    for folder in sys.argv[1:]:
        check(Path(folder))
