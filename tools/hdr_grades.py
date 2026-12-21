"""Measure changes in the static BT.2100 chart between graded video and its freeze."""
import json
import statistics
import sys
from pathlib import Path
from hdr_signal import analyze, levels, measure, nits, tags


def light709(yuv):
    y,u,v = yuv
    y = (y-64)/876
    r = y + .7373*(v-512)/448
    b = y + .9407*(u-512)/448
    g = (y-.2627*r-.0593*b)/.678
    s = [(nits(64+876*val,'hlg')/1000)**(1/1.2) for val in (r,g,b)]
    k = (.2627*s[0]+.678*s[1]+.0593*s[2])**.2 * 1000
    return [k*sum(a*b for a,b in zip(row,s)) for row in (
        (1.6605,-.5876,-.0729),(-.1246,1.1329,-.0083),(-.0182,-.1006,1.1188))]

def compare_film_preview(folder, src, rows):
    """Compare measured RGB below the highlight knee, with 203 nits as SDR white."""
    from hdr_preview import preview
    capture = preview(folder, src, 'film-preview')
    deltas = []
    for i, row in enumerate(rows):
        if i < len(levels):
            if levels[i] > 203:
                continue
        elif max(light709(row['original'])) > 203:
            continue
        for key in ('video', 'still'):
            rgb = [255*(max(0, v)/203)**(1/2.4) for v in light709(row[key])]
            deltas.append(max(abs(x-y) for x,y in zip(capture[i], rgb)))
    print(src, 'film vs preview, patches', len(deltas)//2, 'max RGB error', round(max(deltas), 3))
    if max(deltas) > 4:
        raise ValueError(f'{src}: film midtones differ from SDR preview by more than four RGB codes')


def analyze_grades(folder, wide=False, wide_film=False, film_preview=False):
    # Verify source files and the ungraded controls before testing the grades.
    analyze(folder)
    results = {}
    errors = []
    for src in tags:
        base = measure(folder/f'{src}-hlg.mp4', 'hlg', 30)
        for grade in ('identity', 'sat', 'lut', 'hsl', 'drt', 'film'):
            name = f'{src}-{grade}'
            frames = measure(folder/f'{name}.mp4', 'hlg', 60)
            rows = []
            for i in range(20):
                def means(group):
                    return [statistics.mean(f[i][ch] for f in group) for ch in range(3)]
                video, still = means(frames[:30]), means(frames[30:])
                diff = max(abs(a-b) for a,b in zip(video,still))
                worst = max(abs(frames[j][i][ch]-frames[j+30][i][ch]) for j in range(30) for ch in range(3))
                original = means(base)
                row = dict(patch=i, original=original, video=video, still=still, mean_delta=diff, worst_delta=worst)
                if i < len(levels):
                    row.update(nominal=levels[i], video_nits=nits(video[0],'hlg'), still_nits=nits(still[0],'hlg'))
                # Compare code values. Creative transformations are not identity tests.
                if worst > 3:
                    errors.append(f'{name} patch {i}: freeze delta {worst:.2f}')
                if i < len(levels) and (grade == 'sat' or (wide and grade == 'hsl')):
                    delta = max(abs(f[i][0]-original[0]) for f in frames)
                    if delta > 3:
                        errors.append(f'{name} patch {i}: neutral Y changed by {delta:.2f}')
                if wide and grade == 'identity':
                    err = max(abs(f[i][ch] - original[ch]) for f in frames for ch in range(3))
                    if err > 3:
                        errors.append(f'{name} patch {i}: identity LUT error {err:.2f}')
                if i < len(levels) and not wide and grade in ('identity', 'lut', 'hsl'):
                    if max(f[i][0] for f in frames) > 724:
                        errors.append(f'{name} patch {i}: above SDR white plus margin')
                rows.append(row)
            if max(r['video'][0] for r in rows[:10]) - min(r['video'][0] for r in rows[:10]) < 100:
                errors.append(f'{name}: grayscale collapsed')
            if wide and grade in ('hsl', 'lut'):
                change = max(abs(x-y) for r in rows[10:] for x,y in zip(r['video'], r['original']))
                if change <= 3:
                    errors.append(f'{name}: no effect on color patches')
                if max(r['video'][0] for r in rows[:10]) <= 724:
                    errors.append(f'{name}: lost HDR highlights')
            if grade == 'film':
                highlights = [r['video'][0] for r in rows[5:10]]
                if highlights[-1] <= 724 or any(b-a < 3 for a,b in zip(highlights, highlights[1:])):
                    errors.append(f'{name}: compressed or reversed highlights {highlights}')
                if max(abs(x-y) for r in rows[10:] for x,y in zip(r['video'], r['original'])) <= 3:
                    errors.append(f'{name}: film has no effect on color patches')
            if film_preview and grade == 'film':
                compare_film_preview(folder, src, rows)
            results[name] = rows
            print(name, 'video/still', round(max(r['worst_delta'] for r in rows),2),
                  'gray', [round(r['video_nits'],1) for r in rows[:10]])
    (folder/'grades.json').write_text(json.dumps(results,indent=2)+'\n')
    if errors:
        raise ValueError('\n'.join(errors))


if __name__ == '__main__':
    analyze_grades(Path(sys.argv[1]), wide='--wide' in sys.argv[2:], wide_film='--wide-film' in sys.argv[2:],
                   film_preview='--film-preview' in sys.argv[2:])
