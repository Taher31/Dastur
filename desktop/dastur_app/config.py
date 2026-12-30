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

MAX_RECORD_SECONDS = 60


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
        return cls(
            hotkey=hotkey,
            auto_paste=bool(data.get("auto_paste", False)),
            auto_start=bool(data.get("auto_start", False)),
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
                    },
                    ensure_ascii=False,
                    indent=2,
                ),
                encoding="utf-8",
            )
        except Exception:
            # Settings persistence must never crash the assistant.
            pass
