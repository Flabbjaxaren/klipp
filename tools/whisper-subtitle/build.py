"""Generate bounded conversion recipes and verify them with Klipp's whisper.cpp (Python 3.10+)."""
import argparse
import hashlib
import json
import math
import re
import struct
import subprocess
from pathlib import Path

PINS = {
    # subtitle revision, bytes, LFS SHA-256, width, layers, reference tokenizer and mel filters
    'small': ('8d49820338edb72829d1c44fa70a2ba94a4a20fa', 563189936,
              '1bc6e9b8a0b42dba65026354cf6247e4b5dbe6a1a3a663d7f0a0d1f5ef3a3ae7', 768, 12, 'SV_BEST'),
    'base': ('7a57b541ccf4aebef73ecfdc064ef4b5cab3b02e', 198325672,
             '7aa69a8cd7c8f46513aaf8f73a732f0914d0a0fd004fa9581665315c4dfefff2', 512, 6, 'SV_FAST'),
    'large': ('50b62f493fa513926007d388f76cce9659bce123', 3219908024,
              '31460af6910aedd986ee757b66182663c9cdb89483b4259f3f02efb064de3e12', 1280, 32, 'MULTI_TURBO'),
}


def sha(path):
    digest = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1048576), b''):
            digest.update(chunk)
    return digest.hexdigest()


def fetch(path, url, expected):
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(['curl', '-fLsS', '--retry', '3', '-C', '-', '-o', str(path)+'.part', url], check=True)
        Path(str(path)+'.part').rename(path)
    if sha(path) != expected:
        raise ValueError(f'Bad checksum: {path.name}')


def ints(*values):
    return struct.pack('<' + 'I'*len(values), *values)


def header(template, width, layers):
    with template.open('rb') as f:
        h = list(struct.unpack('<12I', f.read(48)))
        if h[3] != width or h[11] != 2008:
            raise ValueError('Expected Q5_0 template of matching width')
        h[5] = h[9] = layers
        a, b = struct.unpack('<II', f.read(8))
        f.seek(a*b*4, 1)
        for _ in range(int.from_bytes(f.read(4), 'little')):
            f.seek(int.from_bytes(f.read(4), 'little'), 1)
        end = f.tell()
        f.seek(48)
        return ints(*h) + f.read(end-48)


def name(key):
    for src, dst in [
        ('model.', ''), ('encoder.layer_norm', 'encoder.ln_post'), ('decoder.layer_norm', 'decoder.ln'),
        ('embed_positions.weight', 'positional_embedding'), ('embed_tokens', 'token_embedding'),
        ('layers.', 'blocks.'), ('final_layer_norm', 'mlp_ln'), ('self_attn', 'attn'),
        ('encoder_attn', 'cross_attn'), ('attn_layer_norm', 'attn_ln'), ('k_proj', 'key'),
        ('q_proj', 'query'), ('v_proj', 'value'), ('out_proj', 'out'), ('fc1.', 'mlp.0.'), ('fc2.', 'mlp.2.'),
    ]:
        key = key.replace(src, dst)
    return key.encode('ascii')


def recipe(source, prefix):
    with source.open('rb') as f:
        data = json.loads(f.read(int.from_bytes(f.read(8), 'little')))
        start = f.tell()
        data.pop('__metadata__', None)

        def digest(entry):
            a, b = entry['data_offsets']
            f.seek(start + a)
            return hashlib.sha256(f.read(b-a)).digest()

        if digest(data.pop('proj_out.weight')) != digest(data['model.decoder.embed_tokens.weight']):
            raise ValueError('Untied decoder weights')
    plan = bytearray(ints(len(data)+1) + ints(len(prefix)) + prefix + ints(0, 0, 0))
    for key, entry in sorted(data.items()):
        n = name(key)
        dims = list(reversed(entry['shape']))
        count = math.prod(dims)
        a, b = entry['data_offsets']
        if entry['dtype'] != 'F16' or b-a != 2*count:
            raise ValueError(key)
        # GGML convention: convolution kernels F16, norms/biases and positions F32, other matrices Q5_0.
        kind = 1 if len(dims) == 3 else 6 if len(dims) == 2 and n.endswith(b'.weight') else 0
        if n.startswith(b'encoder.conv') and n.endswith(b'.bias'):
            dims.insert(0, 1)
        literal = ints(len(dims), len(n), kind, *dims) + n
        plan.extend(ints(len(literal)) + literal + ints(start+a, count, kind))
    return plan


def build(root, size, audio):
    rev, length, checksum, width, layers, ref = PINS[size]
    source = root / size / 'model.safetensors'
    fetch(source, f'https://huggingface.co/KBLab/kb-whisper-{size}/resolve/{rev}/model.safetensors', checksum)
    if source.stat().st_size != length:
        raise ValueError('Wrong checkpoint length')
    kt = Path(__file__).resolve().parents[2] / 'app/src/main/java/se/gendut/klipp/engine/Transcribe.kt'
    line = next(s.strip() for s in kt.read_text().splitlines() if s.strip().startswith(ref+'('))
    _, url, pin = re.findall('"([^"]*)"', line)[:3]
    template = root / (ref+'.bin')
    fetch(template, url, pin)
    plan = root / (size+'.recipe')
    plan.write_bytes(recipe(source, header(template, width, layers)))
    result = root / (size+'.bin')
    subprocess.run([root/'build/subtitle', source, result, plan, audio], check=True)
    print(size, result.stat().st_size, sha(result), 'recipe', sha(plan), flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('pcm', type=Path)
    parser.add_argument('sizes', nargs='+', choices=PINS)
    args = parser.parse_args()
    for model in args.sizes:
        build(args.work, model, args.pcm)
