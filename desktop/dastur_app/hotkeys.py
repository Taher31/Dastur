"""Global push-to-talk hook (hold a key to talk, release to transcribe)."""

from __future__ import annotations

import logging
import queue

from .config import HOTKEYS, MODIFIER_NAMES, TOGGLE_KEY, Settings

log = logging.getLogger("dastur.hotkeys")


class HotkeyListener:
    """Low-level keyboard hook around the `keyboard` package.

    The callback only enqueues tiny events so the hook never blocks the OS input queue.
    """

    def __init__(self, settings: Settings, events: "queue.Queue") -> None:
        self.settings = settings
        self.events = events
        self._held: str | None = None
        self._toggle_held = False
        self._hook = None
        self._active = False

    def start(self) -> None:
        import keyboard

        self._hook = keyboard.hook(self._on_event, suppress=False)
        self._active = True
        log.info("hotkey listener started (%s)", self.settings.hotkey_label)

    def stop(self) -> None:
        self._active = False
        try:
            import keyboard

            if self._hook is not None:
                keyboard.unhook(self._hook)
        except Exception:
            pass
        self._hook = None

    def reset(self) -> None:
        self._held = None

    @property
    def active_names(self) -> frozenset[str]:
        return frozenset(HOTKEYS.get(self.settings.hotkey, HOTKEYS["right_alt"])[1])

    def _on_event(self, event) -> None:
        if not self._active:
            return
        name = (event.name or "").lower()
        kind = event.event_type
        if kind == "down":
            if name == "esc":
                self.events.put(("esc",))
                return
            if name == TOGGLE_KEY:
                if not self._toggle_held:
                    self._toggle_held = True
                    self.events.put(("toggle_record",))
                return
            names = self.active_names
            if name in names:
                if self._held is None:
                    self._held = name
                    self.events.put(("hot_down",))
                return
            # Holding the talk key and pressing something else (e.g. Alt+Tab) must not
            # start talking: the UI decides whether to cancel an active recording.
            if self._held is not None and name not in MODIFIER_NAMES:
                self.events.put(("other_key", name))
        elif kind == "up":
            if name == TOGGLE_KEY:
                self._toggle_held = False
                return
            if self._held is not None and name == self._held:
                self._held = None
                self.events.put(("hot_up",))
