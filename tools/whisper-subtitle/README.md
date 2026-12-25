# Swedish subtitle checkpoints

Use Python 3.10+, CMake 3.22+, curl and a C++17 compiler on a little-endian ARM64 host.
Choose an empty writable work directory outside the checkout with 12 GB free.
Supply a local Swedish voice sample (up to 60 seconds). No audio leaves the machine.

```sh
export WORK="$(mktemp -d)"
ffmpeg -i "$SAMPLE" -ar 16000 -ac 1 -f f32le "$WORK/input.f32"
cmake -S tools/whisper-subtitle -B "$WORK/build" -DCMAKE_BUILD_TYPE=Release
cmake --build "$WORK/build" -j 4
python3 tools/whisper-subtitle/build.py "$WORK" "$WORK/input.f32" small base large
cmp "$WORK/base.recipe" app/src/main/assets/subtitle/base.recipe
cmp "$WORK/small.recipe" app/src/main/assets/subtitle/small.recipe
```

The [KB model card](https://huggingface.co/KBLab/kb-whisper-large) describes the
`subtitle` revision and Swedish transcription task. The source commit and checkpoint
SHA-256 are pinned in build.py. Each recipe contains only the GGML header, mel filters
and vocabulary from the pinned compatible template (see SpeechModel), tensor names,
types, shapes and byte offsets. The two decoder embeddings must be tied. Source weights
are read in batches of at most 65536 half values. Positions, biases and normalization
use F32, convolution uses F16 and other matrices use Q5_0. The CLI loads each output
with the project's CPU whisper.cpp and transcribes the sample before printing its hash.
For a source comparison use the same audio, WhisperProcessor and
WhisperForConditionalGeneration.from_pretrained with the corresponding pinned revision,
language sv, task transcribe, num_beams=1, do_sample=False. Decoder implementations differ.

| Model | Download bytes | Installed bytes | Q5_0 SHA-256 |
| --- | ---: | ---: | --- |
| Base | 198325672 | 55295450 | 5499d9c807168491a42983f34624ceabc4f85ec5b2ab55136990315c377cff2f |
| Small | 563189936 | 175209680 | cb639c0309ada3a3d83c335e65d26f1fc52935f24d75d468d95ea2f5fd475140 |
| Large | 3219908024 | 1081140203 | 17c7fc029564482911b79e1392ce181d72d2919b951a4ca51a961a0e57d88564 |

The app downloads the official checkpoints on request, checks them, runs the same native
converter locally and checks the result before installing it. No model hosting is required.
Allow disk space for both files during installation. A cancelled download or conversion
resumes from the partial download or the verified source. Large is a host experiment only,
pending Android memory, performance and compatibility checks. Medium has no subtitle tag.
Do not substitute standard weights. Before updating a pin, reproduce these steps, update the
license inventory and run SubtitleDeviceTest on ARM64 with the two checkpoint files in
files/subtitle-fixtures named base.safetensors and small.safetensors.
