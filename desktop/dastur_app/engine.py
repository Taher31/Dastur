"""Offline Persian recognizer service (Shenava Rizeh via sherpa-onnx)."""

from __future__ import annotations

import logging
import os
import queue
import sys
import threading
import time
from pathlib import Path

import numpy as np

log = logging.getLogger("dastur.engine")

MODEL_FILES = ("encoder.int4.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")


def find_model_dir() -> Path | None:
    """Locates the Shenava model in the frozen bundle or in the source checkout."""
    candidates: list[Path] = []
    frozen = bool(getattr(sys, "frozen", False))
    if frozen:
        bundle = Path(getattr(sys, "_MEIPASS", Path(sys.executable).parent))
        candidates += [bundle / "models" / "shenava", Path(sys.executable).parent / "models" / "shenava"]
    else:
        here = Path(__file__).resolve().parent
        candidates += [
            here.parent / "models" / "shenava",
            here.parent.parent / "app" / "src" / "main" / "assets" / "shenava",
        ]
    for candidate in candidates:
        try:
            if all((candidate / name).is_file() for name in MODEL_FILES):
                return candidate
        except OSError:
            continue
    return None


class SpeechEngine:
    """Lazily loaded full-context recognizer; only used from one worker thread."""

    def __init__(self, model_dir: Path, num_threads: int | None = None) -> None:
        self.model_dir = Path(model_dir)
        self.num_threads = num_threads or max(2, min(4, os.cpu_count() or 2))
        self._recognizer = None
        self.load_seconds = 0.0

    def load(self) -> None:
        if self._recognizer is not None:
            return
        started = time.perf_counter()
        import sherpa_onnx  # deferred import keeps startup snappy until the worker loads

        d = self.model_dir
        self._recognizer = sherpa_onnx.OfflineRecognizer.from_transducer(
            tokens=str(d / "tokens.txt"),
            encoder=str(d / "encoder.int4.onnx"),
            decoder=str(d / "decoder.int8.onnx"),
            joiner=str(d / "joiner.int8.onnx"),
            num_threads=self.num_threads,
            sample_rate=16000,
            feature_dim=80,
            decoding_method="modified_beam_search",
            max_active_paths=4,
            provider="cpu",
        )
        self.load_seconds = time.perf_counter() - started
        log.info("model loaded in %.2fs (threads=%d, dir=%s)", self.load_seconds, self.num_threads, d)

    def transcribe(self, samples: np.ndarray) -> tuple[str, float]:
        if self._recognizer is None:
            self.load()
        started = time.perf_counter()
        stream = self._recognizer.create_stream()
        stream.accept_waveform(16000, np.asarray(samples, dtype=np.float32))
        self._recognizer.decode_stream(stream)
        text = str(stream.result.text).strip()
        # Whisper-style punctuation: collapse accidental double spaces.
        text = " ".join(text.split())
        return text, time.perf_counter() - started


class EngineService:
    """Background worker: loads the model once, then transcribes queued clips in order."""

    def __init__(self, model_dir: Path | None, events: "queue.Queue") -> None:
        self.model_dir = model_dir
        self.events = events
        self._jobs: "queue.Queue[tuple[int, np.ndarray]]" = queue.Queue()
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, name="dastur-engine", daemon=True)
        self.engine: SpeechEngine | None = None

    def start(self) -> None:
        self._thread.start()

    def submit(self, generation: int, samples: np.ndarray) -> None:
        self._jobs.put((generation, samples))

    def stop(self) -> None:
        self._stop.set()
        self._jobs.put((-1, np.zeros(0, dtype=np.float32)))

    def _run(self) -> None:
        if self.model_dir is None:
            log.error("model files not found")
            self.events.put(("engine_error", "فایل‌های مدل شنوا پیدا نشد."))
        else:
            try:
                self.engine = SpeechEngine(self.model_dir)
                self.engine.load()
                self.events.put(("engine_ready", self.engine.load_seconds))
            except Exception as exc:  # noqa: BLE001
                log.exception("engine load failed")
                self.events.put(("engine_error", f"بارگذاری مدل ممکن نشد: {exc}"))
                self.engine = None
        while not self._stop.is_set():
            generation, samples = self._jobs.get()
            if generation < 0:
                break
            if self.engine is None:
                # Another try in case the model folder appeared meanwhile.
                if self.model_dir is None:
                    self.events.put(("result", generation, "", 0.0, "فایل‌های مدل شنوا پیدا نشد."))
                    continue
                try:
                    self.engine = SpeechEngine(self.model_dir)
                    self.engine.load()
                    self.events.put(("engine_ready", self.engine.load_seconds))
                except Exception as exc:  # noqa: BLE001
                    log.exception("engine reload failed")
                    self.events.put(("result", generation, "", 0.0, f"بارگذاری مدل ممکن نشد: {exc}"))
                    continue
            try:
                started = time.perf_counter()
                text, _decode = self.engine.transcribe(samples)
                self.events.put(("result", generation, text, time.perf_counter() - started, None))
            except Exception as exc:  # noqa: BLE001
                log.exception("transcription failed")
                self.events.put(("result", generation, "", 0.0, f"خطا در تبدیل گفتار: {exc}"))
