"""Small, dependency-free settings store for Dastur Desktop."""

from __future__ import annotations

import json
import os
from dataclasses import dataclass
from pathlib import Path

# Keyboard names reported by the `keyboard` package on Windows.
# Note: the library calls left Alt "alt" and left Ctrl "ctrl"; the right variants
# have explicit names.
HOTKEYS: dict[str, tuple[str, tuple[str, ...]]] = {
    "right_alt": ("Alt راست", ("right alt",)),
    "both_alt": ("Alt چپ و راست", ("alt", "right alt")),
    "left_alt": ("Alt چپ", ("alt",)),
    "right_ctrl": ("Ctrl راست", ("right ctrl",)),
    "f9": ("F9", ("f9",)),
}

MODIFIER_NAMES = frozenset({"alt", "right alt", "ctrl", "right ctrl", "shift", "left shift", "right shift", "win"})

# Walking dictation: click the record button, talk for a few minutes, click again.
MAX_RECORD_SECONDS = 300


def app_data_dir() -> Path:
    base = os.environ.get("APPDATA") or str(Path.home() / "AppData" / "Roaming")
    return Path(base) / "DasturDesktop"


def app_local_dir() -> Path:
    base = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
    return Path(base) / "DasturDesktop"


@dataclass
class Settings:
    hotkey: str = "right_alt"
    auto_paste: bool = False
    auto_start: bool = False
    # Floating bar position (physical pixels): horizontal center and bottom edge.
    # None means the default (bottom center of the work area).
    bar_center_x: int | None = None
    bar_bottom: int | None = None

    # -- derived helpers -------------------------------------------------
    @property
    def hotkey_names(self) -> frozenset[str]:
        return frozenset(HOTKEYS.get(self.hotkey, HOTKEYS["right_alt"])[1])

    @property
    def hotkey_label(self) -> str:
        return HOTKEYS.get(self.hotkey, HOTKEYS["right_alt"])[0]

    # -- persistence -----------------------------------------------------
    @staticmethod
    def path() -> Path:
        return app_data_dir() / "settings.json"

    @classmethod
    def load(cls) -> "Settings":
        data: dict = {}
        try:
            data = json.loads(cls.path().read_text(encoding="utf-8"))
        except Exception:
            pass
        hotkey = data.get("hotkey", "right_alt")
        if hotkey not in HOTKEYS:
            hotkey = "right_alt"

        def opt_int(value) -> int | None:
            try:
                return int(value) if value is not None else None
            except (TypeError, ValueError):
                return None

        return cls(
            hotkey=hotkey,
            auto_paste=bool(data.get("auto_paste", False)),
            auto_start=bool(data.get("auto_start", False)),
            bar_center_x=opt_int(data.get("bar_center_x")),
            bar_bottom=opt_int(data.get("bar_bottom")),
        )

    def save(self) -> None:
        try:
            path = self.path()
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(
                json.dumps(
                    {
                        "hotkey": self.hotkey,
                        "auto_paste": self.auto_paste,
                        "auto_start": self.auto_start,
                        "bar_center_x": self.bar_center_x,
                        "bar_bottom": self.bar_bottom,
                    },
                    ensure_ascii=False,
                    indent=2,
                ),
                encoding="utf-8",
            )
        except Exception:
            # Settings persistence must never crash the assistant.
            pass
