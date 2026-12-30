"""Tkinter UI for Dastur Desktop: a non-activating navy/gold dictation overlay."""

from __future__ import annotations

import logging
import math
import sys
import time
import tkinter as tk
import tkinter.font as tkfont
from collections import deque
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from . import APP_NAME_FA
from . import winapi
from .config import HOTKEYS, Settings

log = logging.getLogger("dastur.ui")

# Brand palette (same as the Android app)
NAVY = "#062B58"
NAVY_TOP = "#0B3A6F"
NAVY_BOTTOM = "#041F3E"
CARD = "#0B3565"
CARD_BORDER = "#1F4E88"
GOLD = "#DCA033"
GOLD_LIGHT = "#F3D9A4"
GOLD_DARK = "#B98326"
WHITE = "#FFFFFF"
MUTED = "#A8BFDF"
PILL = "#123C6D"
FONT = "Segoe UI"

# Popup geometry in logical pixels at 96 DPI
POPUP_W = 640
POPUP_BASE_H = 184
PAD = 22
MIC_R = 34
MIC_CY = 104
TOP = 68
HEADER_TITLE_Y = 16
HEADER_TAG_Y = 38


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
    # Fallback: simple navy/gold dot (never fails)
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    from PIL import ImageDraw

    d = ImageDraw.Draw(img)
    d.ellipse((2, 2, size - 2, size - 2), fill=NAVY)
    d.ellipse((size * 0.30, size * 0.30, size * 0.70, size * 0.70), fill=GOLD)
    return img


def fa_digits(text: str) -> str:
    return text.translate(str.maketrans("0123456789.", "۰۱۲۳۴۵۶۷۸۹٫"))


def _hex_to_rgb(color: str) -> tuple[int, int, int]:
    color = color.lstrip("#")
    return int(color[0:2], 16), int(color[2:4], 16), int(color[4:6], 16)


def blend(c1: str, c2: str, t: float) -> str:
    t = max(0.0, min(1.0, t))
    r1, g1, b1 = _hex_to_rgb(c1)
    r2, g2, b2 = _hex_to_rgb(c2)
    return "#%02x%02x%02x" % (
        int(round(r1 + (r2 - r1) * t)),
        int(round(g1 + (g2 - g1) * t)),
        int(round(b1 + (b2 - b1) * t)),
    )


@dataclass
class UIHooks:
    set_hotkey: Callable[[str], None]
    set_auto_paste: Callable[[bool], None]
    set_auto_start: Callable[[bool], None]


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
        self.W = self._px(POPUP_W)
        self.base_h = self._px(POPUP_BASE_H)
        self._state = "idle"
        self._hide_at: float | None = None
        self._hover = False
        self._fake_level: Callable[[float], float] | None = None
        self._wave_vals: deque[float] = deque([0.0] * 26, maxlen=26)
        self._result_text = ""
        self._result_pasted = False
        self._sub_text = ""
        self._title_text = ""
        self._error_title = ""
        self._error_text = ""
        self._settings_win: tk.Toplevel | None = None
        self._settings_vars: dict[str, tk.Variable] = {}
        self._engine_status_label: tk.Label | None = None
        self._tray_notify: Callable[[], None] | None = None
        self._hwnd = 0
        self._create_popup()
        self._tick()

    # ------------------------------------------------------------------ scale helpers
    def _px(self, value: float) -> int:
        return int(round(value * self.s))

    def _font(self, px: float, weight: str = "normal") -> tuple:
        return (FONT, -max(8, self._px(px)), weight)

    # ------------------------------------------------------------------ popup window
    def _create_popup(self) -> None:
        win = tk.Toplevel(self.root)
        win.withdraw()
        win.overrideredirect(True)
        win.configure(bg=NAVY)
        try:
            win.attributes("-topmost", True)
        except Exception:
            pass
        self.win = win
        self.c = tk.Canvas(win, width=self.W, height=self.base_h, bg=NAVY, highlightthickness=0, bd=0)
        self.c.pack(fill="both", expand=True)
        self.c.bind("<Button-1>", self._on_popup_click)
        self.c.bind("<Enter>", self._on_enter)
        self.c.bind("<Leave>", self._on_leave)
        self.win.update_idletasks()
        self._hwnd = winapi.top_level_hwnd(self.win)
        if self._hwnd:
            winapi.prepare_overlay(self._hwnd)
        log.info("popup hwnd=%s scale=%.2f dpi=%d", self._hwnd, self.s, self.dpi)

    def _work_bottom(self) -> tuple[int, int, int, int]:
        return winapi.work_area()

    def _present(self, height: int) -> None:
        left, top, right, bottom = self._work_bottom()
        margin = self._px(26)
        x = left + max(0, (right - left - self.W) // 2)
        y = bottom - margin - height
        self.H = height
        self.c.configure(width=self.W, height=height)
        self.win.geometry(f"{self.W}x{height}+{x}+{y}")
        self.win.update_idletasks()
        if not self._hwnd:
            self._hwnd = winapi.top_level_hwnd(self.win)
            if self._hwnd:
                winapi.prepare_overlay(self._hwnd)
        # The window is kept withdrawn from Tk's point of view and mapped by Win32 with
        # SW_SHOWNOACTIVATE, so the foreground app keeps keyboard focus.
        winapi.show_overlay(self._hwnd, x, y, self.W, height)

    def popup_hide(self) -> None:
        self._state = "idle"
        self._hide_at = None
        self._fake_level = None
        winapi.hide_overlay(self._hwnd)

    @property
    def state(self) -> str:
        return self._state

    def set_tray_notifier(self, callback: Callable[[], None]) -> None:
        self._tray_notify = callback

    # ------------------------------------------------------------------ public states
    def show_welcome(self, loading: bool, error: str | None = None) -> None:
        if error:
            self.show_error("مشکلی پیش آمد", error)
            return
        self._enter("welcome_loading" if loading else "welcome")
        self._hide_at = None if loading else time.monotonic() + 5.0

    def on_engine_ready(self, load_seconds: float) -> None:
        self.set_engine_status(f"مدل آفلاین شنوا — آماده ({fa_digits(f'{load_seconds:.1f}')} ثانیه)")
        if self._state == "welcome_loading":
            self._enter("welcome")
            self._hide_at = time.monotonic() + 4.0

    def on_engine_error(self, message: str) -> None:
        self.set_engine_status(f"مدل بارگذاری نشد: {message}")
        if self._state == "welcome_loading":
            self.show_error("مدل بارگذاری نشد", message)

    def show_recording(self, fake_level: Callable[[float], float] | None = None) -> None:
        self._enter("recording")
        self._fake_level = fake_level
        self._hide_at = None
        self._wave_vals = deque([0.0] * 26, maxlen=26)

    def show_processing(self) -> None:
        self._enter("processing")
        self._hide_at = None

    def show_result(self, text: str, pasted: bool) -> None:
        self._result_text = text
        self._result_pasted = pasted
        self._state = "result"
        self._hide_at = time.monotonic() + 9.0
        self._render_result_or_error()

    def show_error(self, title: str, message: str = "") -> None:
        self._error_title = title
        self._error_text = message
        self._state = "error"
        self._hide_at = time.monotonic() + 4.5
        self._render_result_or_error()

    def show_simple(self, state: str, hide_after: float | None = None) -> None:
        """Preview helper for --preview."""
        self._enter(state)
        self._hide_at = None if hide_after is None else time.monotonic() + hide_after

    def set_engine_status(self, text: str) -> None:
        self._engine_status = text
        try:
            if self._engine_status_label is not None and self._engine_status_label.winfo_exists():
                self._engine_status_label.configure(text=text)
        except Exception:
            pass

    _engine_status = "مدل آفلاین شنوا — در حال آماده‌سازی…"

    # ------------------------------------------------------------------ state entry
    def _enter(self, state: str) -> None:
        self._state = state
        self._render()
        self._present(self.base_h)

    def _text_layout(self) -> tuple[int, int, int, int]:
        """Returns (text_right, text_left, text_width, mic_cx) in pixels."""
        pad = self._px(PAD)
        mic_cx = self.W - pad - self._px(58)
        mic_r = self._px(MIC_R)
        text_right = mic_cx - mic_r - self._px(20)
        text_left = pad
        return text_right, text_left, max(60, text_right - text_left), mic_cx

    def _measure_wrapped(self, text: str, font: tuple, width: int) -> int:
        item = self.c.create_text(-4000, -4000, text=text, font=font, width=width, anchor="ne", justify="right")
        self.c.update_idletasks()
        bbox = self.c.bbox(item)
        self.c.delete(item)
        if not bbox:
            return 0
        return int(bbox[3] - bbox[1])

    def _render_result_or_error(self) -> None:
        text_right, text_left, width, _ = self._text_layout()
        if self._state == "result":
            font = self._font(16, "bold")
            main_h = self._measure_wrapped(self._result_text, font, width)
            sub = "در برنامهٔ فعال نوشته شد" if self._result_pasted else "کپی شد؛ هر جا خواستی بچسبان"
            sub_font = self._font(10.5)
            sub_h = self._measure_wrapped(sub, sub_font, width)
            main_y = self._px(TOP - 2)
            sub_y = main_y + main_h + self._px(8)
            needed = sub_y + sub_h + self._px(22)
        else:
            font = self._font(16.5, "bold")
            sub_font = self._font(10.5)
            main_h = self._measure_wrapped(self._error_title, font, width)
            sub_h = self._measure_wrapped(self._error_text, sub_font, width) if self._error_text else 0
            main_y = self._px(TOP)
            sub_y = main_y + main_h + self._px(7)
            needed = sub_y + sub_h + self._px(22)
        height = max(self.base_h, needed)
        self._render()
        self._present(height)

    # ------------------------------------------------------------------ drawing
    def _draw_background(self, height: int) -> None:
        c = self.c
        bands = 48
        step = max(1, height // bands)
        y = 0
        for i in range(bands):
            color = blend(NAVY_TOP, NAVY_BOTTOM, i / max(1, bands - 1))
            y2 = height if i == bands - 1 else min(height, y + step)
            c.create_rectangle(0, y, self.W, y2 + 1, fill=color, outline="", tags="bg")
            y = y2
        # faint decorative circles on the right, behind the mic
        _, _, _, mic_cx = self._text_layout()
        cy = self._px(MIC_CY)
        for radius, tone in ((104, "#0D3566"), (84, "#0E396C")):
            r = self._px(radius)
            c.create_oval(
                mic_cx - r, cy - r, mic_cx + r, cy + r, outline=tone, width=max(1, self._px(1)), tags="bg"
            )
        # thin gold accent line on the very top edge
        c.create_rectangle(0, 0, self.W, max(1, self._px(2)), fill=GOLD, outline="", tags="bg")

    def _draw_header(self) -> None:
        c = self.c
        pad = self._px(PAD)
        right = self.W - pad
        c.create_text(
            right, self._px(HEADER_TITLE_Y), text=APP_NAME_FA, anchor="ne",
            font=self._font(15, "bold"), fill=GOLD_LIGHT,
        )
        c.create_text(
            right, self._px(HEADER_TAG_Y), text="تبدیل گفتار فارسی به متن • کاملاً آفلاین", anchor="ne",
            font=self._font(9.5), fill=MUTED,
        )
        # «آفلاین» pill on the top-left
        x1, y1 = pad, self._px(15)
        w, h = self._px(68), self._px(25)
        x2, y2 = x1 + w, y1 + h
        r = h // 2
        c.create_oval(x1, y1, x1 + h, y2, fill=PILL, outline="")
        c.create_oval(x2 - h, y1, x2, y2, fill=PILL, outline="")
        c.create_rectangle(x1 + r, y1, x2 - r, y2, fill=PILL, outline="")
        c.create_oval(x1 + self._px(9), y1 + h / 2 - self._px(3), x1 + self._px(15), y1 + h / 2 + self._px(3),
                      fill=GOLD, outline="")
        c.create_text((x1 + x2) / 2 + self._px(3), (y1 + y2) / 2, text="آفلاین", font=self._font(9.5),
                      fill=GOLD_LIGHT, anchor="center")

    def _draw_mic(self, icon: str) -> None:
        c = self.c
        _, _, _, cx = self._text_layout()
        cy = self._px(MIC_CY)
        r = self._px(MIC_R)
        # soft halo
        for dr, col in ((8, "#1D3C62"), (4, "#59492B"), (0, GOLD_DARK)):
            rr = r + self._px(dr)
            c.create_oval(cx - rr, cy - rr, cx + rr, cy + rr, fill="", outline=col, width=max(1, self._px(1)),
                          tags="halo")
        circle = c.create_oval(cx - r, cy - r, cx + r, cy + r, fill=GOLD, outline=GOLD_LIGHT,
                               width=max(1, self._px(1)), tags="micbase")
        self._mic_circle = circle
        self._icon_cx, self._icon_cy = cx, cy
        w = max(2, self._px(2.6))
        if icon == "mic":
            ink = WHITE
            cw = self._px(5.6)
            top = cy - self._px(19)
            bottom = cy + self._px(2)
            mid = cy - self._px(8.5)
            c.create_oval(cx - cw, top, cx + cw, top + 2 * cw, fill=ink, outline="", tags="icon")
            c.create_oval(cx - cw, bottom - 2 * cw, cx + cw, bottom, fill=ink, outline="", tags="icon")
            c.create_rectangle(cx - cw, top + cw, cx + cw, bottom - cw, fill=ink, outline="", tags="icon")
            arms = self._px(12.5)
            c.create_arc(cx - arms, cy - self._px(9), cx + arms, cy + self._px(15), start=180, extent=180,
                         style="arc", outline=ink, width=w, tags="icon")
            c.create_line(cx, cy + self._px(14.5), cx, cy + self._px(20), fill=ink, width=w, capstyle="round",
                          tags="icon")
            c.create_line(cx - self._px(6.5), cy + self._px(20), cx + self._px(6.5), cy + self._px(20), fill=ink,
                          width=w, capstyle="round", tags="icon")
        elif icon == "check":
            ink = WHITE
            c.create_line(
                cx - self._px(13), cy + self._px(1), cx - self._px(4), cy + self._px(10),
                cx + self._px(14), cy - self._px(11),
                fill=ink, width=max(3, self._px(4.6)), capstyle="round", joinstyle="round", tags="icon",
            )
        elif icon == "alert":
            c.create_text(cx, cy - self._px(1), text="!", fill=WHITE, font=self._font(34, "bold"),
                          anchor="center", tags="icon")

    def _show_texts(self, status: str, sub: str, font_px: float = 17.0) -> None:
        text_right, _, width, _ = self._text_layout()
        c = self.c
        self._status_item = c.create_text(
            text_right, self._px(TOP + 2), text=status, anchor="ne", width=width,
            font=self._font(font_px, "bold"), fill=WHITE, justify="right",
        )
        self._sub_item = c.create_text(
            text_right, self._px(TOP + 31), text=sub, anchor="ne", width=width,
            font=self._font(10.5), fill=MUTED, justify="right",
        )

    def _render(self) -> None:
        c = self.c
        c.delete("all")
        height = getattr(self, "H", self.base_h)
        self._draw_background(height)
        self._draw_header()
        state = self._state
        if state == "idle":
            return
        if state in ("recording", "processing", "welcome", "welcome_loading"):
            icon = "mic"
        elif state == "result":
            icon = "check"
        else:
            icon = "alert"
        self._draw_mic(icon)
        if state == "recording":
            self._show_texts("حرف بزن…", "برای پایان، کلید را رها کن")
            self._wave_items = []
        elif state == "processing":
            self._show_texts("یک لحظه…", "متن را می‌نویسم…")
        elif state == "welcome":
            self._show_texts("آماده است", "کلید را نگه دار، حرف بزن، رها کن")
        elif state == "welcome_loading":
            self._show_texts("در حال آماده‌سازی مدل…", "چند لحظه صبر کن")
        elif state == "result":
            text_right, _, width, _ = self._text_layout()
            main_y = self._px(TOP - 2)
            font = self._font(16, "bold")
            c.create_text(
                text_right, main_y, text=self._result_text, anchor="ne", width=width, font=font, fill=WHITE,
                justify="right",
            )
            sub = "در برنامهٔ فعال نوشته شد" if self._result_pasted else "کپی شد؛ هر جا خواستی بچسبان"
            main_h = self._measure_wrapped(self._result_text, font, width)
            self._result_sub_item = c.create_text(
                text_right, main_y + main_h + self._px(8), text=sub, anchor="ne", width=width,
                font=self._font(10.5), fill=GOLD_LIGHT, justify="right",
            )
        elif state == "error":
            text_right, _, width, _ = self._text_layout()
            main_y = self._px(TOP)
            font = self._font(16.5, "bold")
            c.create_text(
                text_right, main_y, text=self._error_title, anchor="ne", width=width, font=font, fill=WHITE,
                justify="right",
            )
            if self._error_text:
                main_h = self._measure_wrapped(self._error_title, font, width)
                c.create_text(
                    text_right, main_y + main_h + self._px(7), text=self._error_text, anchor="ne", width=width,
                    font=self._font(10.5), fill=MUTED, justify="right",
                )

    # ------------------------------------------------------------------ animation
    def _animate(self, now: float) -> None:
        c = self.c
        if self._state == "recording":
            self._draw_rings(now)
            self._draw_wave(now)
        elif self._state == "processing":
            c.delete("spin")
            cx, cy = self._icon_cx, self._icon_cy
            r = self._px(MIC_R) + self._px(7)
            start = (now * 300.0) % 360.0
            c.create_oval(cx - r, cy - r, cx + r, cy + r, outline="#1E476F", width=max(2, self._px(2.6)),
                          tags="spin")
            c.create_arc(cx - r, cy - r, cx + r, cy + r, start=start, extent=95, style="arc",
                         outline=GOLD_LIGHT, width=max(2, self._px(2.8)), tags="spin")
        else:
            c.delete("ring")
            c.delete("wave")
            c.delete("spin")

    def _draw_rings(self, now: float) -> None:
        c = self.c
        c.delete("ring")
        cx, cy = self._icon_cx, self._icon_cy
        base_r = self._px(MIC_R)
        for k in range(3):
            t = ((now * 1.1) + k / 3.0) % 1.0
            radius = base_r + self._px(4 + 24 * t)
            color = blend(GOLD, NAVY_BOTTOM, min(1.0, 0.25 + t * 0.85))
            w = max(1, int(round(self._px(2.2) * (1.0 - 0.55 * t))))
            c.create_oval(cx - radius, cy - radius, cx + radius, cy + radius, outline=color, width=w, tags="ring")

    def _draw_wave(self, now: float) -> None:
        c = self.c
        c.delete("wave")
        if self._fake_level is not None:
            level = max(0.0, min(1.0, self._fake_level(now)))
        else:
            try:
                level = max(0.0, min(1.0, float(self.level_provider())))
            except Exception:
                level = 0.0
        self._wave_vals.append(level)
        text_right, text_left, width, _ = self._text_layout()
        cy = self._px(143)
        n = len(self._wave_vals)
        gap = width / n
        bar_w = max(2, int(gap * 0.45))
        for i, v in enumerate(self._wave_vals):
            x = text_right - gap * (i + 0.5)
            # a little shimmer when the mic is quiet makes the popup feel alive
            shimmer = 0.05 + 0.04 * math.sin(now * 5.0 + i * 0.7)
            h = max(2.0, (v ** 0.72 + shimmer) * self._px(17))
            color = blend(GOLD_DARK, GOLD_LIGHT, min(1.0, v * 1.4))
            c.create_line(x, cy - h, x, cy + h, fill=color, width=bar_w, capstyle="round", tags="wave")

    def _tick(self) -> None:
        now = time.monotonic()
        try:
            self._animate(now)
            if self._hide_at is not None and now >= self._hide_at and self._state not in ("recording", "processing"):
                self.popup_hide()
        except Exception:
            log.exception("tick failed")
        self.root.after(33, self._tick)

    # ------------------------------------------------------------------ interactions
    def _on_popup_click(self, _event=None) -> None:
        if self._state == "result" and self._result_text:
            if winapi.set_clipboard(self._result_text):
                try:
                    self.c.itemconfigure(self._result_sub_item, text="دوباره کپی شد")
                except Exception:
                    pass
                self._hide_at = time.monotonic() + 5.0
        elif self._state in ("error", "welcome", "welcome_loading"):
            self.popup_hide()

    def _on_enter(self, _event=None) -> None:
        self._hover = True
        if self._state == "result":
            self._hide_at = None

    def _on_leave(self, _event=None) -> None:
        self._hover = False
        if self._state == "result":
            self._hide_at = time.monotonic() + 4.0

    # ------------------------------------------------------------------ settings window
    def show_settings(self) -> None:
        if self._settings_win is None or not self._settings_win.winfo_exists():
            self._build_settings()
        win = self._settings_win
        assert win is not None
        self._refresh_settings_vars()
        win.deiconify()
        win.lift()
        win.attributes("-topmost", True)
        win.after(60, lambda: win.attributes("-topmost", False))
        win.focus_force()
        self._center_settings()

    def _center_settings(self) -> None:
        win = self._settings_win
        if win is None:
            return
        win.update_idletasks()
        w = win.winfo_reqwidth()
        h = win.winfo_reqheight()
        left, top, right, bottom = winapi.work_area()
        x = left + max(0, (right - left - w) // 2)
        y = top + max(0, (bottom - top - h) // 2)
        win.geometry(f"+{x}+{y}")

    def _build_settings(self) -> None:
        win = tk.Toplevel(self.root)
        win.withdraw()
        win.title(f"{APP_NAME_FA} — راهنما و تنظیمات")
        win.configure(bg=NAVY)
        win.resizable(False, False)
        try:
            icon = load_tray_image(64)
            from PIL import ImageTk

            self._settings_icon = ImageTk.PhotoImage(icon)
            win.iconphoto(True, self._settings_icon)
        except Exception:
            pass
        win.protocol("WM_DELETE_WINDOW", self._hide_settings)
        self._settings_win = win
        pad = self._px(24)
        outer = tk.Frame(win, bg=NAVY, padx=pad, pady=self._px(20))
        outer.pack(fill="both", expand=True)

        tk.Label(outer, text=APP_NAME_FA, bg=NAVY, fg=GOLD_LIGHT, font=self._font(21, "bold"),
                 anchor="e").pack(fill="x", anchor="e")
        tk.Label(outer, text="تبدیل گفتار فارسی به متن • کاملاً آفلاین", bg=NAVY, fg=MUTED,
                 font=self._font(11), anchor="e").pack(fill="x", pady=(self._px(2), self._px(14)))

        card = tk.Frame(outer, bg=CARD, highlightbackground=CARD_BORDER, highlightthickness=1,
                        padx=self._px(18), pady=self._px(14))
        card.pack(fill="x")

        tk.Label(card, text="کلید صحبت (نگه دار، حرف بزن، رها کن)", bg=CARD, fg=GOLD_LIGHT,
                 font=self._font(12.5, "bold"), anchor="e").pack(fill="x", anchor="e", pady=(0, self._px(4)))
        hotkey_var = tk.StringVar(value=self.settings.hotkey)
        self._settings_vars["hotkey"] = hotkey_var

        def on_hotkey() -> None:
            value = hotkey_var.get()
            self.settings.hotkey = value
            self.hooks.set_hotkey(value)

        grid = tk.Frame(card, bg=CARD)
        grid.pack(fill="x", anchor="e")
        for index, (key, (label, _names)) in enumerate(HOTKEYS.items()):
            rb = tk.Radiobutton(
                grid, text=label, value=key, variable=hotkey_var, command=on_hotkey,
                bg=CARD, fg=WHITE, selectcolor=CARD, activebackground=CARD, activeforeground=GOLD_LIGHT,
                font=self._font(12), anchor="e", highlightthickness=0, bd=0, padx=self._px(4),
                pady=self._px(3), cursor="hand2",
            )
            # RTL grid: fill right-to-left, two columns.
            col = 1 - (index % 2)
            row = index // 2
            rb.grid(row=row, column=col, sticky="e", padx=self._px(10))

        sep = tk.Frame(card, bg=CARD_BORDER, height=1)
        sep.pack(fill="x", pady=self._px(10))

        paste_var = tk.BooleanVar(value=self.settings.auto_paste)
        self._settings_vars["auto_paste"] = paste_var

        def on_paste() -> None:
            value = bool(paste_var.get())
            self.settings.auto_paste = value
            self.hooks.set_auto_paste(value)

        tk.Checkbutton(
            card, text="متن پس از تشخیص، خودکار در برنامهٔ فعال نوشته شود", variable=paste_var,
            command=on_paste, bg=CARD, fg=WHITE, selectcolor=CARD, activebackground=CARD,
            activeforeground=GOLD_LIGHT, font=self._font(11.5), anchor="e", highlightthickness=0, bd=0,
            padx=0, pady=self._px(3), cursor="hand2",
        ).pack(fill="x", anchor="e")

        start_var = tk.BooleanVar(value=self.settings.auto_start)
        self._settings_vars["auto_start"] = start_var

        def on_start() -> None:
            value = bool(start_var.get())
            self.settings.auto_start = value
            self.hooks.set_auto_start(value)

        tk.Checkbutton(
            card, text="اجرا هنگام روشن شدن ویندوز", variable=start_var, command=on_start,
            bg=CARD, fg=WHITE, selectcolor=CARD, activebackground=CARD, activeforeground=GOLD_LIGHT,
            font=self._font(11.5), anchor="e", highlightthickness=0, bd=0, padx=0, pady=self._px(3),
            cursor="hand2",
        ).pack(fill="x", anchor="e")

        tk.Label(card, text="مدل", bg=CARD, fg=MUTED, font=self._font(10), anchor="e").pack(
            fill="x", anchor="e", pady=(self._px(10), 0))
        self._engine_status_label = tk.Label(card, text=self._engine_status, bg=CARD, fg=GOLD_LIGHT,
                                             font=self._font(10.5), anchor="e", wraplength=self._px(520),
                                             justify="right")
        self._engine_status_label.pack(fill="x", anchor="e")

        help_frame = tk.Frame(outer, bg=NAVY)
        help_frame.pack(fill="x", pady=(self._px(14), self._px(12)))
        tk.Label(
            help_frame,
            text=(
                "کلید صحبت را نگه دار و حرف بزن؛ وقتی رها کنی، متن در پایین صفحه ظاهر و در حافظه کپی می‌شود.\n"
                "برای بستن پاپ‌آپ کلید Esc را بزن. برنامه کنار ساعت ویندوز می‌ماند؛ روی آیکن آن راست‌کلیک کن."
            ),
            bg=NAVY, fg=MUTED, font=self._font(10.5), anchor="e", justify="right", wraplength=self._px(560),
        ).pack(fill="x", anchor="e")

        footer = tk.Frame(outer, bg=NAVY)
        footer.pack(fill="x")
        close_btn = tk.Button(
            footer, text="بستن", command=self._hide_settings, bg=GOLD, fg=NAVY, activebackground=GOLD_LIGHT,
            activeforeground=NAVY, relief="flat", bd=0, font=self._font(12, "bold"), padx=self._px(28),
            pady=self._px(7), cursor="hand2",
        )
        close_btn.pack(side="left")

    def _refresh_settings_vars(self) -> None:
        if not self._settings_vars:
            return
        self._settings_vars["hotkey"].set(self.settings.hotkey)
        self._settings_vars["auto_paste"].set(self.settings.auto_paste)
        self._settings_vars["auto_start"].set(self.settings.auto_start)
        if self._engine_status_label is not None and self._engine_status_label.winfo_exists():
            self._engine_status_label.configure(text=self._engine_status)

    def _hide_settings(self) -> None:
        if self._settings_win is not None and self._settings_win.winfo_exists():
            self._settings_win.withdraw()
