"""Custom multi-class KWS trainer built on frozen openWakeWord Google Speech Embeddings."""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import math
import random
import shutil
import subprocess
import sys
import urllib.request
import wave
from pathlib import Path

import miniaudio
import numpy as np
import onnxruntime as ort
from scipy import signal
import torch
import torch.nn as nn
from torch.utils.data import DataLoader, TensorDataset

SAMPLE_RATE = 16000
STEP_SAMPLES = 1280
WINDOW_SAMPLES = 32480  # 2.03s -> 200 mel frames -> exactly 16 embedding steps of 96 dims
MEL_CONTEXT_FRAMES = 76
MEL_STEP_FRAMES = 8
MEL_BINS = 32
EMB_SEQ_LEN = 16
EMB_DIM = 96

ROOT_DIR = Path(__file__).resolve().parent
REPO_ROOT = ROOT_DIR.parent
MODELS_CACHE_DIR = ROOT_DIR / "models_cache"
DEFAULT_DATA_DIR = ROOT_DIR / "data"
DEFAULT_EXPORT_DIR = ROOT_DIR / "export"
DEFAULT_ANDROID_ASSETS_DIR = REPO_ROOT / "app" / "src" / "main" / "assets" / "kws"

OWW_RELEASE_BASE = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1"
BACKBONE_FILES = ("melspectrogram.onnx", "embedding_model.onnx")
OWW_VAL_FEATURES_URL = (
    "https://huggingface.co/datasets/davidscripka/openwakeword_features/resolve/main/validation_set_features.npy"
)
OWW_VAL_FEATURES_FILE = "validation_set_features.npy"

NEGATIVE_TTS_PHRASES: list[tuple[str, str]] = [
    # Casual Vietnamese speech & YouTube-like chatter
    ("vi-VN-HoaiMyNeural", "Hôm nay trời mát quá, mình ra ngoài làm ly cà phê nhé."),
    ("vi-VN-NamMinhNeural", "Đợi chút xíu để tôi kiểm tra lại cái file này đã rồi gửi qua cho."),
    ("vi-VN-HoaiMyNeural", "Mọi người nhớ bấm đăng ký kênh và bật thông báo để xem video mới."),
    ("vi-VN-NamMinhNeural", "Mấy giờ rồi nhỉ, chắc tầm hai giờ chiều mình họp tiếp."),
    ("vi-VN-HoaiMyNeural", "Tắt bớt đèn đi cho đỡ chói mắt, tối rồi đi ngủ thôi."),
    ("vi-VN-NamMinhNeural", "Cái điện thoại này pin trâu thật sự, dùng cả ngày không hết."),
    ("vi-VN-HoaiMyNeural", "Tập trung làm nốt phần báo cáo xong rồi mình nghỉ giải lao một lát."),
    ("vi-VN-NamMinhNeural", "Ngoài đường hôm nay kẹt xe kinh khủng, đi mãi mới về tới nhà."),
    ("vi-VN-HoaiMyNeural", "Anh mở giúp em cửa sổ với, trong phòng hơi bí."),
    ("vi-VN-NamMinhNeural", "Trợ lý ảo bây giờ nghe tiếng Việt cũng khôn hơn trước nhiều rồi."),
    # Hard confuser fragments (isolated keywords without full command context)
    ("vi-VN-NamMinhNeural", "hệ thống"),
    ("vi-VN-HoaiMyNeural", "màn hình"),
    ("vi-VN-NamMinhNeural", "đồng hồ"),
    ("vi-VN-NamMinhNeural", "chiếu sáng"),
    ("vi-VN-HoaiMyNeural", "ngủ đông"),
    ("vi-VN-NamMinhNeural", "đóng băng"),
    ("vi-VN-HoaiMyNeural", "phong tỏa"),
    ("vi-VN-NamMinhNeural", "tập trung"),
    ("vi-VN-HoaiMyNeural", "giải lao"),
    ("vi-VN-NamMinhNeural", "chế độ"),
    ("vi-VN-HoaiMyNeural", "bật đèn"),
    ("vi-VN-NamMinhNeural", "khóa máy"),
    # Casual English chatter & media phrases
    ("en-US-GuyNeural", "Welcome back to the channel, today we are testing a new setup."),
    ("en-US-JennyNeural", "Please wait a second while the system updates and restarts."),
    ("en-US-GuyNeural", "What time is it right now? Let me check my phone."),
    ("en-US-JennyNeural", "Turn off the lights before going to sleep tonight."),
    ("en-US-GuyNeural", "Focus on the main task and take a short break later."),
    ("en-US-JennyNeural", "Okay Google, what is the weather forecast for tomorrow?"),
    # Confusable "jarvis" / "system" / "lock" phrases (must NOT trigger lockdown)
    ("en-US-GuyNeural", "jarvis"),
    ("en-US-JennyNeural", "hey jarvis"),
    ("en-US-GuyNeural", "jarvis system"),
    ("en-US-JennyNeural", "jarvis system ready"),
    ("en-US-GuyNeural", "jarvis system is ready"),
    ("en-US-JennyNeural", "jarvis system online"),
    ("en-US-GuyNeural", "jarvis system check"),
    ("en-US-JennyNeural", "system ready"),
    ("en-US-GuyNeural", "system is ready"),
    ("en-US-JennyNeural", "system jarvis"),
    ("en-US-GuyNeural", "the system jarvis"),
    ("en-US-JennyNeural", "lock down"),
    ("en-US-GuyNeural", "lock the screen"),
    ("en-US-JennyNeural", "lock the screen jarvis"),
    ("en-US-GuyNeural", "jarvis lock the phone"),
    ("en-US-JennyNeural", "shut down the system"),
    ("en-US-GuyNeural", "restart the system"),
    ("en-US-JennyNeural", "jarvis what time is it"),
    ("en-US-GuyNeural", "jarvis turn on the light"),
    ("en-US-JennyNeural", "jarvis wake up"),
    ("en-US-GuyNeural", "jarvis go to sleep"),
    ("en-US-JennyNeural", "jarvis stop listening"),
    ("en-US-GuyNeural", "open the system settings"),
]


class KwsCommandHead(nn.Module):
    """Lightweight GRU classifier + split-half centered-cosine OOD similarity over [B, 16, 96]."""

    def __init__(
        self,
        num_classes: int,
        bg_mean: np.ndarray | None = None,
        class_protos_h1: np.ndarray | None = None,
        class_protos_h2: np.ndarray | None = None,
        hidden_dim: int = 64,
    ):
        super().__init__()
        self.hidden_dim = hidden_dim
        half_dim = (EMB_SEQ_LEN // 2) * EMB_DIM
        flat_dim = EMB_SEQ_LEN * EMB_DIM
        init_bg = (
            torch.from_numpy(bg_mean.astype(np.float32)).reshape(1, flat_dim)
            if bg_mean is not None
            else torch.zeros(1, flat_dim, dtype=torch.float32)
        )
        init_p1 = (
            torch.from_numpy(class_protos_h1.astype(np.float32)).reshape(num_classes, half_dim)
            if class_protos_h1 is not None
            else torch.zeros(num_classes, half_dim, dtype=torch.float32)
        )
        init_p2 = (
            torch.from_numpy(class_protos_h2.astype(np.float32)).reshape(num_classes, half_dim)
            if class_protos_h2 is not None
            else torch.zeros(num_classes, half_dim, dtype=torch.float32)
        )
        self.register_buffer("bg_mean", init_bg)
        self.register_buffer("class_protos_h1", init_p1)
        self.register_buffer("class_protos_h2", init_p2)

        self.norm = nn.LayerNorm(EMB_DIM)
        self.proj = nn.Sequential(
            nn.Linear(EMB_DIM, hidden_dim),
            nn.GELU(),
        )
        self.gru = nn.GRU(hidden_dim, hidden_dim, num_layers=1, batch_first=True)
        self.head = nn.Sequential(
            nn.Dropout(0.35),
            nn.Linear(hidden_dim * 2, hidden_dim),
            nn.GELU(),
            nn.Dropout(0.25),
            nn.Linear(hidden_dim, num_classes),
        )

    def forward(self, x: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        h = self.proj(self.norm(x))
        h0 = torch.zeros(1, x.size(0), self.hidden_dim, dtype=x.dtype, device=x.device)
        seq_out, _ = self.gru(h, h0)
        last_step = seq_out[:, -1, :]
        mean_pool = seq_out.mean(dim=1)
        logits = self.head(torch.cat([last_step, mean_pool], dim=-1))
        probs = torch.softmax(logits, dim=-1)

        half_dim = (EMB_SEQ_LEN // 2) * EMB_DIM
        flat = x.reshape(x.size(0), -1) - self.bg_mean
        h1 = flat[:, :half_dim]
        h2 = flat[:, half_dim:]
        h1_norm = h1 / (torch.linalg.norm(h1, dim=-1, keepdim=True) + 1e-6)
        h2_norm = h2 / (torch.linalg.norm(h2, dim=-1, keepdim=True) + 1e-6)
        sim1 = torch.matmul(h1_norm, self.class_protos_h1.t())
        sim2 = torch.matmul(h2_norm, self.class_protos_h2.t())
        sims = torch.minimum(sim1, sim2)
        return probs, sims


def ensure_backbones() -> tuple[Path, Path]:
    MODELS_CACHE_DIR.mkdir(parents=True, exist_ok=True)
    paths: list[Path] = []
    for name in BACKBONE_FILES:
        target = MODELS_CACHE_DIR / name
        if not target.exists():
            url = f"{OWW_RELEASE_BASE}/{name}"
            print(f"Downloading {name} from {url} ...")
            urllib.request.urlretrieve(url, target)
        paths.append(target)
    return paths[0], paths[1]


def load_wav_pcm16_scale(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        channels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        rate = wf.getframerate()
        frames = wf.readframes(wf.getnframes())

    if sampwidth != 2:
        raise ValueError(f"Unsupported sample width {sampwidth} in {path}; expected 16-bit PCM.")

    audio = np.frombuffer(frames, dtype=np.int16).astype(np.float32)
    if channels > 1:
        audio = audio.reshape(-1, channels).mean(axis=1)
    if rate != SAMPLE_RATE and len(audio) > 0:
        gcd = math.gcd(SAMPLE_RATE, rate)
        audio = signal.resample_poly(audio, SAMPLE_RATE // gcd, rate // gcd).astype(np.float32)
    return np.clip(audio, -32768.0, 32767.0)


def save_wav_pcm16_scale(path: Path, audio_float_int16_scale: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    pcm = np.clip(np.round(audio_float_int16_scale), -32768, 32767).astype(np.int16)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(SAMPLE_RATE)
        wf.writeframes(pcm.tobytes())


async def _synthesize_one_tts(voice: str, text: str, out_wav: Path) -> None:
    import edge_tts

    communicate = edge_tts.Communicate(text=text, voice=voice)
    mp3_chunks: list[bytes] = []
    async for chunk in communicate.stream():
        if chunk["type"] == "audio":
            mp3_chunks.append(chunk["data"])
    mp3_bytes = b"".join(mp3_chunks)
    if not mp3_bytes:
        return
    decoded = miniaudio.decode(
        mp3_bytes,
        output_format=miniaudio.SampleFormat.SIGNED16,
        nchannels=1,
        sample_rate=SAMPLE_RATE,
    )
    samples = np.frombuffer(decoded.samples, dtype=np.int16).astype(np.float32)
    save_wav_pcm16_scale(out_wav, samples)


def _synthesize_windows_sapi(phrases: list[tuple[str, str]], cache_dir: Path) -> None:
    if sys.platform != "win32":
        return
    print("Falling back to offline Windows SAPI speech synthesizer for negative clips...")
    lines = [
        "Add-Type -AssemblyName System.Speech",
        "$synth = New-Object System.Speech.Synthesis.SpeechSynthesizer",
        "$voices = @($synth.GetInstalledVoices() | Where-Object { $_.Enabled -and $_.VoiceInfo.Culture.Name -like 'en*' } | ForEach-Object { $_.VoiceInfo.Name })",
        "if ($voices.Count -eq 0) { $voices = @('') }",
    ]
    rates = (-1, 1)
    for idx, (_, text) in enumerate(phrases):
        for rate_idx, rate in enumerate(rates):
            out_wav = cache_dir / f"sapi_neg_{idx:03d}_r{rate_idx}.wav"
            if out_wav.exists():
                continue
            safe_text = text.replace("'", "''")
            safe_path = str(out_wav).replace("'", "''")
            lines.append(f"$v = $voices[{idx + rate_idx} % $voices.Count]; if ($v -ne '') {{ $synth.SelectVoice($v) }}")
            lines.append(f"$synth.Rate = {rate}")
            lines.append(f"$synth.SetOutputToWaveFile('{safe_path}')")
            lines.append(f"$synth.Speak('{safe_text}')")
    lines.append("$synth.SetOutputToDefaultAudioDevice()")
    lines.append("$synth.Dispose()")

    script = "; ".join(lines)
    subprocess.run(
        ["powershell", "-NoProfile", "-Command", script],
        check=False,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


def generate_tts_negatives(cache_dir: Path) -> list[np.ndarray]:
    cache_dir.mkdir(parents=True, exist_ok=True)
    sig = hashlib.sha256(json.dumps(NEGATIVE_TTS_PHRASES, ensure_ascii=False).encode("utf-8")).hexdigest()[:16]
    sig_file = cache_dir / "phrases_sig.txt"
    if not sig_file.exists() or sig_file.read_text(encoding="utf-8").strip() != sig:
        for old_wav in cache_dir.glob("*.wav"):
            old_wav.unlink()
        sig_file.write_text(sig, encoding="utf-8")

    cached_edge = sorted(cache_dir.glob("tts_neg_*.wav"))
    cached_sapi = sorted(cache_dir.glob("sapi_neg_*.wav"))
    if len(cached_edge) >= len(NEGATIVE_TTS_PHRASES):
        return [load_wav_pcm16_scale(p) for p in cached_edge]
    if len(cached_sapi) >= len(NEGATIVE_TTS_PHRASES):
        return [load_wav_pcm16_scale(p) for p in cached_sapi]

    print(f"Generating {len(NEGATIVE_TTS_PHRASES)} synthetic negative speech clips...")
    edge_failed_count = 0

    async def _run_all():
        nonlocal edge_failed_count
        for idx, (voice, text) in enumerate(NEGATIVE_TTS_PHRASES):
            out_wav = cache_dir / f"tts_neg_{idx:03d}.wav"
            if out_wav.exists():
                continue
            try:
                await _synthesize_one_tts(voice, text, out_wav)
            except Exception as exc:
                edge_failed_count += 1
                if edge_failed_count == 1:
                    print(f"  [warn] edge-tts unavailable ({exc}); switching to local fallback.")
                if edge_failed_count >= 2:
                    break

    asyncio.run(_run_all())
    edge_files = sorted(cache_dir.glob("tts_neg_*.wav"))
    if len(edge_files) >= 4:
        return [load_wav_pcm16_scale(p) for p in edge_files]

    _synthesize_windows_sapi(NEGATIVE_TTS_PHRASES, cache_dir)
    sapi_files = sorted(cache_dir.glob("sapi_neg_*.wav"))
    return [load_wav_pcm16_scale(p) for p in (edge_files + sapi_files)]


def trim_silence(audio: np.ndarray, margin_samples: int = 1600) -> np.ndarray:
    if len(audio) <= SAMPLE_RATE // 4:
        return audio
    peak = np.max(np.abs(audio))
    if peak < 20.0:
        return audio
    thresh = max(peak * 0.06, 25.0)
    active = np.where(np.abs(audio) > thresh)[0]
    if len(active) == 0:
        return audio
    start = max(0, int(active[0]) - margin_samples)
    end = min(len(audio), int(active[-1]) + margin_samples)
    return audio[start:end]


def place_in_window(clip: np.ndarray, rng: random.Random, tail_padding_range: tuple[int, int]) -> np.ndarray:
    win = np.zeros(WINDOW_SAMPLES, dtype=np.float32)
    if len(clip) > WINDOW_SAMPLES:
        clip = clip[-WINDOW_SAMPLES:]
    max_tail = min(tail_padding_range[1], WINDOW_SAMPLES - len(clip))
    min_tail = min(tail_padding_range[0], max_tail)
    tail_pad = rng.randint(max(0, min_tail), max(0, max_tail))
    end_idx = WINDOW_SAMPLES - tail_pad
    start_idx = max(0, end_idx - len(clip))
    win[start_idx:end_idx] = clip[: end_idx - start_idx]
    return win


def augment_positive(
    clip: np.ndarray,
    noise_pool: list[np.ndarray],
    rng: random.Random,
    np_rng: np.random.Generator,
) -> np.ndarray:
    x = clip.copy()

    # Mild speed/pitch warp (0.91x - 1.09x)
    speed = rng.uniform(0.91, 1.09)
    if len(x) > 400 and abs(speed - 1.0) > 0.01:
        new_len = max(400, int(len(x) / speed))
        old_grid = np.linspace(0.0, 1.0, len(x), endpoint=False)
        new_grid = np.linspace(0.0, 1.0, new_len, endpoint=False)
        x = np.interp(new_grid, old_grid, x).astype(np.float32)

    # Simulate off-axis / turned-head muffle (high-frequency rolloff + small-room bounce) on 40% of variants
    if rng.random() < 0.40 and len(x) > 1600:
        cutoff = rng.uniform(2200.0, 4200.0)
        b_lp, a_lp = signal.butter(2, cutoff / (SAMPLE_RATE / 2), "low")
        x = signal.lfilter(b_lp, a_lp, x).astype(np.float32)
        delay = rng.randint(180, 520)  # 11ms - 32ms small-room bounce
        if delay < len(x):
            echo = np.zeros_like(x)
            echo[delay:] = x[:-delay] * rng.uniform(0.15, 0.35)
            x = x + echo

    # Cover far/off-axis quiet voice (0.20x - 0.42x), normal, and close mic levels
    gain = rng.choice([rng.uniform(0.20, 0.42), rng.uniform(0.45, 0.90), rng.uniform(0.90, 1.35)])
    x = x * gain

    window = place_in_window(x, rng, tail_padding_range=(int(0.04 * SAMPLE_RATE), int(0.38 * SAMPLE_RATE)))

    # Mix real room noise or synthetic pink-like room floor at realistic SNR (10dB - 26dB)
    speech_rms = float(np.sqrt(np.mean(x**2)) + 1e-6)
    if noise_pool and rng.random() < 0.85:
        bg_src = rng.choice(noise_pool)
        if len(bg_src) >= WINDOW_SAMPLES:
            off = rng.randint(0, len(bg_src) - WINDOW_SAMPLES)
            noise = bg_src[off : off + WINDOW_SAMPLES].copy()
        else:
            reps = (WINDOW_SAMPLES // len(bg_src)) + 1
            noise = np.tile(bg_src, reps)[:WINDOW_SAMPLES]
    else:
        white = np_rng.normal(0.0, 1.0, size=WINDOW_SAMPLES).astype(np.float32)
        noise = np.convolve(white, np.array([0.5, 0.35, 0.15], dtype=np.float32), mode="same")

    noise_rms = float(np.sqrt(np.mean(noise**2)) + 1e-6)
    snr_db = rng.choice([rng.uniform(2.0, 8.0), rng.uniform(8.0, 16.0), rng.uniform(16.0, 26.0)])
    target_noise_rms = speech_rms / (10.0 ** (snr_db / 20.0))
    window = window + noise * (target_noise_rms / noise_rms)
    return np.clip(window, -32768.0, 32767.0).astype(np.float32)


class BackboneExtractor:
    """Runs melspectrogram.onnx + embedding_model.onnx identically to Android streaming inference."""

    def __init__(self, mel_path: Path, emb_path: Path):
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 4
        self.mel_sess = ort.InferenceSession(str(mel_path), opts, providers=["CPUExecutionProvider"])
        self.emb_sess = ort.InferenceSession(str(emb_path), opts, providers=["CPUExecutionProvider"])
        self.mel_in = self.mel_sess.get_inputs()[0].name
        self.emb_in = self.emb_sess.get_inputs()[0].name

    def extract_batch(self, audio_windows: np.ndarray) -> np.ndarray:
        """Converts [N, 32480] float32 (int16 range) -> [N, 16, 96] embeddings."""
        n = audio_windows.shape[0]
        if n == 0:
            return np.zeros((0, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)

        all_embeddings = np.zeros((n, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)
        batch_size = 32
        for start in range(0, n, batch_size):
            batch_audio = audio_windows[start : start + batch_size]
            b = batch_audio.shape[0]
            mel_out = self.mel_sess.run(None, {self.mel_in: batch_audio})[0]
            # Handle [B, 1, T, 32] or [T, 1, ..., 32] consistently per item
            if mel_out.ndim == 4 and mel_out.shape[0] == b:
                mels = mel_out[:, 0, :, :] / 10.0 + 2.0
            else:
                mels = np.stack(
                    [
                        np.squeeze(self.mel_sess.run(None, {self.mel_in: batch_audio[i : i + 1]})[0])
                        / 10.0
                        + 2.0
                        for i in range(b)
                    ],
                    axis=0,
                )

            # Slice 16 windows of [76, 32] with stride 8 across T=200 frames -> [b*16, 76, 32, 1]
            emb_inputs = np.stack(
                [
                    mels[:, i * MEL_STEP_FRAMES : i * MEL_STEP_FRAMES + MEL_CONTEXT_FRAMES, :]
                    for i in range(EMB_SEQ_LEN)
                ],
                axis=1,
            ).reshape(b * EMB_SEQ_LEN, MEL_CONTEXT_FRAMES, 32, 1).astype(np.float32)

            emb_out = self.emb_sess.run(None, {self.emb_in: emb_inputs})[0]
            all_embeddings[start : start + b] = emb_out.reshape(b, EMB_SEQ_LEN, EMB_DIM)

        return all_embeddings


def slice_negative_windows(
    clips: list[np.ndarray],
    max_windows: int,
    rng: random.Random,
    hop_samples: int = 2560,
) -> list[np.ndarray]:
    windows: list[np.ndarray] = []
    for raw in clips:
        if len(raw) < SAMPLE_RATE // 3:
            continue
        if len(raw) <= WINDOW_SAMPLES:
            win = place_in_window(raw, rng, tail_padding_range=(0, SAMPLE_RATE))
            windows.append(win)
            continue
        for pos in range(0, len(raw) - WINDOW_SAMPLES + 1, hop_samples):
            windows.append(raw[pos : pos + WINDOW_SAMPLES].astype(np.float32))
    rng.shuffle(windows)
    return windows[:max_windows]


def build_synthetic_noise_windows(
    count: int,
    np_rng: np.random.Generator,
    room_clips: list[np.ndarray] | None = None,
) -> list[np.ndarray]:
    out: list[np.ndarray] = []
    b_low, a_low = signal.butter(3, 420.0 / (SAMPLE_RATE / 2), "low")
    b_band, a_band = signal.butter(3, [250.0 / (SAMPLE_RATE / 2), 2400.0 / (SAMPLE_RATE / 2)], "band")
    t_env = np.linspace(0.0, 1.0, WINDOW_SAMPLES, dtype=np.float32)

    for i in range(count):
        mode = i % 5
        if mode == 0:
            # Steady white / electronic floor
            amp = float(np_rng.uniform(5.0, 700.0))
            w = np_rng.normal(0.0, amp, size=WINDOW_SAMPLES).astype(np.float32)
        elif mode == 1:
            # Modulated low-frequency wind / fan buffeting on microphone
            amp = float(np_rng.uniform(200.0, 9000.0))
            raw = np_rng.normal(0.0, amp, size=WINDOW_SAMPLES).astype(np.float32)
            env = 0.25 + 0.75 * np.abs(np.sin(2.0 * np.pi * float(np_rng.uniform(0.5, 2.5)) * t_env + float(np_rng.uniform(0, 3.14))))
            w = signal.lfilter(b_low, a_low, raw).astype(np.float32) * env
        elif mode == 2:
            # Band-limited speech-like bursts / breath / friction noise
            amp = float(np_rng.uniform(150.0, 4500.0))
            raw = np_rng.normal(0.0, amp, size=WINDOW_SAMPLES).astype(np.float32)
            gate = np.zeros(WINDOW_SAMPLES, dtype=np.float32)
            s = int(np_rng.integers(0, WINDOW_SAMPLES - 6400))
            d = int(np_rng.integers(2400, 12000))
            gate[s : min(WINDOW_SAMPLES, s + d)] = 1.0
            w = signal.lfilter(b_band, a_band, raw).astype(np.float32) * gate
        elif mode == 3:
            # Multi-syllable speech-cadence chatter layered onto actual room noise floor
            amp = float(np_rng.uniform(250.0, 3800.0))
            raw = np_rng.normal(0.0, amp, size=WINDOW_SAMPLES).astype(np.float32)
            syl_rate = float(np_rng.uniform(3.0, 6.0))
            mod = np.maximum(0.0, np.sin(2.0 * np.pi * syl_rate * t_env + float(np_rng.uniform(0, 6.28)))) ** 1.5
            w = signal.lfilter(b_band, a_band, raw).astype(np.float32) * mod
        else:
            # Impulse taps / desk bumps / rustling clicks
            w = np_rng.normal(0.0, 40.0, size=WINDOW_SAMPLES).astype(np.float32)
            for _ in range(int(np_rng.integers(1, 5))):
                pos = int(np_rng.integers(0, WINDOW_SAMPLES - 800))
                w[pos : pos + 400] += np_rng.normal(0.0, float(np_rng.uniform(500.0, 6000.0)), size=400).astype(np.float32) * np.exp(-np.linspace(0.0, 5.0, 400, dtype=np.float32))
        if room_clips and (i % 2 == 0):
            rc = room_clips[int(np_rng.integers(0, len(room_clips)))]
            if len(rc) >= WINDOW_SAMPLES:
                off = int(np_rng.integers(0, len(rc) - WINDOW_SAMPLES + 1))
                w = w + rc[off : off + WINDOW_SAMPLES] * float(np_rng.uniform(0.3, 1.0))
        out.append(np.clip(w, -32768.0, 32767.0).astype(np.float32))
    return out


def stream_embeddings_for_clip(extractor: BackboneExtractor, audio: np.ndarray) -> np.ndarray:
    """Streams an arbitrary-length audio array at exact 80ms steps matching Android CustomKwsEngine."""
    if len(audio) < STEP_SAMPLES * 26:
        return np.zeros((0, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)

    mel_ring = np.zeros((MEL_CONTEXT_FRAMES, MEL_BINS), dtype=np.float32)
    emb_ring = np.zeros((EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)
    overlap = np.zeros(480, dtype=np.float32)
    mel_filled = 0
    emb_filled = 0
    embs_out: list[np.ndarray] = []

    for start in range(0, len(audio) - STEP_SAMPLES + 1, STEP_SAMPLES):
        step = audio[start : start + STEP_SAMPLES].astype(np.float32)
        step = step - float(np.mean(step))
        chunk = np.concatenate([overlap, step])[None, :].astype(np.float32)
        overlap = step[-480:]

        m = np.squeeze(extractor.mel_sess.run(None, {extractor.mel_in: chunk})[0]) / 10.0 + 2.0
        mel_ring = np.concatenate([mel_ring[MEL_STEP_FRAMES:], m], axis=0)
        mel_filled = min(MEL_CONTEXT_FRAMES, mel_filled + MEL_STEP_FRAMES)
        if mel_filled < MEL_CONTEXT_FRAMES:
            continue

        e = np.squeeze(extractor.emb_sess.run(None, {extractor.emb_in: mel_ring[None, :, :, None]})[0])
        emb_ring = np.concatenate([emb_ring[1:], e[None, :]], axis=0)
        emb_filled = min(EMB_SEQ_LEN, emb_filled + 1)
        if emb_filled < EMB_SEQ_LEN:
            continue
        embs_out.append(emb_ring.copy())

    return np.stack(embs_out, axis=0) if embs_out else np.zeros((0, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)


def ensure_oww_negative_features() -> Path:
    MODELS_CACHE_DIR.mkdir(parents=True, exist_ok=True)
    target = MODELS_CACHE_DIR / OWW_VAL_FEATURES_FILE
    if not target.exists():
        print(f"Downloading {OWW_VAL_FEATURES_FILE} (~176 MB diverse speech/noise negatives)...")
        urllib.request.urlretrieve(OWW_VAL_FEATURES_URL, target)
    return target


def sample_oww_negative_embeddings(
    path: Path,
    train_count: int = 8000,
    val_count: int = 3000,
) -> tuple[np.ndarray, np.ndarray]:
    arr = np.load(str(path), mmap_mode="r")
    total_steps = arr.shape[0]
    split_step = int(total_steps * 0.72)

    def _gather(start_limit: int, end_limit: int, num_windows: int, seed: int) -> np.ndarray:
        rng_np = np.random.default_rng(seed)
        max_start = end_limit - EMB_SEQ_LEN
        if max_start <= start_limit:
            return np.zeros((0, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)
        starts = rng_np.integers(start_limit, max_start, size=num_windows)
        out = np.empty((num_windows, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)
        for i, s in enumerate(starts):
            out[i] = arr[s : s + EMB_SEQ_LEN]
        return out

    return _gather(0, split_step, train_count, 101), _gather(split_step, total_steps, val_count, 202)


def default_threshold_for(label: str) -> float:
    if label == "lockdown":
        return 0.90
    if label == "mute_notifications":
        return 0.80
    if label in ("lock_screen", "time"):
        return 0.74
    return 0.74


def train_and_export(args: argparse.Namespace) -> None:
    rng = random.Random(42)
    np_rng = np.random.default_rng(42)
    torch.manual_seed(42)

    mel_path, emb_path = ensure_backbones()
    extractor = BackboneExtractor(mel_path, emb_path)

    data_dir = Path(args.data_dir)
    if not data_dir.exists():
        raise FileNotFoundError(f"Dataset directory not found: {data_dir}")

    excluded = set(args.exclude or [])
    reserved = {"background", "negative", "negative_tts_cache"} | excluded
    command_dirs = sorted(
        d for d in data_dir.iterdir()
        if d.is_dir() and d.name not in reserved and any(d.glob("*.wav"))
    )
    if not command_dirs:
        raise RuntimeError(
            f"No recorded command folders with .wav files found in {data_dir}. "
            "Record commands in TroLyAo -> VOICE DATASET RECORDER first."
        )

    labels = ["background"] + [d.name for d in command_dirs]
    print(f"Discovered {len(command_dirs)} command classes: {labels[1:]}")

    # Load background, negative, and excluded command recordings as negative background
    bg_clips: list[np.ndarray] = []
    for folder_name in ("background", "negative", *sorted(excluded)):
        folder = data_dir / folder_name
        if folder.exists():
            for wav_path in sorted(folder.glob("*.wav")):
                bg_clips.append(load_wav_pcm16_scale(wav_path))

    tts_clips: list[np.ndarray] = []
    if not args.skip_tts:
        tts_clips = generate_tts_negatives(data_dir / "negative_tts_cache")

    # Split source recordings BEFORE augmentation so validation clips are strictly unseen
    train_windows: list[np.ndarray] = []
    train_targets: list[int] = []
    val_windows: list[np.ndarray] = []
    val_targets: list[int] = []

    aug_per_train_clip = args.aug_factor
    for class_idx, cmd_dir in enumerate(command_dirs, start=1):
        wavs = sorted(cmd_dir.glob("*.wav"))
        clips = [trim_silence(load_wav_pcm16_scale(p)) for p in wavs]
        rng.shuffle(clips)

        if len(clips) >= 5:
            val_count = max(1, int(round(len(clips) * 0.2)))
            val_src = clips[:val_count]
            train_src = clips[val_count:]
        else:
            train_src = clips
            val_src = clips[:1]

        print(f"  [{cmd_dir.name}] total={len(clips)} | train_src={len(train_src)} | val_src={len(val_src)}")

        for clip in train_src:
            train_windows.append(place_in_window(clip, rng, tail_padding_range=(0, int(0.30 * SAMPLE_RATE))))
            train_targets.append(class_idx)
            for _ in range(aug_per_train_clip):
                train_windows.append(augment_positive(clip, bg_clips, rng, np_rng))
                train_targets.append(class_idx)

        for clip in val_src:
            val_windows.append(place_in_window(clip, rng, tail_padding_range=(int(0.05 * SAMPLE_RATE), int(0.25 * SAMPLE_RATE))))
            val_targets.append(class_idx)
            for _ in range(3):
                val_windows.append(augment_positive(clip, bg_clips, rng, np_rng))
                val_targets.append(class_idx)

    # Balance negative windows densely against positive training samples
    num_pos_train = len(train_windows)
    target_neg_total = max(num_pos_train * 2, 400)
    neg_pool = (
        slice_negative_windows(bg_clips, max_windows=target_neg_total, rng=rng, hop_samples=2560)
        + slice_negative_windows(tts_clips, max_windows=target_neg_total, rng=rng, hop_samples=2560)
        + build_synthetic_noise_windows(max(320, target_neg_total // 2), np_rng, room_clips=bg_clips)
    )
    # Self-voice hard negatives (front, middle, tail, swapped halves) so partial/reordered
    # words like "jarvis system ready" or "system jarvis" in the user's own voice map to background.
    self_hard_neg_clips: list[np.ndarray] = []
    for cmd_dir in command_dirs:
        for p in sorted(cmd_dir.glob("*.wav")):
            raw = trim_silence(load_wav_pcm16_scale(p))
            n = len(raw)
            if n <= SAMPLE_RATE // 3:
                continue
            for frac in (0.35, 0.48):
                partial = raw[: int(n * frac)]
                self_hard_neg_clips.append(partial)
                neg_pool.append(place_in_window(partial, rng, tail_padding_range=(0, SAMPLE_RATE // 2)))
            for frac in (0.45, 0.56, 0.66):
                tail = raw[int(n * frac) :]
                if len(tail) > SAMPLE_RATE // 5:
                    self_hard_neg_clips.append(tail)
                    neg_pool.append(place_in_window(tail, rng, tail_padding_range=(0, SAMPLE_RATE // 2)))
            mid = raw[int(n * 0.20) : int(n * 0.74)]
            if len(mid) > SAMPLE_RATE // 5:
                self_hard_neg_clips.append(mid)
                neg_pool.append(place_in_window(mid, rng, tail_padding_range=(0, SAMPLE_RATE // 2)))
            pause = np.zeros(rng.randint(800, 5600), dtype=np.float32)
            swapped = np.concatenate([raw[int(n * 0.46) :], pause, raw[: int(n * 0.42)]])
            self_hard_neg_clips.append(swapped)
            neg_pool.append(place_in_window(swapped, rng, tail_padding_range=(0, SAMPLE_RATE // 3)))

    for ex_name in sorted(excluded):
        ex_dir = data_dir / ex_name
        if not ex_dir.exists():
            continue
        for p in sorted(ex_dir.glob("*.wav")):
            raw = trim_silence(load_wav_pcm16_scale(p))
            if len(raw) > SAMPLE_RATE // 2:
                tail = raw[int(len(raw) * 0.60) :]
                self_hard_neg_clips.append(tail)
                neg_pool.append(place_in_window(tail, rng, tail_padding_range=(0, SAMPLE_RATE // 3)))

    print(f"Generated {len(self_hard_neg_clips)} self-voice partial/swapped hard-negative clips.")

    rng.shuffle(neg_pool)
    neg_split = max(30, int(len(neg_pool) * 0.8))
    for w in neg_pool[:neg_split]:
        train_windows.append(w)
        train_targets.append(0)
    for w in neg_pool[neg_split:]:
        val_windows.append(w)
        val_targets.append(0)

    print(f"Extracting embeddings: train={len(train_windows)} windows, val={len(val_windows)} windows...")
    x_train = extractor.extract_batch(np.stack(train_windows, axis=0))
    y_train = np.array(train_targets, dtype=np.int64)
    x_val = extractor.extract_batch(np.stack(val_windows, axis=0))
    y_val = np.array(val_targets, dtype=np.int64)

    # Mix in thousands of pre-extracted diverse real speech/music/noise embeddings from openWakeWord
    oww_neg_val = np.zeros((0, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)
    if not args.skip_oww_neg:
        oww_path = ensure_oww_negative_features()
        oww_neg_train, oww_neg_val = sample_oww_negative_embeddings(
            oww_path,
            train_count=args.oww_neg_train,
            val_count=args.oww_neg_val,
        )
        print(f"Loaded openWakeWord diverse negatives: train={len(oww_neg_train)}, unseen_val={len(oww_neg_val)}")
        x_train = np.concatenate([x_train, oww_neg_train], axis=0)
        y_train = np.concatenate([y_train, np.zeros(len(oww_neg_train), dtype=np.int64)], axis=0)
        x_val = np.concatenate([x_val, oww_neg_val], axis=0)
        y_val = np.concatenate([y_val, np.zeros(len(oww_neg_val), dtype=np.int64)], axis=0)

    # Compute split-half centered-cosine OOD prototypes (first 0.8s + second 0.8s must BOTH match)
    flat_dim = EMB_SEQ_LEN * EMB_DIM
    half_dim = (EMB_SEQ_LEN // 2) * EMB_DIM
    bg_embs_flat = x_train[y_train == 0].reshape(-1, flat_dim)
    bg_mean = bg_embs_flat.mean(axis=0).astype(np.float32)
    class_protos_h1 = np.zeros((len(labels), half_dim), dtype=np.float32)
    class_protos_h2 = np.zeros((len(labels), half_dim), dtype=np.float32)
    min_cmd_sim: dict[str, float] = {}
    for idx, name in enumerate(labels):
        if idx == 0:
            continue
        cls_flat = x_train[y_train == idx].reshape(-1, flat_dim) - bg_mean
        h1 = cls_flat[:, :half_dim]
        h2 = cls_flat[:, half_dim:]
        h1_norm = h1 / (np.linalg.norm(h1, axis=1, keepdims=True) + 1e-6)
        h2_norm = h2 / (np.linalg.norm(h2, axis=1, keepdims=True) + 1e-6)
        p1 = h1_norm.mean(axis=0)
        p1 = p1 / (np.linalg.norm(p1) + 1e-6)
        p2 = h2_norm.mean(axis=0)
        p2 = p2 / (np.linalg.norm(p2) + 1e-6)
        class_protos_h1[idx] = p1.astype(np.float32)
        class_protos_h2[idx] = p2.astype(np.float32)

        bg_sub = bg_embs_flat[: min(len(bg_embs_flat), 4000)] - bg_mean
        bg_h1 = bg_sub[:, :half_dim]
        bg_h2 = bg_sub[:, half_dim:]
        bg_h1_n = bg_h1 / (np.linalg.norm(bg_h1, axis=1, keepdims=True) + 1e-6)
        bg_h2_n = bg_h2 / (np.linalg.norm(bg_h2, axis=1, keepdims=True) + 1e-6)
        bg_min_sims = np.minimum(bg_h1_n @ p1, bg_h2_n @ p2)
        cmd_min_sims = np.minimum(h1_norm @ p1, h2_norm @ p2)

        bg_p99 = float(np.percentile(bg_min_sims, 99)) if len(bg_min_sims) else 0.30
        cmd_p10 = float(np.percentile(cmd_min_sims, 10))
        floor_sim = 0.21 if name == "lockdown" else 0.18
        min_cmd_sim[name] = round(max(floor_sim, min(0.46, (bg_p99 + cmd_p10) * 0.5)), 3)
        print(f"  Split-Half OOD [{name}]: cmd_p10={cmd_p10:.3f}, bg_p99={bg_p99:.3f} -> gate={min_cmd_sim[name]}")

    # Build dense 80ms stream cache from background + wind + confuser speech + self-voice partials
    stream_neg_embs_list: list[np.ndarray] = []
    for clip in bg_clips:
        se = stream_embeddings_for_clip(extractor, clip)
        if len(se) > 0:
            stream_neg_embs_list.append(se)
    for clip in tts_clips:
        padded = np.concatenate([np.zeros(8000, dtype=np.float32), clip, np.zeros(12000, dtype=np.float32)])
        se = stream_embeddings_for_clip(extractor, padded)
        if len(se) > 0:
            stream_neg_embs_list.append(se)
    # Use a deterministic subset of self-voice partial/swapped streams for hard-negative mining
    rng_stream = random.Random(123)
    sampled_self_negs = list(self_hard_neg_clips)
    rng_stream.shuffle(sampled_self_negs)
    for clip in sampled_self_negs[: min(len(sampled_self_negs), 160)]:
        padded = np.concatenate([np.zeros(8000, dtype=np.float32), clip, np.zeros(12000, dtype=np.float32)])
        se = stream_embeddings_for_clip(extractor, padded)
        if len(se) > 0:
            stream_neg_embs_list.append(se)
    wind_stream_clips = build_synthetic_noise_windows(16, np_rng)
    for w_clip in wind_stream_clips:
        se = stream_embeddings_for_clip(extractor, w_clip)
        if len(se) > 0:
            stream_neg_embs_list.append(se)
    stream_neg_embs = (
        np.concatenate(stream_neg_embs_list, axis=0)
        if stream_neg_embs_list
        else np.zeros((0, EMB_SEQ_LEN, EMB_DIM), dtype=np.float32)
    )

    def _run_training_phase(x_tr: np.ndarray, y_tr: np.ndarray, epochs: int, lr: float, model_obj: KwsCommandHead) -> None:
        counts = np.bincount(y_tr, minlength=len(labels)).astype(np.float32)
        weights = counts.sum() / np.maximum(counts, 1.0)
        weights = weights / weights.mean()
        weights[0] *= 1.5
        class_weights = torch.tensor(weights, dtype=torch.float32)

        train_loader = DataLoader(
            TensorDataset(torch.from_numpy(x_tr), torch.from_numpy(y_tr)),
            batch_size=64,
            shuffle=True,
        )
        optimizer = torch.optim.AdamW(model_obj.parameters(), lr=lr, weight_decay=2e-2)
        scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, T_max=max(1, epochs))
        x_val_t = torch.from_numpy(x_val)

        best_score = -1.0
        best_state = {k: v.clone() for k, v in model_obj.state_dict().items()}

        for epoch in range(1, epochs + 1):
            model_obj.train()
            total_loss = 0.0
            for bx, by in train_loader:
                optimizer.zero_grad()
                probs, _ = model_obj(bx)
                log_probs = torch.log(torch.clamp(probs, min=1e-7))
                # Mild label smoothing (0.04) prevents overconfident 0.999 extrapolation on unseen audio
                nll = nn.functional.nll_loss(log_probs, by, weight=class_weights)
                smooth = -log_probs.mean(dim=-1).mean()
                loss = 0.96 * nll + 0.04 * smooth
                loss.backward()
                optimizer.step()
                total_loss += float(loss.item()) * len(bx)
            scheduler.step()

            model_obj.eval()
            with torch.no_grad():
                val_probs, _ = model_obj(x_val_t)
                val_probs_np = val_probs.numpy()
                val_preds = np.argmax(val_probs_np, axis=1)
                val_acc = float(np.mean(val_preds == y_val))
                bg_mask = y_val == 0
                bg_fp = float(np.mean(val_preds[bg_mask] != 0)) if np.any(bg_mask) else 0.0
                score = val_acc - 1.0 * bg_fp
                if score >= best_score:
                    best_score = score
                    best_state = {k: v.clone() for k, v in model_obj.state_dict().items()}

            if epoch == 1 or epoch % 5 == 0 or epoch == epochs:
                print(
                    f"Epoch {epoch:02d}/{epochs} | loss={total_loss / len(x_tr):.4f} "
                    f"| val_acc={val_acc * 100:.1f}% | bg_false_positive={bg_fp * 100:.2f}%"
                )

        model_obj.load_state_dict(best_state)
        model_obj.eval()

    model = KwsCommandHead(
        num_classes=len(labels),
        bg_mean=bg_mean,
        class_protos_h1=class_protos_h1,
        class_protos_h2=class_protos_h2,
    )
    print("\n--- Phase 1 Training ---")
    _run_training_phase(x_train, y_train, epochs=max(10, args.epochs // 2), lr=1.5e-3, model_obj=model)

    # Phase 2: Hard-Negative Mining across full 80ms stream + unseen diverse negatives
    hard_chunks: list[np.ndarray] = []
    if len(stream_neg_embs) > 0:
        with torch.no_grad():
            s_probs, _ = model(torch.from_numpy(stream_neg_embs))
            hard_idx = np.where(np.max(s_probs.numpy()[:, 1:], axis=1) >= 0.15)[0]
        print(f"\nHard-Negative Mining (80ms BG+Wind): scanned {len(stream_neg_embs)} steps, mined {len(hard_idx)} spikes.")
        if len(hard_idx) > 0:
            hard_chunks.append(stream_neg_embs[hard_idx])
    if not args.skip_oww_neg:
        oww_arr = np.load(str(oww_path), mmap_mode="r")
        oww_split = int(oww_arr.shape[0] * 0.72)
        contig_count = min(250000, oww_split - EMB_SEQ_LEN)
        if contig_count > 0:
            contig_wins = np.lib.stride_tricks.sliding_window_view(
                oww_arr[: contig_count + EMB_SEQ_LEN - 1],
                (EMB_SEQ_LEN, EMB_DIM),
            )[:, 0, :, :]
            with torch.no_grad():
                c_probs_list = []
                for cs in range(0, len(contig_wins), 4096):
                    chunk = torch.from_numpy(np.ascontiguousarray(contig_wins[cs : cs + 4096], dtype=np.float32))
                    cp, _ = model(chunk)
                    c_probs_list.append(cp.numpy()[:, 1:])
                c_probs = np.concatenate(c_probs_list, axis=0)
                hard_c_idx = np.where(np.max(c_probs, axis=1) >= 0.15)[0]
            print(f"Hard-Negative Mining (OOW contiguous 80ms stream): scanned {len(contig_wins)} steps, mined {len(hard_c_idx)} spikes.")
            if len(hard_c_idx) > 0:
                hard_chunks.append(np.ascontiguousarray(contig_wins[hard_c_idx[:3500]], dtype=np.float32))

    if hard_chunks:
        mined = np.concatenate(hard_chunks, axis=0)
        x_train_p2 = np.concatenate([x_train, mined, mined], axis=0)
        y_train_p2 = np.concatenate([y_train, np.zeros(len(mined) * 2, dtype=np.int64)], axis=0)
        print("--- Phase 2 Hard-Negative Fine-tuning ---")
        _run_training_phase(x_train_p2, y_train_p2, epochs=max(10, args.epochs - args.epochs // 2), lr=8e-4, model_obj=model)

    with torch.no_grad():
        val_probs_t, _ = model(torch.from_numpy(x_val))
        val_probs = val_probs_t.numpy()
        val_preds = np.argmax(val_probs, axis=1)

    print("\nValidation breakdown by class:")
    for idx, name in enumerate(labels):
        mask = y_val == idx
        if np.any(mask):
            acc = float(np.mean(val_preds[mask] == idx))
            print(f"  {name:<20} acc={acc * 100:5.1f}% (n={int(mask.sum())})")

    if len(stream_neg_embs) > 0:
        with torch.no_grad():
            final_probs, final_sims = model(torch.from_numpy(stream_neg_embs))
            fp_arr = final_probs.numpy()[:, 1:]
            sim_arr = final_sims.numpy()[:, 1:]
            max_prob = float(np.max(fp_arr))
            gated_hits = int(np.sum((fp_arr >= 0.80) & (sim_arr >= 0.38)))
            print(f"80ms Stream Audit (BG+Wind, {len(stream_neg_embs)} steps): max_cmd_prob={max_prob:.3f}, gated_hits={gated_hits}")

    export_dir = Path(args.export_dir)
    export_dir.mkdir(parents=True, exist_ok=True)
    head_onnx_path = export_dir / "commands_head.onnx"
    labels_json_path = export_dir / "labels.json"

    dummy_input = torch.randn(1, EMB_SEQ_LEN, EMB_DIM, dtype=torch.float32)
    torch.onnx.export(
        model,
        dummy_input,
        str(head_onnx_path),
        input_names=["embeddings"],
        output_names=["probabilities", "similarities"],
        dynamic_axes={
            "embeddings": {0: "batch"},
            "probabilities": {0: "batch"},
            "similarities": {0: "batch"},
        },
        opset_version=17,
        dynamo=False,
    )

    # Verify ONNX outputs match PyTorch outputs
    ort_sess = ort.InferenceSession(str(head_onnx_path), providers=["CPUExecutionProvider"])
    ort_probs, ort_sims = ort_sess.run(None, {"embeddings": x_val[:4]})
    torch_probs, torch_sims = model(torch.from_numpy(x_val[:4]))
    max_diff = max(
        float(np.max(np.abs(ort_probs - torch_probs.detach().numpy()))),
        float(np.max(np.abs(ort_sims - torch_sims.detach().numpy()))),
    )
    print(f"\nExported ONNX verified (max diff vs PyTorch = {max_diff:.2e}): {head_onnx_path}")

    metadata = {
        "sample_rate": SAMPLE_RATE,
        "step_samples": STEP_SAMPLES,
        "mel_overlap_samples": 480,
        "mel_context_frames": MEL_CONTEXT_FRAMES,
        "mel_step_frames": MEL_STEP_FRAMES,
        "embedding_seq_len": EMB_SEQ_LEN,
        "embedding_dim": EMB_DIM,
        "labels": labels,
        "thresholds": {name: default_threshold_for(name) for name in labels if name != "background"},
        "min_similarities": {
            name: (
                min_cmd_sim[name]
                if name == "lockdown"
                else (min(max(min_cmd_sim[name], 0.16), 0.18) if name == "mute_notifications" else min(min_cmd_sim[name], 0.12))
            )
            for name in labels if name != "background"
        },
        "consecutive_hits": {name: (2 if name == "lockdown" else 1) for name in labels if name != "background"},
    }
    labels_json_path.write_text(json.dumps(metadata, indent=2), encoding="utf-8")

    if not args.no_copy:
        assets_dir = Path(args.android_assets_dir)
        assets_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(head_onnx_path, assets_dir / "commands_head.onnx")
        shutil.copy2(labels_json_path, assets_dir / "labels.json")
        shutil.copy2(mel_path, assets_dir / "melspectrogram.onnx")
        shutil.copy2(emb_path, assets_dir / "embedding_model.onnx")
        print(f"Copied 4 ONNX/config files into Android assets: {assets_dir}")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Train custom multi-class KWS classifier on recorded audio.")
    parser.add_argument("--data-dir", default=str(DEFAULT_DATA_DIR), help="Directory containing <label>/*.wav")
    parser.add_argument("--export-dir", default=str(DEFAULT_EXPORT_DIR), help="Output directory for ONNX & labels.json")
    parser.add_argument("--android-assets-dir", default=str(DEFAULT_ANDROID_ASSETS_DIR), help="Android assets/kws dir")
    parser.add_argument("--epochs", type=int, default=30, help="Training epochs")
    parser.add_argument("--aug-factor", type=int, default=22, help="Augmented variants per training recording")
    parser.add_argument("--skip-tts", action="store_true", help="Skip downloading/synthesizing edge-tts negatives")
    parser.add_argument("--skip-oww-neg", action="store_true", help="Skip openWakeWord 176MB negative feature dataset")
    parser.add_argument("--oww-neg-train", type=int, default=8000, help="Count of openWakeWord negative windows for training")
    parser.add_argument("--oww-neg-val", type=int, default=3000, help="Count of unseen openWakeWord negative windows for val")
    parser.add_argument("--exclude", nargs="*", default=[], help="Command folders to exclude from positive classes (kept as negative background)")
    parser.add_argument("--no-copy", action="store_true", help="Do not copy trained artifacts to Android assets")
    return parser.parse_args()


if __name__ == "__main__":
    train_and_export(parse_args())
