"""Generate BT.2100 patches or measure the phone exports. Run from repository root."""
import json
import math
import statistics
import subprocess
import sys
from pathlib import Path
from array import array

assets = Path(__file__).resolve().parents[1] / 'app/src/androidTest/assets/signals'
tags = {'pq': 'smpte2084', 'hlg': 'arib-std-b67'}
levels = [0, 1, 10, 50, 100, 203, 400, 600, 800, 1000]
# 5 columns, 4 rows. Bottom two rows are specified as nonlinear R'G'B' fractions.
colors = [(0.75,0.2,0.2), (0.2,0.75,0.2), (0.2,0.2,0.75), (0.7,0.6,0.4), (0.25,0.55,0.7)]
colors += [(.60,.20,.20), (.20,.60,.20), (.20,.20,.60), (.45,.32,.50), (.62,.56,.15)]
W, H = 640, 512

def nits(y, kind):
    v = max(0, (y-64)/876)
    if kind == 'pq':
        p = v**(32/2523)
        return 10000 * (max(0,p-3424/4096)/(2413/128-2392/128*p))**(16384/2610)
    scene = v*v/3 if v <= .5 else (math.exp((v-.55991073)/.17883277)+.28466892)/12
    return 1000*scene**1.2

def chart(kind):
    patches = [(min(range(64,941), key=lambda y: abs(nits(y,kind)-target)),512,512) for target in levels]
    for r,g,b in colors:
        y = .2627*r + .678*g + .0593*b
        patches.append((round(64+876*y), round(512+448*(b-y)/.9407), round(512+448*(r-y)/.7373)))
    return patches

def generate(kind):
    raw = bytearray()
    patches = chart(kind)
    for channel, size in enumerate((128,64,64)):
        for row in range(4):
            line = b''.join(p[channel].to_bytes(2,'little')*size for p in patches[5*row:5*row+5])
            raw.extend(line*size)
    subprocess.run(['ffmpeg','-v','error','-y','-f','rawvideo','-pix_fmt','yuv420p10le','-s','640x512',
                    '-r','30','-colorspace','bt2020nc','-color_range','tv','-color_primaries','bt2020','-color_trc',tags[kind],'-i','pipe:0','-c:v','libx265','-x265-params',
                    'lossless=1:bframes=0:pools=2:log-level=error:colorprim=bt2020:colormatrix=bt2020nc:transfer='+tags[kind],
                    '-tag:v','hvc1','-color_primaries','bt2020','-colorspace','bt2020nc','-color_trc',tags[kind],
                    str(assets/(kind+'.mp4'))],input=raw*30,check=True)


def convert(patch, src, dst, bounded=False):
    if src == dst:
        return patch
    y,u,v = patch
    y = (y-64)/876
    r = y + .7373*(v-512)/448
    b = y + .9407*(u-512)/448
    g = (y-.2627*r-.0593*b)/.678
    def luma(r,g,b):
        return .2627*r+.678*g+.0593*b
    rgb = [nits(64+876*x,src)/1000 for x in (r,g,b)]
    light = luma(*rgb)
    if light == 0:
        return (64,512,512)
    # BT.2100 reference display with black 0, peak 1000, system gamma 1.2.
    if dst == 'hlg':
        def hlg(x):
            return math.sqrt(3*x) if x <= 1/12 else .17883277*math.log(12*x-.28466892)+.55991073
        out = [hlg(x*light**(-1/6)) for x in rgb]
    else:
        scene = [x**(1/1.2) for x in rgb]
        def pq(x):
            t = (x/10)**(2610/16384)
            return ((3424/4096+2413/128*t)/(1+2392/128*t))**(2523/32)
        out = [pq(x*luma(*scene)**.2) for x in scene]
    # Record the unconstrained result separately. Values outside RGB [0,1] cannot
    # pass through a normalized RGB encoder surface without a rendering decision.
    if bounded:
        out = [max(0,min(1,x)) for x in out]
    r,g,b = out
    y = luma(*out)
    return (64+876*y,512+448*(b-y)/.9407,512+448*(r-y)/.7373)

def measure(path, kind, frames, pix_fmt='yuv420p10le'):
    """The file must have exactly pix_fmt. Only SDR may ask for 8 bits; samples are always returned as 10-bit codes."""
    if pix_fmt != 'yuv420p10le' and (kind, pix_fmt) != ('sdr', 'yuv420p'):
        raise ValueError(f'{kind} may not be measured as {pix_fmt}')
    meta = json.loads(subprocess.check_output(['ffprobe','-v','error','-select_streams','v:0','-show_streams','-of','json',str(path)]))['streams'][0]
    space, transfer = ('bt709','bt709') if kind == 'sdr' else ('bt2020',tags[kind])
    for k,v in dict(width=W,height=H,codec_name='hevc',pix_fmt=pix_fmt,color_range='tv',
                    color_space='bt709' if kind == 'sdr' else 'bt2020nc',color_primaries=space,color_transfer=transfer,nb_frames=str(frames)).items():
        if meta.get(k) != v:
            raise ValueError((path,k,meta.get(k),v))
    raw = subprocess.check_output(['ffmpeg','-v','error','-xerror','-i',str(path),'-map','0:v:0','-fps_mode','passthrough',
                                   '-f','rawvideo','-pix_fmt','yuv420p10le','pipe:1'])
    if len(raw) != frames*W*H*3:
        raise ValueError('frame count: '+str(path))
    data = array('H',raw)
    if sys.byteorder != 'little':
        data.byteswap()
    def sample(i, ch, frame):
        sub = 1 if ch==0 else 2
        x,y = i%5,i//5
        start = frame*W*H*3//2 + [0,W*H,W*H*5//4][ch] + (128*x+48)//sub + (128*y+48)//sub*(W//sub)
        size = 32//sub
        return sum(sum(data[j:j+size]) for j in range(start,start+size*(W//sub),W//sub))/(size*size)
    return [[[sample(i,ch,f) for ch in range(3)] for i in range(20)] for f in range(frames)]

def analyze(folder):
    results = {}
    for src in tags:
        target = chart(src)
        original = measure(assets/(src+'.mp4'),src,30)
        if any(frame != [list(p) for p in target] for frame in original):
            raise ValueError('reference mismatch: '+src)
        if (assets/(src+'.mp4')).read_bytes() != (folder/(src+'.mp4')).read_bytes():
            raise ValueError('phone used a different chart: '+src)
    for first in tags:
        for route in ['keep','hlg','mixed','freeze']:
            name = first+'-'+route
            dst = 'hlg' if route in ('hlg','freeze') else first
            sources = [first]
            if route == 'mixed':
                sources.append('hlg' if first == 'pq' else 'pq')
            if route == 'freeze':
                sources.append(first)
            decoded = measure(folder/(name+'.mp4'),dst,30*len(sources))
            for segment,src in enumerate(sources):
                target = chart(src)
                frames = decoded[30*segment:30*(segment+1)]
                label = name + ('-'+src if route == 'mixed' else '')
                if route == 'freeze':
                    label += '-still' if segment else '-video'
                rows = []
                for i,p in enumerate(target):
                    ideal = convert(p,src,dst)
                    ref = convert(p,src,dst,bounded=True)
                    avg = [statistics.mean(f[i][ch] for f in frames) for ch in range(3)]
                    worst = max(abs(f[i][ch]-ref[ch]) for f in frames for ch in range(3))
                    row = dict(patch=i,source=p,unbounded=ideal,expected=ref,mean=avg,max_error=worst,
                               limit_delta=max(abs(a-b) for a,b in zip(ideal,ref)),
                               max_unbounded_error=max(abs(f[i][ch]-ideal[ch]) for f in frames for ch in range(3)))
                    if route == 'freeze' and segment:
                        row['video_delta'] = max(abs(f[i][ch]-decoded[j][i][ch])
                                                 for j,f in enumerate(frames) for ch in range(3))
                    if i < len(levels):
                        row.update(nominal=levels[i],source_nits=nits(p[0],src),output_nits=nits(avg[0],dst))
                    rows.append(row)
                results[label] = rows
                print(label, 'worst gray/color',*[round(max(r['max_error'] for r in part),2) for part in (rows[:10],rows[10:])])
                for r in rows:
                    print(r['patch'],*[tuple(round(v,2) for v in r[k]) for k in ('expected','mean')],round(r['output_nits'],2) if 'output_nits' in r else '-')
    (folder/'results.json').write_text(json.dumps(results,indent=2)+'\n')
    # Local regression guard on central patch averages, not a perceptual tolerance.
    for name,rows in results.items():
        for r in rows:
            if max(r['max_error'], r.get('video_delta',0)) > 3:
                raise ValueError(f"{name} patch {r['patch']} exceeded 3 codes: {r}")

if __name__ == '__main__':
    if sys.argv[1:] == ['generate']:
        assets.mkdir(parents=True, exist_ok=True)
        for kind in tags:
            generate(kind)
    elif len(sys.argv) == 3 and sys.argv[1] == 'measure':
        analyze(Path(sys.argv[2]))
    else:
        sys.exit("Usage: python3 tools/hdr_signal.py generate | measure OUTPUT_DIR")
