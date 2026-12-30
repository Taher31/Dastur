"""Microphone capture and speech preparation for Dastur Desktop."""

from __future__ import annotations

import math
import threading
import time
import wave
from pathlib import Path

import numpy as np

SAMPLE_RATE = 16000
FRAME = 320  # 20 ms at 16 kHz


class AudioError(RuntimeError):
    pass


def resample_to_16k(x: np.ndarray, rate: int) -> np.ndarray:
    """Lightweight resampling for devices that capture at 44.1/48 kHz."""
    if rate == SAMPLE_RATE or len(x) == 0:
        return x.astype(np.float32)
    # Averaging a short window first acts as an anti-alias low-pass before interpolation.
    width = max(1, int(round(rate / SAMPLE_RATE)))
    if width > 1 and len(x) >= width:
        kernel = np.hanning(width + 2)[1:-1]
        kernel = kernel / kernel.sum()
        x = np.convolve(x, kernel, mode="same")
    n_out = max(1, int(round(len(x) * SAMPLE_RATE / rate)))
    src = np.linspace(0, len(x) - 1, n_out, dtype=np.float64)
    return np.interp(src, np.arange(len(x), dtype=np.float64), x).astype(np.float32)


class MicRecorder:
    """Push-to-talk recorder with a pre-opened, stopped input stream.

    Opening the Windows audio device takes 0.5–1.3 s, which would clip the first words when
    recording starts on the hotkey. The stream is therefore opened once at startup and kept
    stopped (not capturing); starting/stopping it later takes milliseconds.
    """

    def __init__(self) -> None:
        self._stream = None
        self._rate = SAMPLE_RATE
        self._frames: list[np.ndarray] = []
        self._frames_len = 0
        self._lock = threading.RLock()
        self._recording = False
        self._primed = False
        self._prime_error: str | None = None
        self.level = 0.0
        self.limit_reached = False
        self.started_at = 0.0
        self.max_seconds = 60.0
        self.device_label = ""

    @property
    def recording(self) -> bool:
        return self._recording

    # ------------------------------------------------------------------ open / prime
    def prime(self) -> None:
        """Opens the best input stream without starting capture."""
        with self._lock:
            if self._primed and self._stream is not None:
                return
            import sounddevice as sd

            errors: list[str] = []
            candidates: list[tuple[int | None, int, str]] = []
            try:
                apis = sd.query_hostapis()
                wasapi = next((i for i, api in enumerate(apis) if "WASAPI" in str(api["name"])), None)
                if wasapi is not None:
                    dev = int(apis[wasapi].get("default_input_device", -1))
                    if dev >= 0:
                        info = sd.query_devices(dev)
                        rate = int(round(float(info["default_samplerate"]))) or 48000
                        candidates.append((dev, rate, f"WASAPI:{info['name']}:{rate}"))
            except Exception as exc:  # noqa: BLE001
                errors.append(f"wasapi query: {exc}")
            # MME default device (PortAudio resamples to 16 kHz reliably on Windows)
            candidates.append((None, SAMPLE_RATE, "default:16000"))

            for device, rate, label in candidates:
                stream = None
                try:
                    stream = sd.InputStream(
                        samplerate=rate,
                        channels=1,
                        dtype="float32",
                        blocksize=max(160, int(rate * 0.02)),
                        device=device,
                        callback=self._callback,
                    )
                    # Verify capture can actually start, then immediately stop again.
                    stream.start()
                    stream.stop()
                    self._stream = stream
                    self._rate = rate
                    self.device_label = label
                    self._primed = True
                    self._prime_error = None
                    self.level = 0.0
                    return
                except Exception as exc:  # noqa: BLE001
                    errors.append(f"{label}: {exc}")
                    if stream is not None:
                        try:
                            stream.close()
                        except Exception:
                            pass
            self._primed = False
            self._stream = None
            self._prime_error = errors[-1] if errors else "no input device"
            raise AudioError("میکروفون در دسترس نیست. اتصال میکروفون را بررسی کن.")

    def _callback(self, indata, frames, time_info, status) -> None:  # PortAudio thread
        if not self._recording:
            return
        block = indata[:, 0].copy()
        with self._lock:
            if not self._recording:
                return
            self._frames.append(block)
            self._frames_len += len(block)
            if time.monotonic() - self.started_at >= self.max_seconds:
                self.limit_reached = True
        block_rms = float(np.sqrt(np.mean(block * block))) if len(block) else 0.0
        target = min(1.0, block_rms * 9.0)
        # Fast attack / calm release keeps the live meter lively but not jittery.
        self.level = max(target, self.level * 0.72)

    # ------------------------------------------------------------------ record
    def start(self, max_seconds: float = 60.0) -> None:
        with self._lock:
            if self._stream is None or not self._primed:
                # prime() acquires the same RLock, fine.
                self.prime()
            self._frames = []
            self._frames_len = 0
            self.limit_reached = False
            self.max_seconds = max_seconds
            self.started_at = time.monotonic()
            self.level = 0.0
            self._recording = True
            try:
                self._stream.start()
            except Exception:
                # Device may have been unplugged/changed; rebuild the stream once.
                self._recording = False
                self.close_stream()
                self.prime()
                self._recording = True
                self._stream.start()

    def stop(self) -> np.ndarray:
        with self._lock:
            self._recording = False
            stream = self._stream
            frames = self._frames
            self._frames = []
            length = self._frames_len
            self._frames_len = 0
            rate = self._rate
        if stream is not None:
            try:
                stream.stop()
            except Exception:
                pass
        self.level = 0.0
        if not frames:
            return np.zeros(0, dtype=np.float32)
        samples = np.concatenate(frames).astype(np.float32, copy=False)
        return resample_to_16k(samples, rate)

    def cancel(self) -> None:
        with self._lock:
            self._recording = False
            stream = self._stream
            self._frames = []
            self._frames_len = 0
        if stream is not None:
            try:
                stream.stop()
            except Exception:
                pass
        self.level = 0.0

    def close_stream(self) -> None:
        with self._lock:
            self._recording = False
            stream, self._stream = self._stream, None
            self._primed = False
        if stream is not None:
            try:
                stream.stop()
            except Exception:
                pass
            try:
                stream.close()
            except Exception:
                pass

    # Backwards-compatible alias
    def close(self) -> None:
        self.close_stream()


def prepare_speech(samples: np.ndarray, rate: int = SAMPLE_RATE) -> np.ndarray | None:
    """Removes silence around an utterance and returns None when nothing was said."""
    if samples is None or len(samples) == 0:
        return None
    if rate != SAMPLE_RATE:
        samples = resample_to_16k(samples, rate)
    x = np.asarray(samples, dtype=np.float32)
    x = x - float(x.mean())
    if len(x) < int(SAMPLE_RATE * 0.18):
        return None
    overall = float(np.sqrt(np.mean(x * x)))
    if overall < 0.0022:
        return None
    n_frames = len(x) // FRAME
    if n_frames == 0:
        return None
    frames = x[: n_frames * FRAME].reshape(n_frames, FRAME)
    rms = np.sqrt(np.mean(frames * frames, axis=1))
    peak = float(rms.max())
    if peak < 0.006:
        return None
    threshold = max(0.0022, peak * 0.07)
    voiced = np.where(rms > threshold)[0]
    if len(voiced) == 0:
        return None
    if (int(voiced[-1]) - int(voiced[0]) + 1) * FRAME < int(SAMPLE_RATE * 0.12):
        return None
    pad_before = int(SAMPLE_RATE * 0.15)
    pad_after = int(SAMPLE_RATE * 0.22)
    start = max(0, int(voiced[0]) * FRAME - pad_before)
    end = min(len(x), (int(voiced[-1]) + 1) * FRAME + pad_after)
    segment = x[start:end]
    pad = np.zeros(int(SAMPLE_RATE * 0.18), dtype=np.float32)
    return np.concatenate([pad, segment, pad]).astype(np.float32)


def load_test_wav(path: str | Path) -> np.ndarray:
    """Loads a mono 16-bit PCM WAV for automated testing (--test-audio)."""
    with wave.open(str(path), "rb") as wav:
        channels = wav.getnchannels()
        rate = wav.getframerate()
        width = wav.getsampwidth()
        raw = wav.readframes(wav.getnframes())
    if width != 2:
        raise ValueError("only 16-bit PCM WAV is supported for --test-audio")
    data = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    if channels > 1:
        data = data.reshape(-1, channels).mean(axis=1)
    return resample_to_16k(data.astype(np.float32), rate)


def audio_devices_summary() -> str:
    """Human-readable default input for diagnostics."""
    try:
        import sounddevice as sd

        info = sd.query_devices(kind="input")
        return f"{info['name']} ({int(info['default_samplerate'])} Hz)"
    except Exception as exc:
        return f"unavailable: {exc}"


def format_seconds(seconds: float) -> str:
    return f"{seconds:.1f}s" if math.isfinite(seconds) else "?"
