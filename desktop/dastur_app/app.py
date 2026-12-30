"""Application wiring for Dastur Desktop (tray, hotkeys, recorder, recognizer, popup)."""

from __future__ import annotations

import argparse
import logging
import logging.handlers
import math
import queue
import sys
import threading
import time
import tkinter as tk
from pathlib import Path

import numpy as np

from . import APP_ID, APP_NAME_FA, __version__
from . import winapi
from .audio import AudioError, MicRecorder, SAMPLE_RATE, load_test_wav, prepare_speech
from .config import HOTKEYS, MAX_RECORD_SECONDS, Settings, app_local_dir
from .engine import EngineService, find_model_dir
from .hotkeys import HotkeyListener
from .ui import DasturUI, UIHooks, load_tray_image

log = logging.getLogger("dastur.app")


def setup_logging() -> None:
    try:
        folder = app_local_dir()
        folder.mkdir(parents=True, exist_ok=True)
        handler = logging.handlers.RotatingFileHandler(
            folder / "dastur-desktop.log", maxBytes=512 * 1024, backupCount=2, encoding="utf-8"
        )
    except Exception:
        handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(name)s: %(message)s"))
    root_logger = logging.getLogger()
    root_logger.setLevel(logging.INFO)
    root_logger.addHandler(handler)


class DasturApp:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.preview = args.preview
        self.test_audio: np.ndarray | None = None
        if args.test_audio:
            try:
                self.test_audio = load_test_wav(args.test_audio)
                log.info("test audio loaded: %.2fs", len(self.test_audio) / SAMPLE_RATE)
            except Exception as exc:
                log.exception("cannot load test audio")
                winapi.message_box(f"فایل صدای آزمایشی خوانده نشد:\n{exc}", APP_NAME_FA, 0x10)
                raise SystemExit(2)

        self.settings = Settings.load()
        self.settings.auto_start = winapi.is_autostart_enabled()
        if args.auto_paste:
            self.settings.auto_paste = True
        if args.hotkey and args.hotkey in HOTKEYS:
            self.settings.hotkey = args.hotkey

        self.events: "queue.Queue[tuple]" = queue.Queue()
        self.recorder = MicRecorder()
        self.hotkeys: HotkeyListener | None = None
        self.engine_service: EngineService | None = None
        self.tray = None
        self.generation = 0
        self.target_hwnd = 0
        self.recording_started = 0.0
        self.engine_ready = False
        self.engine_error: str | None = None
        self._closing = False

        self.root = tk.Tk()
        self.root.withdraw()
        self.root.title(APP_NAME_FA)
        self.ui = DasturUI(
            self.root,
            self.settings,
            UIHooks(
                set_hotkey=self._set_hotkey,
                set_auto_paste=self._set_auto_paste,
                set_auto_start=self._set_auto_start,
            ),
            level_provider=lambda: self.recorder.level if self.ui.state == "recording" else 0.0,
        )
        self.ui.set_tray_notifier(self._update_tray_menu)

    # ------------------------------------------------------------------ startup
    def run(self) -> None:
        if self.preview:
            self._run_preview()
            return

        self.hotkeys = HotkeyListener(self.settings, self.events)
        self.hotkeys.start()

        self._start_tray()

        model_dir = find_model_dir()
        log.info("model dir: %s", model_dir)
        if model_dir is None:
            self.engine_error = "فایل‌های مدل شنوا پیدا نشد."
            self.events.put(("engine_error", self.engine_error))
        else:
            self.engine_service = EngineService(model_dir, self.events)
            self.engine_service.start()

        if self.test_audio is None:
            threading.Thread(target=self._prime_recorder, name="dastur-mic-prime", daemon=True).start()

        if self.args.settings:
            self.ui.show_settings()

        show_welcome = not self.args.hidden and not self.test_audio and not self.args.settings
        if show_welcome:
            self.ui.show_welcome(loading=not self.engine_ready, error=None)

        self.root.after(25, self._pump)
        self.root.after(120, self._watchdog)
        self.root.protocol("WM_DELETE_WINDOW", lambda: None)
        try:
            self.root.mainloop()
        finally:
            self._cleanup()

    def _prime_recorder(self) -> None:
        started = time.perf_counter()
        try:
            self.recorder.prime()
            log.info(
                "microphone primed in %.2fs (%s)", time.perf_counter() - started, self.recorder.device_label
            )
        except AudioError as exc:
            log.warning("microphone prime failed: %s", exc)
        except Exception:
            log.exception("microphone prime failed")

    def _run_preview(self) -> None:
        state = self.args.preview
        if state in ("recording",):
            self.ui.show_recording(fake_level=lambda t: 0.3 + 0.55 * abs(math.sin(t * 3.7))
                                   * (0.55 + 0.45 * abs(math.sin(t * 1.3))))
        elif state == "processing":
            self.ui.show_processing()
        elif state == "welcome":
            self.ui.show_welcome(loading=False)
            self.ui._hide_at = None
        elif state == "welcome_loading":
            self.ui.show_welcome(loading=True)
        elif state == "result":
            self.ui.show_result(
                "سلام، فردا ساعت هفت صبح با آبفا قرار داریم. لطفاً یادم بنداز که مدارک رو هم ببرم.",
                pasted=False,
            )
            self.ui._hide_at = None
        elif state == "result_pasted":
            self.ui.show_result("یادداشت کن امروز رفتم بانک و با علی جلسه داشتم.", pasted=True)
            self.ui._hide_at = None
        elif state == "error":
            self.ui.show_error("صدایی نشنیدم", "نزدیک میکروفون و بلندتر حرف بزن")
            self.ui._hide_at = None
        elif state == "settings":
            self.ui._engine_status = "مدل آفلاین شنوا — آماده (۲٫۴ ثانیه)"
            self.ui.show_settings()
        elif state == "mic":
            self.ui.show_welcome(loading=False)
            self.ui._hide_at = None
        seconds = float(self.args.preview_seconds)
        self.root.after(int(seconds * 1000), self._quit)
        self.root.after(25, self._pump)
        self.root.mainloop()
        self._cleanup()

    # ------------------------------------------------------------------ tray
    def _start_tray(self) -> None:
        try:
            import pystray

            image = load_tray_image(64)
            menu = pystray.Menu(
                pystray.MenuItem(APP_NAME_FA, None, enabled=False),
                pystray.Menu.SEPARATOR,
                pystray.MenuItem("راهنما و تنظیمات…", self._tray_help, default=True),
                pystray.MenuItem(
                    "چسباندن خودکار متن",
                    self._tray_toggle_paste,
                    checked=lambda item: self.settings.auto_paste,
                ),
                pystray.Menu.SEPARATOR,
                pystray.MenuItem("خروج", self._tray_quit),
            )
            self.tray = pystray.Icon(APP_ID, image, APP_NAME_FA, menu)
            threading.Thread(target=self.tray.run, name="dastur-tray", daemon=True).start()
        except Exception:
            log.exception("tray icon unavailable")
            self.tray = None

    def _update_tray_menu(self) -> None:
        if self.tray is not None:
            try:
                self.tray.update_menu()
            except Exception:
                pass

    def _tray_help(self, _icon=None, _item=None) -> None:
        self.events.put(("open_settings",))

    def _tray_toggle_paste(self, _icon=None, _item=None) -> None:
        self.events.put(("toggle_paste",))

    def _tray_quit(self, _icon=None, _item=None) -> None:
        self.events.put(("quit",))

    # ------------------------------------------------------------------ settings callbacks (called on Tk thread)
    def _set_hotkey(self, value: str) -> None:
        if value not in HOTKEYS:
            return
        self.settings.hotkey = value
        self.settings.save()
        if self.hotkeys is not None:
            self.hotkeys.reset()
        log.info("hotkey changed to %s", value)

    def _set_auto_paste(self, value: bool) -> None:
        self.settings.auto_paste = bool(value)
        self.settings.save()
        self._update_tray_menu()
        log.info("auto_paste=%s", self.settings.auto_paste)

    def _set_auto_start(self, value: bool) -> None:
        try:
            winapi.set_autostart(bool(value))
            self.settings.auto_start = bool(value)
            self.settings.save()
            log.info("auto_start=%s", self.settings.auto_start)
        except Exception as exc:
            log.exception("autostart failed")
            self.settings.auto_start = winapi.is_autostart_enabled()
            self.ui.show_error("تنظیم اجرای خودکار ناموفق بود", str(exc))

    # ------------------------------------------------------------------ event pump
    def _pump(self) -> None:
        if self._closing:
            return
        try:
            while True:
                event = self.events.get_nowait()
                self._handle(event)
        except queue.Empty:
            pass
        except Exception:
            log.exception("event pump failed")
        if not self._closing:
            self.root.after(25, self._pump)

    def _handle(self, event: tuple) -> None:
        kind = event[0]
        if kind == "hot_down":
            self._on_hot_down()
        elif kind == "hot_up":
            self._on_hot_up()
        elif kind == "other_key":
            if self.ui.state == "recording":
                log.info("cancelled recording: another key (%s) was pressed", event[1])
                self._cancel_recording(hide=True)
        elif kind == "esc":
            if self.ui.state == "recording":
                self._cancel_recording(hide=True)
            elif self.ui.state != "idle":
                self.ui.popup_hide()
        elif kind == "engine_ready":
            self.engine_ready = True
            self.engine_error = None
            log.info("engine ready in %.2fs", event[1])
            self.ui.on_engine_ready(float(event[1]))
        elif kind == "engine_error":
            self.engine_error = str(event[1])
            log.error("engine error: %s", self.engine_error)
            self.ui.on_engine_error(self.engine_error)
        elif kind == "result":
            self._on_result(int(event[1]), str(event[2]), float(event[3]), event[4])
        elif kind == "open_settings":
            self.ui.show_settings()
        elif kind == "toggle_paste":
            self.settings.auto_paste = not self.settings.auto_paste
            self.settings.save()
            self._update_tray_menu()
            self.ui._refresh_settings_vars()
        elif kind == "quit":
            self._quit()

    # ------------------------------------------------------------------ recording flow
    def _on_hot_down(self) -> None:
        if self._closing or self.ui.state == "recording":
            return
        self.generation += 1
        self.generation_id = self.generation
        self.target_hwnd = winapi.foreground_window()
        log.info(
            "hotkey down: target hwnd=%s title=%r",
            self.target_hwnd, winapi.window_title(self.target_hwnd),
        )
        if self.test_audio is not None:
            self.recording_started = time.monotonic()
            self.ui.show_recording(
                fake_level=lambda t: 0.25 + 0.55 * abs(math.sin(t * 4.1)) *
                (0.55 + 0.45 * abs(math.sin(t * 1.7)))
            )
            log.info("test hotkey down (test audio)")
            return
        try:
            self.recorder.start(max_seconds=MAX_RECORD_SECONDS)
        except AudioError as exc:
            log.warning("microphone unavailable: %s", exc)
            self.ui.show_error("میکروفون در دسترس نیست", str(exc))
            return
        self.recording_started = time.monotonic()
        self.ui.show_recording()
        log.info(
            "recording started (target hwnd=%s '%s', mic=%s)",
            self.target_hwnd, winapi.window_title(self.target_hwnd), self.recorder.device_label,
        )

    def _on_hot_up(self) -> None:
        if self.ui.state != "recording":
            return
        self._finish_recording()

    def _finish_recording(self) -> None:
        generation = getattr(self, "generation_id", self.generation)
        duration = time.monotonic() - self.recording_started
        if self.test_audio is not None:
            samples = prepare_speech(self.test_audio)
        else:
            if duration < 0.25:
                log.info("very short press (%.2fs) ignored", duration)
                self.ui.popup_hide()
                return
            raw = self.recorder.stop()
            samples = prepare_speech(raw)
        if samples is None or len(samples) < int(SAMPLE_RATE * 0.18):
            log.info("no speech in %.2fs recording", duration)
            self.ui.show_error("صدایی نشنیدم", "نزدیک میکروفون و بلندتر حرف بزن")
            return
        self.ui.show_processing()
        log.info("recording stopped (%.2fs -> %.2fs speech), transcribing", duration, len(samples) / SAMPLE_RATE)
        if self.engine_service is None:
            message = self.engine_error or "فایل‌های مدل شنوا پیدا نشد."
            self.events.put(("result", generation, "", 0.0, message))
        else:
            self.engine_service.submit(generation, samples)

    def _cancel_recording(self, hide: bool) -> None:
        if self.hotkeys is not None:
            self.hotkeys.reset()
        self.recorder.cancel()
        self.generation += 1
        if hide:
            self.ui.popup_hide()

    def _on_result(self, generation: int, text: str, seconds: float, error: str | None) -> None:
        if generation != getattr(self, "generation_id", -1):
            log.info("discarding stale result for generation %s", generation)
            return
        if error:
            log.error("transcription error: %s", error)
            self.ui.show_error("مشکلی پیش آمد", error)
            return
        text = text.strip()
        log.info("transcription finished in %.2fs: %d chars", seconds, len(text))
        if not text:
            self.ui.show_error("متنی تشخیص داده نشد", "کمی واضح‌تر و نزدیک‌تر به میکروفون حرف بزن")
            return
        copied = winapi.set_clipboard(text)
        pasted = False
        fg_now = winapi.foreground_window()
        log.info(
            "result foreground: hwnd=%s title=%r (target %s '%s')",
            fg_now, winapi.window_title(fg_now), self.target_hwnd, winapi.window_title(self.target_hwnd),
        )
        if self.settings.auto_paste and copied and self.target_hwnd:
            if fg_now == self.target_hwnd and not winapi.is_our_process(fg_now):
                try:
                    winapi.send_paste()
                    pasted = True
                except Exception:
                    log.exception("auto paste failed")
        self.ui.show_result(text, pasted)
        log.info("result shown (copied=%s, pasted=%s)", copied, pasted)

    # ------------------------------------------------------------------ periodic safety checks
    def _watchdog(self) -> None:
        if self._closing:
            return
        try:
            if self.ui.state == "recording" and self.test_audio is None and self.recorder.limit_reached:
                log.info("recording hit %ss limit, stopping", MAX_RECORD_SECONDS)
                self._finish_recording()
        except Exception:
            log.exception("watchdog failed")
        self.root.after(120, self._watchdog)

    # ------------------------------------------------------------------ shutdown
    def _quit(self) -> None:
        if self._closing:
            return
        self._closing = True
        try:
            self.root.quit()
        except Exception:
            pass

    def _cleanup(self) -> None:
        self._closing = True
        try:
            if self.hotkeys is not None:
                self.hotkeys.stop()
        except Exception:
            pass
        try:
            self.recorder.cancel()
        except Exception:
            pass
        try:
            if self.engine_service is not None:
                self.engine_service.stop()
        except Exception:
            pass
        try:
            if self.tray is not None:
                self.tray.stop()
        except Exception:
            pass
        try:
            self.root.destroy()
        except Exception:
            pass
        log.info("Dastur Desktop stopped")


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(prog="dastur-desktop", description="دستور نسخه دسکتاپ — تبدیل گفتار فارسی به متن")
    parser.add_argument("--hidden", action="store_true", help="شروع بدون پاپ‌آپ خوش‌آمد (برای اجرای خودکار)")
    parser.add_argument("--settings", action="store_true", help="باز کردن پنجرهٔ تنظیمات در شروع")
    parser.add_argument("--version", action="store_true", help="نمایش نسخه")
    # hidden / test options
    parser.add_argument("--preview", choices=[
        "welcome", "welcome_loading", "recording", "processing", "result", "result_pasted", "error", "settings", "mic",
    ], help=argparse.SUPPRESS)
    parser.add_argument("--preview-seconds", type=float, default=8.0, help=argparse.SUPPRESS)
    parser.add_argument("--test-audio", help=argparse.SUPPRESS)
    parser.add_argument("--auto-paste", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--hotkey", help=argparse.SUPPRESS)
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    if args.version:
        print(f"{APP_NAME_FA} {__version__}")
        return 0
    setup_logging()
    log.info("starting Dastur Desktop %s (frozen=%s)", __version__, getattr(sys, "frozen", False))
    winapi.enable_dpi_awareness()
    if not args.preview:
        if not winapi.acquire_single_instance("DasturDesktop_SingleInstance_v1"):
            winapi.message_box(
                "دستور نسخه دسکتاپ از قبل اجرا شده است.\nکنار ساعت ویندوز (ناحیهٔ اعلان) دنبال آیکن طلایی بگرد.",
                APP_NAME_FA,
                0x40,
            )
            return 0
    try:
        app = DasturApp(args)
    except SystemExit as exc:
        return int(exc.code or 0)
    except Exception as exc:  # noqa: BLE001
        log.exception("failed to start")
        winapi.message_box(f"اجرای برنامه ممکن نشد:\n{exc}", APP_NAME_FA, 0x10)
        return 1
    try:
        app.run()
    except Exception as exc:  # noqa: BLE001
        log.exception("unhandled error")
        winapi.message_box(f"خطای پیش‌بینی‌نشده:\n{exc}", APP_NAME_FA, 0x10)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
