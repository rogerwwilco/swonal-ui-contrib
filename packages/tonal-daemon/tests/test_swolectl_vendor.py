from __future__ import annotations

import re
from pathlib import Path

import swolectl


def test_upstream_commit_pin_is_valid_sha() -> None:
    pin_path = Path(__file__).resolve().parent.parent / "swolectl" / "UPSTREAM_COMMIT"
    sha = pin_path.read_text(encoding="utf-8").strip()
    assert re.fullmatch(r"[0-9a-f]{40}", sha), f"Expected 40-char git SHA, got: {sha!r}"


def test_experimental_resistance_modes_reexported() -> None:
    assert "EXPERIMENTAL_RESISTANCE_MODES" in swolectl.__all__
    assert swolectl.ResistanceMode.BELL_ECCENTRIC in swolectl.EXPERIMENTAL_RESISTANCE_MODES
