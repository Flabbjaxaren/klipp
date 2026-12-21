"""Compare the two preview surfaces with all frames in Klipp's static SDR chart exports."""
import csv
import json
import sys
from pathlib import Path
from hdr_signal import measure


def bt709(patch):
    y, u, v = patch
    y = (y - 64) / 876
    r = y + .7874 * (v - 512) / 448
    b = y + .9278 * (u - 512) / 448
    g = (y - .2126 * r - .0722 * b) / .7152
    return [255 * min(1, max(0, x)) for x in (r, g, b)]


def preview(folder, source, kind):
    with (folder / f'{source}-{kind}.csv').open() as f:
        rows = [list(map(float, r)) for r in csv.reader(f)]
    if len(rows) != 20 or any(len(row) != 3 for row in rows):
        raise ValueError(f'Incomplete {source} {kind} capture')
    return rows


def delta(a, b):
    return max(abs(x-y) for p,q in zip(a,b) for x,y in zip(p,q))


def analyze(folder):
    result = {}
    for src in ('hlg','pq'):
        direct = preview(folder, src, 'preview')
        proxy = preview(folder, src, 'proxy')
        export = [[bt709(p) for p in f] for f in measure(folder / f'{src}-sdr.mp4', 'sdr', 30)]
        result[src] = dict(direct_proxy=delta(direct, proxy),
                           direct_export=max(delta(direct, f) for f in export),
                           proxy_export=max(delta(proxy, f) for f in export))
    result['gray_hlg_pq'] = delta(preview(folder, 'hlg','preview')[:10], preview(folder, 'pq','preview')[:10])
    print(folder, result)
    (folder/'preview.json').write_text(json.dumps(result, indent=2)+'\n')
    if result['gray_hlg_pq'] > 3:
        raise ValueError('The matched HLG and PQ gray patches differ by over three RGB codes')
    for src in ('hlg','pq'):
        if max(result[src].values()) > 4:
            raise ValueError(f'{src}: preview and export disagree by over four RGB codes')


if __name__ == '__main__':
    for folder in sys.argv[1:]:
        analyze(Path(folder))
