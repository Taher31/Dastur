"""Modern floating black bar UI for Dastur Desktop (Windows, Tkinter + Pillow)."""

from __future__ import annotations

import logging
import math
import sys
import time
import tkinter as tk
from collections import deque
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from . import APP_NAME_FA
from . import winapi
from .config import HOTKEYS, Settings

log = logging.getLogger("dastur.ui")

# ------------------------------------------------------------------ palette
KEY = "#000000"        # colour-key for the rounded transparent window (never painted as ink)
INK = "#0B0B0D"
GOLD = "#DCA033"
TEXT = "#F2F2F4"
MUTED = "#9A9AA3"
DIM = "#6E6E78"
RED = "#FF453A"
WHITE_BTN = "#F2F2F5"
CHIP_BG = "#1D1D23"
CHIP_BORDER = "#34343C"

# settings window palette
SBG = "#0A0A0C"
SCARD = "#131317"
SBORDER = "#2A2A31"

FONT = "Segoe UI"

# bar geometry in logical pixels (96 DPI)
BAR_W = 380
BAR_H = 52
REC_D = 36
RESULT_W = 520
ERROR_W = 460
RADIUS_PILL = BAR_H // 2
RESULT_MAX_CHARS = 340


def resource_path(relative: str) -> Path:
    base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent.parent))
    local = base / relative
    if local.exists():
        return local
    return Path(__file__).resolve().parent.parent / relative


def load_tray_image(size: int = 64):
    from PIL import Image

    for rel in ("assets/dastur-256.png", "assets/dastur.ico"):
        path = resource_path(rel)
        try:
            if path.is_file():
                return Image.open(path).convert("RGBA").resize((size, size), Image.LANCZOS)
        except Exception:
            continue
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    from PIL import ImageDraw

    d = ImageDraw.Draw(img)
    d.ellipse((2, 2, size - 2, size - 2), fill="#062B58")
    d.ellipse((size * 0.30, size * 0.30, size * 0.70, size * 0.70), fill=GOLD)
    return img


def fa_digits(text: str) -> str:
    return text.translate(str.maketrans("0123456789.", "۰۱۲۳۴۵۶۷۸۹٫"))


@dataclass
class UIHooks:
    set_hotkey: Callable[[str], None]
    set_auto_paste: Callable[[bool], None]
    set_auto_start: Callable[[bool], None]
    set_bar_on_demand: Callable[[bool], None]
    record_clicked: Callable[[], None]
    open_settings: Callable[[], None]
    quit_app: Callable[[], None]
    save_position: Callable[[int, int], None]


class DasturUI:
    def __init__(
        self,
        root: tk.Tk,
        settings: Settings,
        hooks: UIHooks,
        level_provider: Callable[[], float] | None = None,
    ) -> None:
        self.root = root
        self.settings = settings
        self.hooks = hooks
        self.level_provider = level_provider or (lambda: 0.0)
        self.dpi = winapi.system_dpi()
        self.s = max(1.0, self.dpi / 96.0)
        self.state = "hidden"
        self.W = 0
        self.H = 0
        self._hwnd = 0
        self._x = 0
        self._y = 0
        self._center_x: int | None = settings.bar_center_x
        self._bottom: int | None = settings.bar_bottom
        self._eff_bottom = 0
        self._hit: list[tuple[str, float, float, float, float]] = []
        self._dragging = False
        self._drag_moved = False
        self._drag_dx = 0
        self._drag_dy = 0
        self._collapse_at: float | None = None
        self._collapse_remaining = 0.0
        self._hover = False
        self._result_text = ""
        self._result_pasted = False
        self._result_sub_item: int | None = None
        self._rec_started = 0.0
        self._record_mode = "hold"
        self._fake_level: Callable[[float], float] | None = None
        self._wave_vals: deque[float] = deque([0.0] * 22, maxlen=22)
        self._timer_item: int | None = None
        self._rec_dot_item: int | None = None
        self._wave_bounds = (0.0, 0.0)
        self._spinner_center = (0.0, 0.0)
        self._bg_cache: dict[tuple[int, int, int], object] = {}
        self._menu: tk.Menu | None = None
        self._settings_win: tk.Toplevel | None = None
        self._settings_vars: dict[str, tk.Variable] = {}
        self._engine_status_label: tk.Label | None = None
        self._engine_status = "مدل آفلاین شنوا — در حال آماده‌سازی…"
        self._settings_icon = None
        self._create_panel()
        self._tick()

    # ------------------------------------------------------------------ helpers
    def S(self, value: float) -> int:
        return int(round(value * self.s))

    def _font(self, px: float, weight: str = "normal") -> tuple:
        return (FONT, -max(8, self.S(px)), weight)

    def _work_area(self) -> tuple[int, int, int, int]:
        return winapi.work_area()

    # ------------------------------------------------------------------ panel window
    def _create_panel(self) -> None:
        win = tk.Toplevel(self.root)
        win.withdraw()
        win.overrideredirect(True)
        win.title(APP_NAME_FA)
        win.configure(bg=KEY)
        try:
            win.attributes("-transparentcolor", KEY)
        except Exception:
            log.exception("transparent colour unavailable")
        try:
            win.attributes("-topmost", True)
        except Exception:
            pass
        self.win = win
        self.c = tk.Canvas(win, bg=KEY, highlightthickness=0, bd=0)
        self.c.pack(fill="both", expand=True)
        self.c.bind("<ButtonPress-1>", self._on_press)
        self.c.bind("<B1-Motion>", self._on_motion)
        self.c.bind("<ButtonRelease-1>", self._on_release)
        self.c.bind("<Button-3>", self._on_context_menu)
        self.c.bind("<Enter>", self._on_enter)
        self.c.bind("<Leave>", self._on_leave)
        self.win.update_idletasks()
        self._hwnd = winapi.top_level_hwnd(self.win)
        if self._hwnd:
            winapi.prepare_overlay(self._hwnd)
        log.info("bar hwnd=%s scale=%.2f dpi=%d", self._hwnd, self.s, self.dpi)

    def _bg_photo(self, w: int, h: int, radius: int):
        from PIL import Image, ImageDraw, ImageTk

        w, h, radius = int(w), int(h), int(radius)
        key = (w, h, radius)
        cached = self._bg_cache.get(key)
        if cached is not None:
            return cached
        ss = 3
        W, H, R = w * ss, h * ss, max(1, radius * ss)
        mask = Image.new("L", (W, H), 0)
        ImageDraw.Draw(mask).rounded_rectangle((0, 0, W - 1, H - 1), radius=R, fill=255)
        # vertical gradient #1B1B20 -> #09090B
        top = (27, 27, 32)
        bot = (9, 9, 11)
        col = Image.new("RGB", (1, H))
        col.putdata([
            (
                int(top[0] + (bot[0] - top[0]) * y / max(1, H - 1)),
                int(top[1] + (bot[1] - top[1]) * y / max(1, H - 1)),
                int(top[2] + (bot[2] - top[2]) * y / max(1, H - 1)),
            )
            for y in range(H)
        ])
        grad = col.resize((W, H), Image.BILINEAR).convert("RGBA")
        img = Image.new("RGBA", (W, H), (0, 0, 0, 0))
        img.paste(grad, (0, 0), mask)
        ImageDraw.Draw(img).rounded_rectangle(
            (ss, ss, W - 1 - ss, H - 1 - ss), radius=max(1, R - ss), outline=(57, 57, 65, 255), width=ss
        )
        out = img.resize((w, h), Image.LANCZOS)
        flat = Image.new("RGB", (w, h), (0, 0, 0))
        flat.paste(out, (0, 0), out)
        photo = ImageTk.PhotoImage(flat)
        self._bg_cache[key] = photo
        return photo

    def _present(self, w: int, h: int, radius: int) -> None:
        self.W, self.H = int(w), int(h)
        left, top, right, bottom = self._work_area()
        margin = self.S(4)
        cx = self._center_x if self._center_x is not None else left + (right - left) // 2
        x = int(cx - self.W / 2)
        x = max(left + margin, min(x, right - self.W - margin))
        bot = self._bottom if self._bottom is not None else bottom - self.S(22)
        bot = max(top + self.H + margin, min(bot, bottom - margin))
        y = int(bot - self.H)
        if y < top + margin:
            y = top + margin
            bot = y + self.H
        self._x, self._y = x, y
        self._eff_bottom = int(bot)
        self.c.configure(width=self.W, height=self.H)
        self.win.geometry(f"{self.W}x{self.H}+{x}+{y}")
        self.win.update_idletasks()
        if not self._hwnd:
            self._hwnd = winapi.top_level_hwnd(self.win)
            if self._hwnd:
                winapi.prepare_overlay(self._hwnd)
        winapi.show_overlay(self._hwnd, x, y, self.W, self.H)

    def _begin_render(self, w: int, h: int, radius: int) -> None:
        self.c.delete("all")
        self._hit = []
        photo = self._bg_photo(w, h, radius)
        self.c.create_image(0, 0, image=photo, anchor="nw", tags="bg")

    def _reg_hit(self, name: str, x1: float, y1: float, x2: float, y2: float) -> None:
        self._hit.append((name, min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2)))

    def _measure_wrapped(self, text: str, font: tuple, width: int) -> int:
        if not text:
            return 0
        item = self.c.create_text(-5000, -5000, text=text, font=font, width=width, anchor="ne", justify="right")
        self.c.update_idletasks()
        bbox = self.c.bbox(item)
        self.c.delete(item)
        return int(bbox[3] - bbox[1]) if bbox else 0

    def _measure_text(self, text: str, font: tuple) -> int:
        item = self.c.create_text(-5000, -5000, text=text, font=font, anchor="w")
        self.c.update_idletasks()
        bbox = self.c.bbox(item)
        self.c.delete(item)
        return int(bbox[2] - bbox[0]) if bbox else 0

    # ------------------------------------------------------------------ glyph drawing
    def _draw_mic_button(self, cx: float, cy: float, circle_r: float, style: str, glyph_scale: float = 1.0) -> None:
        c = self.c
        s = self.s
        r = circle_r
        if style == "mic":
            c.create_oval(cx - r, cy - r, cx + r, cy + r, fill=WHITE_BTN, outline="")
            self._draw_mic_glyph(cx, cy, INK, glyph_scale)
        elif style == "stop":
            c.create_oval(cx - r, cy - r, cx + r, cy + r, fill=RED, outline="")
            half = 5.2 * s * glyph_scale
            c.create_rectangle(cx - half, cy - half, cx + half, cy + half, fill="#FFFFFF", outline="")
        elif style == "spinner":
            c.create_oval(cx - r, cy - r, cx + r, cy + r, fill="#1B1B20", outline="#33333B", width=max(1, self.S(1)))
            self._spinner_center = (cx, cy)
        self._reg_hit("record", cx - r - self.S(5), cy - r - self.S(5), cx + r + self.S(5), cy + r + self.S(5))

    def _draw_mic_glyph(self, cx: float, cy: float, color: str, scale: float = 1.0) -> None:
        c = self.c
        s = self.s * scale
        half = 3.5 * s
        top = cy - 9.2 * s
        bot = cy + 2.4 * s
        c.create_oval(cx - half, top, cx + half, top + 2 * half, fill=color, outline="")
        c.create_oval(cx - half, bot - 2 * half, cx + half, bot, fill=color, outline="")
        c.create_rectangle(cx - half, top + half, cx + half, bot - half, fill=color, outline="")
        arm = 7.8 * s
        c.create_arc(cx - arm, cy - 5.2 * s, cx + arm, cy + 8.6 * s, start=180, extent=180, style="arc",
                     outline=color, width=max(1.4, 1.7 * s))
        c.create_line(cx, cy + 8.3 * s, cx, cy + 11.6 * s, fill=color, width=max(1.4, 1.7 * s), capstyle="round")
        c.create_line(cx - 3.6 * s, cy + 11.6 * s, cx + 3.6 * s, cy + 11.6 * s, fill=color,
                      width=max(1.4, 1.7 * s), capstyle="round")

    def _draw_brand(self, cy: float) -> None:
        c = self.c
        s = self.s
        for x in (14.0, 19.0):
            for y in (cy - 5.5 * s, cy, cy + 5.5 * s):
                r = 1.35 * s
                c.create_oval(x * s - r, y - r, x * s + r, y + r, fill="#4C4C55", outline="")
        dot_x = 35.0 * s
        dr = 2.5 * s
        c.create_oval(dot_x - dr, cy - dr, dot_x + dr, cy + dr, fill=GOLD, outline="")
        c.create_text(42.0 * s, cy, text="دستور", anchor="w", fill="#B4B4BD", font=self._font(12.5, "bold"))

    # ------------------------------------------------------------------ states
    def show_loading(self) -> None:
        self.state = "loading"
        self._collapse_at = None
        self._fake_level = None
        w, h = self.S(BAR_W), self.S(BAR_H)
        self._begin_render(w, h, self.S(RADIUS_PILL))
        cy = h / 2
        self._draw_brand(cy)
        self._draw_mic_button(w - self.S(26), cy, self.S(REC_D / 2), "mic")
        self.c.create_text(
            w - self.S(56), cy, text="آماده‌سازی مدل…", anchor="e", fill=MUTED, font=self._font(12.5)
        )
        self._present(w, h, self.S(RADIUS_PILL))

    def show_idle(self) -> None:
        self.state = "idle"
        self._collapse_at = None
        self._fake_level = None
        self._result_text = ""
        self._result_sub_item = None
        w, h = self.S(BAR_W), self.S(BAR_H)
        self._begin_render(w, h, self.S(RADIUS_PILL))
        cy = h / 2
        self._draw_brand(cy)
        self._draw_mic_button(w - self.S(26), cy, self.S(REC_D / 2), "mic")
        self.c.create_text(
            w - self.S(56), cy, text="آماده برای صحبت", anchor="e", fill="#DADAE0", font=self._font(13)
        )
        self._present(w, h, self.S(RADIUS_PILL))

    def hide_bar(self) -> None:
        """Removes the bar from the screen; the process keeps listening in the tray."""
        self.state = "hidden"
        self._collapse_at = None
        self._fake_level = None
        self._dragging = False
        self._hit = []
        self._result_text = ""
        self._result_sub_item = None
        self._hover = False
        winapi.hide_overlay(self._hwnd)

    def _collapse(self) -> None:
        """Called after a result/error timeout or the close button."""
        if self.settings.bar_on_demand:
            self.hide_bar()
        else:
            self.show_idle()

    def is_visible(self) -> bool:
        try:
            return bool(self._hwnd) and winapi.visible_window(self._hwnd)
        except Exception:
            return False

    def show_recording(self, mode: str = "hold", fake_level: Callable[[float], float] | None = None) -> None:
        self.state = "recording"
        self._record_mode = mode
        self._fake_level = fake_level
        self._rec_started = time.monotonic()
        self._collapse_at = None
        self._wave_vals = deque([0.0] * 22, maxlen=22)
        w, h = self.S(BAR_W), self.S(BAR_H)
        self._begin_render(w, h, self.S(RADIUS_PILL))
        cy = h / 2
        self._draw_mic_button(w - self.S(26), cy, self.S(REC_D / 2), "stop")
        right_edge = w - self.S(56)
        self._timer_item = self.c.create_text(
            right_edge, cy, text="00:00", anchor="e", fill=TEXT, font=self._font(13, "bold")
        )
        dot_x = right_edge - self.S(46)
        dr = self.S(3)
        self._rec_dot_item = self.c.create_oval(dot_x - dr, cy - dr, dot_x + dr, cy + dr, fill=RED, outline="")
        self._wave_bounds = (float(self.S(18)), float(dot_x - self.S(12)))
        self._present(w, h, self.S(RADIUS_PILL))
        self._draw_wave(time.monotonic())

    def show_processing(self) -> None:
        self.state = "processing"
        self._collapse_at = None
        self._fake_level = None
        w, h = self.S(BAR_W), self.S(BAR_H)
        self._begin_render(w, h, self.S(RADIUS_PILL))
        cy = h / 2
        self._draw_brand(cy)
        self._draw_mic_button(w - self.S(26), cy, self.S(REC_D / 2), "spinner")
        self._hit = []
        self.c.create_text(
            w - self.S(56), cy, text="یک لحظه…", anchor="e", fill=TEXT, font=self._font(13)
        )
        self._present(w, h, self.S(RADIUS_PILL))
        self._draw_spinner_at(time.monotonic())

    def _result_display(self, text: str) -> str:
        clean = " ".join(text.split())
        if len(clean) <= RESULT_MAX_CHARS:
            return clean
        cut = clean[:RESULT_MAX_CHARS]
        if " " in cut:
            cut = cut.rsplit(" ", 1)[0]
        return cut.rstrip("،,.;؛ ") + " …"

    def show_result(self, text: str, pasted: bool) -> None:
        self._result_text = text
        self._result_pasted = pasted
        self.state = "result"
        self._fake_level = None
        self._collapse_remaining = 12.0
        self._collapse_at = time.monotonic() + self._collapse_remaining

        w = self.S(RESULT_W)
        pad = self.S(16)
        text_width = w - 2 * pad
        display = self._result_display(text)
        body_font = self._font(14.5)
        body_h = self._measure_wrapped(display, body_font, text_width)
        text_y = self.S(15)
        sub_y = text_y + body_h + self.S(8)
        sub_font = self._font(11)
        sub = "در برنامهٔ فعال نوشته شد" if pasted else "کپی شد؛ هر جا خواستی بچسبان"
        sub_h = self._measure_wrapped(sub, sub_font, text_width)
        row_y = sub_y + sub_h + self.S(12)
        row_h = self.S(32)
        h = row_y + row_h + self.S(14)
        radius = min(self.S(24), h // 2)
        self._begin_render(w, h, radius)
        c = self.c
        c.create_text(
            w - pad, text_y, text=display, anchor="ne", width=text_width, justify="right",
            font=body_font, fill=TEXT,
        )
        self._result_sub_item = c.create_text(
            w - pad, sub_y, text=sub, anchor="ne", width=text_width, justify="right",
            font=sub_font, fill=MUTED,
        )
        # bottom row: record again on the right, copy/close on the left
        row_cy = row_y + row_h / 2
        rec_r = self.S(15)
        rec_cx = w - pad - rec_r
        self._draw_mic_button(rec_cx, row_cy, rec_r, "mic", glyph_scale=0.82)
        label = "ضبط دوباره"
        label_font = self._font(12.5)
        label_right = rec_cx - rec_r - self.S(8)
        c.create_text(label_right, row_cy, text=label, anchor="e", fill="#E2E2E7", font=label_font)
        label_w = self._measure_text(label, label_font)
        self._reg_hit(
            "record", label_right - label_w - self.S(6), row_cy - row_h / 2 - self.S(2),
            rec_cx + rec_r + self.S(5), row_cy + row_h / 2 + self.S(2),
        )

        btn_w = self.S(58)
        btn_h = self.S(28)
        gap = self.S(8)
        x = pad
        for name, caption in (("copy", "کپی"), ("close", "بستن")):
            x2 = x + btn_w
            self._draw_chip(x, row_cy - btn_h / 2, x2, row_cy + btn_h / 2, caption)
            self._reg_hit(name, x - self.S(2), row_cy - btn_h / 2 - self.S(3), x2 + self.S(2), row_cy + btn_h / 2 + self.S(3))
            x = x2 + gap
        self._present(w, h, radius)

    def _draw_chip(self, x1: float, y1: float, x2: float, y2: float, text: str) -> None:
        c = self.c
        h = y2 - y1
        r = h / 2
        c.create_oval(x1, y1, x1 + h, y2, fill=CHIP_BG, outline="")
        c.create_oval(x2 - h, y1, x2, y2, fill=CHIP_BG, outline="")
        c.create_rectangle(x1 + r, y1, x2 - r, y2, fill=CHIP_BG, outline="")
        # subtle top highlight line
        c.create_line(x1 + r, y1 + 1, x2 - r, y1 + 1, fill=CHIP_BORDER)
        c.create_text((x1 + x2) / 2, (y1 + y2) / 2, text=text, fill="#D8D8DE", font=self._font(11.5))

    def show_error(self, title: str, message: str = "") -> None:
        self.state = "error"
        self._fake_level = None
        self._collapse_remaining = 5.0
        self._collapse_at = time.monotonic() + self._collapse_remaining
        w = self.S(ERROR_W)
        pad = self.S(16)
        btn_area = self.S(64)
        text_right = w - btn_area
        text_width = text_right - pad
        title_font = self._font(13.5, "bold")
        sub_font = self._font(11.5)
        title_y = self.S(11)
        title_h = self._measure_wrapped(title, title_font, text_width)
        sub_y = title_y + title_h + self.S(3)
        sub_h = self._measure_wrapped(message, sub_font, text_width) if message else 0
        h = max(self.S(BAR_H), title_y + title_h + (self.S(3) + sub_h if message else 0) + self.S(12))
        radius = min(self.S(22), h // 2)
        self._begin_render(w, h, radius)
        c = self.c
        c.create_text(
            text_right, title_y, text=title, anchor="ne", width=text_width, justify="right",
            font=title_font, fill=TEXT,
        )
        if message:
            c.create_text(
                text_right, sub_y, text=message, anchor="ne", width=text_width, justify="right",
                font=sub_font, fill=MUTED,
            )
        cy = h / 2
        self._draw_mic_button(w - self.S(8) - self.S(18), cy, self.S(REC_D / 2), "mic")
        self._present(w, h, radius)

    # ------------------------------------------------------------------ engine callbacks
    def on_engine_ready(self, load_seconds: float) -> None:
        self.set_engine_status(f"مدل آفلاین شنوا — آماده ({fa_digits(f'{load_seconds:.1f}')} ثانیه)")
        if self.state == "loading":
            if self.settings.bar_on_demand:
                self.hide_bar()
            else:
                self.show_idle()

    def on_engine_error(self, message: str) -> None:
        self.set_engine_status(f"مدل بارگذاری نشد: {message}")
        if self.state == "loading":
            self.show_error("مدل بارگذاری نشد", message)

    def set_engine_status(self, text: str) -> None:
        self._engine_status = text
        try:
            if self._engine_status_label is not None and self._engine_status_label.winfo_exists():
                self._engine_status_label.configure(text=text)
        except Exception:
            pass

    # ------------------------------------------------------------------ animation
    def _draw_wave(self, now: float) -> None:
        c = self.c
        c.delete("wave")
        if self.state != "recording":
            return
        if self._fake_level is not None:
            level = max(0.0, min(1.0, self._fake_level(now)))
        else:
            try:
                level = max(0.0, min(1.0, float(self.level_provider())))
            except Exception:
                level = 0.0
        self._wave_vals.append(level)
        x1, x2 = self._wave_bounds
        cy = self.H / 2
        n = len(self._wave_vals)
        gap = (x2 - x1) / n
        bar_w = max(2, self.S(3))
        for i, v in enumerate(self._wave_vals):
            x = x1 + gap * (i + 0.5)
            shimmer = 0.045 + 0.03 * math.sin(now * 5.0 + i * 0.6)
            amp = max(0.02, v ** 0.72 + shimmer)
            half = max(self.S(1.2), amp * self.S(11))
            t = 0.25 + 0.75 * (i / max(1, n - 1))
            g = int(94 + (242 - 94) * min(1.0, t * (0.55 + 0.6 * v)))
            color = f"#{g:02x}{g:02x}{min(255, g + 4):02x}"
            c.create_line(x, cy - half, x, cy + half, fill=color, width=bar_w, capstyle="round", tags="wave")

    def _draw_spinner_at(self, now: float) -> None:
        if self.state != "processing":
            return
        c = self.c
        c.delete("spin")
        cx, cy = self._spinner_center
        r = self.S(8)
        start = (-now * 300.0) % 360.0
        c.create_arc(cx - r, cy - r, cx + r, cy + r, start=start, extent=110, style="arc",
                     outline="#F2F2F4", width=max(2, self.S(2.2)), tags="spin")
        r2 = self.S(11)
        c.create_arc(cx - r2, cy - r2, cx + r2, cy + r2, start=start + 180, extent=45, style="arc",
                     outline="#4A4A55", width=max(1, self.S(1.4)), tags="spin")

    def _tick(self) -> None:
        now = time.monotonic()
        try:
            st = self.state
            if st == "recording":
                if self._timer_item is not None:
                    elapsed = max(0.0, now - self._rec_started)
                    sec = int(elapsed)
                    self.c.itemconfigure(self._timer_item, text=f"{sec // 60:02d}:{sec % 60:02d}")
                if self._rec_dot_item is not None:
                    pulse = 0.55 + 0.45 * math.sin(now * 6.0)
                    r = max(0, int(255 * (0.55 + 0.45 * pulse)))
                    g = max(0, int(69 * (0.45 + 0.35 * pulse)))
                    b = max(0, int(58 * (0.45 + 0.35 * pulse)))
                    self.c.itemconfigure(self._rec_dot_item, fill=f"#{r:02x}{g:02x}{b:02x}")
                self._draw_wave(now)
            elif st == "processing":
                self._draw_spinner_at(now)
            if self._collapse_at is not None and now >= self._collapse_at and st in ("result", "error"):
                self._collapse()
        except Exception:
            log.exception("tick failed")
        self.root.after(33, self._tick)

    # ------------------------------------------------------------------ mouse handling
    def _hit_at(self, x: float, y: float) -> str | None:
        for name, x1, y1, x2, y2 in self._hit:
            if x1 <= x <= x2 and y1 <= y <= y2:
                return name
        return None

    def _on_press(self, event) -> None:
        hit = self._hit_at(event.x, event.y)
        if hit == "record":
            self.hooks.record_clicked()
            return
        if hit == "copy" and self._result_text:
            if winapi.set_clipboard(self._result_text):
                try:
                    if self._result_sub_item is not None:
                        self.c.itemconfigure(self._result_sub_item, text="دوباره کپی شد", fill="#E6E6EB")
                except Exception:
                    pass
                self._collapse_at = time.monotonic() + max(5.0, self._collapse_remaining)
            return
        if hit == "close":
            self._collapse()
            return
        # anything else starts a drag
        self._dragging = True
        self._drag_moved = False
        self._drag_dx = int(event.x_root) - self._x
        self._drag_dy = int(event.y_root) - self._y
        try:
            self.c.configure(cursor="fleur")
        except Exception:
            pass

    def _on_motion(self, event) -> None:
        if not self._dragging:
            return
        left, top, right, bottom = self._work_area()
        nx = int(event.x_root) - self._drag_dx
        ny = int(event.y_root) - self._drag_dy
        nx = max(left + self.S(4), min(nx, right - self.W - self.S(4)))
        ny = max(top + self.S(4), min(ny, bottom - self.H - self.S(4)))
        if abs(nx - self._x) > 1 or abs(ny - self._y) > 1:
            self._drag_moved = True
            self._x, self._y = nx, ny
            winapi.move_overlay(self._hwnd, nx, ny)

    def _on_release(self, _event) -> None:
        if not self._dragging:
            return
        self._dragging = False
        try:
            self.c.configure(cursor="")
        except Exception:
            pass
        if self._drag_moved:
            self.win.geometry(f"{self.W}x{self.H}+{self._x}+{self._y}")
            self._center_x = int(self._x + self.W // 2)
            self._eff_bottom = int(self._y + self.H)
            self._bottom = self._eff_bottom
            try:
                self.hooks.save_position(self._center_x, self._eff_bottom)
            except Exception:
                log.exception("saving bar position failed")
            log.info("bar moved to x=%s bottom=%s", self._center_x, self._eff_bottom)

    def _on_context_menu(self, event) -> None:
        try:
            if self._menu is None:
                menu = tk.Menu(
                    self.root, tearoff=0, bg="#16161A", fg="#ECECEF", activebackground="#2C2C34",
                    activeforeground="#FFFFFF", bd=0, font=self._font(11.5),
                )
                menu.add_command(label="راهنما و تنظیمات…", command=self.hooks.open_settings)
                menu.add_separator()
                menu.add_command(label="خروج", command=self.hooks.quit_app)
                self._menu = menu
            self._menu.tk_popup(int(event.x_root), int(event.y_root))
        except Exception:
            log.exception("context menu failed")
        finally:
            if self._menu is not None:
                try:
                    self._menu.grab_release()
                except Exception:
                    pass

    def _on_enter(self, _event=None) -> None:
        self._hover = True
        if self.settings.bar_on_demand:
            return
        if self.state in ("result", "error") and self._collapse_at is not None:
            self._collapse_remaining = max(2.0, self._collapse_at - time.monotonic())
            self._collapse_at = None

    def _on_leave(self, _event=None) -> None:
        self._hover = False
        if self.settings.bar_on_demand:
            return
        if self.state in ("result", "error") and self._collapse_at is None:
            self._collapse_at = time.monotonic() + max(2.5, self._collapse_remaining)

    # ------------------------------------------------------------------ settings window (dark)
    def _center_settings(self) -> None:
        win = self._settings_win
        if win is None:
            return
        win.update_idletasks()
        w = win.winfo_reqwidth()
        h = win.winfo_reqheight()
        left, top, right, bottom = self._work_area()
        x = left + max(0, (right - left - w) // 2)
        y = top + max(0, (bottom - top - h) // 2)
        win.geometry(f"+{x}+{y}")

    def show_settings(self) -> None:
        if self._settings_win is None or not self._settings_win.winfo_exists():
            self._build_settings()
        win = self._settings_win
        assert win is not None
        self._refresh_settings_vars()
        win.deiconify()
        win.lift()
        win.attributes("-topmost", True)
        win.after(80, lambda: win.attributes("-topmost", False))
        win.focus_force()
        self._center_settings()

    def _build_settings(self) -> None:
        win = tk.Toplevel(self.root)
        win.withdraw()
        win.title(f"{APP_NAME_FA} — تنظیمات")
        win.configure(bg=SBG)
        win.resizable(False, False)
        try:
            from PIL import ImageTk

            self._settings_icon = ImageTk.PhotoImage(load_tray_image(64))
            win.iconphoto(True, self._settings_icon)
        except Exception:
            pass
        win.protocol("WM_DELETE_WINDOW", self._hide_settings)
        self._settings_win = win
        pad = self.S(24)
        outer = tk.Frame(win, bg=SBG, padx=pad, pady=self.S(20))
        outer.pack(fill="both", expand=True)

        tk.Label(outer, text=APP_NAME_FA, bg=SBG, fg=TEXT, font=self._font(20, "bold"), anchor="e").pack(
            fill="x", anchor="e"
        )
        tk.Label(outer, text="تبدیل گفتار فارسی به متن • آفلاین", bg=SBG, fg=MUTED, font=self._font(11),
                 anchor="e").pack(fill="x", pady=(self.S(2), self.S(14)))

        card = tk.Frame(outer, bg=SCARD, highlightbackground=SBORDER, highlightthickness=1,
                        padx=self.S(18), pady=self.S(14))
        card.pack(fill="x")
        tk.Label(card, text="کلید صحبت (نگه دار، حرف بزن، رها کن)", bg=SCARD, fg="#D8D8DE",
                 font=self._font(12.5, "bold"), anchor="e").pack(fill="x", anchor="e", pady=(0, self.S(4)))

        hotkey_var = tk.StringVar(value=self.settings.hotkey)
        self._settings_vars["hotkey"] = hotkey_var

        def on_hotkey() -> None:
            value = hotkey_var.get()
            self.settings.hotkey = value
            self.hooks.set_hotkey(value)

        grid = tk.Frame(card, bg=SCARD)
        grid.pack(fill="x", anchor="e")
        for index, (key, (label, _names)) in enumerate(HOTKEYS.items()):
            rb = tk.Radiobutton(
                grid, text=label, value=key, variable=hotkey_var, command=on_hotkey,
                bg=SCARD, fg=TEXT, selectcolor="#2E2E36", activebackground=SCARD, activeforeground=TEXT,
                font=self._font(12), anchor="e", highlightthickness=0, bd=0, padx=self.S(4), pady=self.S(3),
                cursor="hand2",
            )
            rb.grid(row=index // 2, column=1 - (index % 2), sticky="e", padx=self.S(10))

        tk.Frame(card, bg=SBORDER, height=1).pack(fill="x", pady=self.S(10))

        paste_var = tk.BooleanVar(value=self.settings.auto_paste)
        self._settings_vars["auto_paste"] = paste_var

        def on_paste() -> None:
            value = bool(paste_var.get())
            self.settings.auto_paste = value
            self.hooks.set_auto_paste(value)

        tk.Checkbutton(
            card, text="متن پس از تشخیص، خودکار در برنامهٔ فعال نوشته شود", variable=paste_var,
            command=on_paste, bg=SCARD, fg=TEXT, selectcolor="#2E2E36", activebackground=SCARD,
            activeforeground=TEXT, font=self._font(11.5), anchor="e", highlightthickness=0, bd=0,
            pady=self.S(3), cursor="hand2",
        ).pack(fill="x", anchor="e")

        start_var = tk.BooleanVar(value=self.settings.auto_start)
        self._settings_vars["auto_start"] = start_var

        def on_start() -> None:
            value = bool(start_var.get())
            self.settings.auto_start = value
            self.hooks.set_auto_start(value)

        tk.Checkbutton(
            card, text="اجرا هنگام روشن شدن ویندوز", variable=start_var, command=on_start,
            bg=SCARD, fg=TEXT, selectcolor="#2E2E36", activebackground=SCARD, activeforeground=TEXT,
            font=self._font(11.5), anchor="e", highlightthickness=0, bd=0, pady=self.S(3), cursor="hand2",
        ).pack(fill="x", anchor="e")

        ondemand_var = tk.BooleanVar(value=self.settings.bar_on_demand)
        self._settings_vars["bar_on_demand"] = ondemand_var

        def on_ondemand() -> None:
            value = bool(ondemand_var.get())
            self.settings.bar_on_demand = value
            self.hooks.set_bar_on_demand(value)

        tk.Checkbutton(
            card, text="نوار فقط هنگام استفاده نمایش داده شود (در حالت آماده پنهان بماند)",
            variable=ondemand_var, command=on_ondemand, bg=SCARD, fg=TEXT, selectcolor="#2E2E36",
            activebackground=SCARD, activeforeground=TEXT, font=self._font(11.5), anchor="e",
            highlightthickness=0, bd=0, pady=self.S(3), cursor="hand2",
        ).pack(fill="x", anchor="e")

        tk.Label(card, text="مدل", bg=SCARD, fg=DIM, font=self._font(10), anchor="e").pack(
            fill="x", anchor="e", pady=(self.S(10), 0)
        )
        self._engine_status_label = tk.Label(
            card, text=self._engine_status, bg=SCARD, fg="#C8C8CF", font=self._font(10.5), anchor="e",
            wraplength=self.S(520), justify="right",
        )
        self._engine_status_label.pack(fill="x", anchor="e")

        tk.Label(
            outer,
            text=(
                "Alt را نگه دار و حرف بزن؛ با رها کردن، نوار پنهان می‌شود و متن کپی (و در صورت فعال بودن، درج) می‌شود.\n"
                "ضبط دستی (راه رفتن): F10 را بزن تا شروع شود؛ با F10 یا دکمهٔ قرمز متوقفش کن. نوار در حالت بی‌کاری پنهان است.\n"
                "نوار را با کشیدن هر جا خواستی جابه‌جا کن؛ جایش ذخیره می‌شود. Esc ضبط را لغو می‌کند."
            ),
            bg=SBG, fg=MUTED, font=self._font(10.5), anchor="e", justify="right",
        ).pack(fill="x", anchor="e", pady=(self.S(14), self.S(12)))

        tk.Button(
            outer, text="بستن", command=self._hide_settings, bg="#F2F2F5", fg=INK,
            activebackground="#DADAE0", activeforeground=INK, relief="flat", bd=0,
            font=self._font(12, "bold"), padx=self.S(26), pady=self.S(7), cursor="hand2",
        ).pack(anchor="w")

    def _refresh_settings_vars(self) -> None:
        if not self._settings_vars:
            return
        self._settings_vars["hotkey"].set(self.settings.hotkey)
        self._settings_vars["auto_paste"].set(self.settings.auto_paste)
        self._settings_vars["auto_start"].set(self.settings.auto_start)
        if "bar_on_demand" in self._settings_vars:
            self._settings_vars["bar_on_demand"].set(self.settings.bar_on_demand)
        if self._engine_status_label is not None and self._engine_status_label.winfo_exists():
            self._engine_status_label.configure(text=self._engine_status)

    def _hide_settings(self) -> None:
        if self._settings_win is not None and self._settings_win.winfo_exists():
            self._settings_win.withdraw()
