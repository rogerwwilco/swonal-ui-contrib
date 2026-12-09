"""Motor controller abstraction, safety watchdog, and Phase 1.5 Bar Tilt Cutout."""
from __future__ import annotations

import asyncio
import glob
import inspect
import json
import logging
import math
import os
from pathlib import Path
import struct
import threading
import time
from typing import Any, Callable, Dict, Optional, Union

from pydantic import BaseModel, Field

if not hasattr(BaseModel, "model_dump"):
    BaseModel.model_dump = BaseModel.dict  # type: ignore[attr-defined]

from src.mock_motor import MockMotorSimulator

logger = logging.getLogger("tonal-daemon.motor")

# What the kiosk/companion says is attached; the Tonal does not detect attachments. It only
# changes behaviour in one place: the bar-tilt cutout runs with BAR and nothing else.
VALID_ACCESSORIES = {"HANDLES", "BAR", "ROPE", "ANKLE_STRAPS", "BODYWEIGHT"}
STANDARD_PROFILES = {"standard", "eccentric", "chains", "spotter", "burnout", "smart_flex"}
EXPERIMENTAL_PROFILES = {
    "bell_eccentric",
    "reverse_chains_eccentric",
    "chains_eccentric",
    "quadratic_eccentric",
    "perturbation",
    "reverse_chains",
    "eccentric_reduction",
}
MODIFIER_PROFILES = {"eccentric", "chains", "smart_flex"} | EXPERIMENTAL_PROFILES
VALID_PROFILES = STANDARD_PROFILES | EXPERIMENTAL_PROFILES

MSG_CART_POSITION = 0x1020
MSG_COLUMN_ROTATION = 0x1021
MSG_ARM_POSITION = 0x1025
MSG_MOTOR_TELEMETRY = 0x1024
MSG_BLE_CONNECTION = 0x1031
MSG_BLE_CONTROL = 0x1032
MSG_BLE_BUTTON = 0x1033
MSG_BLE_BATT_LEVEL = 0x1037
MSG_BLE_CONNECTION_V2 = 0x2000
MSG_BLE_BUTTON_V2 = 0x2003
MSG_BLE_BATT_V2 = 0x2007

# Physical Tonal V1 rotation degree thresholds (0x1025 rotation_position: ~37° -> R1, ~88° -> R2, ~138° -> R3)
ROTATION_NOTCH_BOUNDARIES = (62, 112)
ROTATION_HYSTERESIS_DEG = 8

# Motor serial link loss. Seen on a Tonal V1 (fw 5.2.18.0): when the motor board hears nothing
# from the host for ~3 s it resets its USB link and drops resistance by itself; /dev/ttyACM0
# disappears and comes back ~0.25 s later (as /dev/ttyACM1). The old serial handle then fails
# every read/write with EIO, so the daemon must reopen the port instead of retrying the dead one.
# I/O failures in the telemetry loop, with no good telemetry frame in between, before declaring loss.
# Only a good frame resets the count: a timeout is not counted, but it is no sign of a live link either.
LINK_LOST_IO_ERRORS = 3
LINK_RECONNECT_INTERVAL_SEC = 1.0
# After the reconnect disengage, how long to wait for the board's own enable latch to read off.
# Without that the outage continues and the link is retried.
LINK_DISENGAGE_CONFIRM_SEC = 1.0
# The latch must read off in every new sample seen for this long (and in at least
# LINK_DISENGAGE_SETTLE_SAMPLES of them). swolectl's reader does read(512) with a 0.1 s timeout,
# so frames arrive in batches up to ~100 ms old: the first sample after the write can predate the
# board applying the disengage. The window spans more than two such batches.
LINK_DISENGAGE_SETTLE_SEC = 0.25
LINK_DISENGAGE_SETTLE_SAMPLES = 3


def quantize_arm_rotation_notch(raw_value: int, prev_notch: int = 1) -> int:
    """Convert raw 0x1025 rotation_position degrees (or already-discrete 1..3 notch) into R1..R3."""
    if raw_value <= 3:
        return max(1, int(raw_value))
    b1, b2 = ROTATION_NOTCH_BOUNDARIES
    h = ROTATION_HYSTERESIS_DEG
    if prev_notch <= 1:
        if raw_value >= b2 + h:
            return 3
        if raw_value >= b1 + h:
            return 2
        return 1
    if prev_notch == 2:
        if raw_value < b1 - h:
            return 1
        if raw_value >= b2 + h:
            return 3
        return 2
    # prev_notch >= 3
    if raw_value < b1 - h:
        return 1
    if raw_value < b2 - h:
        return 2
    return 3


ANGLE_FOLDED = 0


def decode_telescope_angle_notch(raw_telescope: int) -> Optional[int]:
    """Convert the raw 0x1025 angle detent (swolectl's telescope_position) into the reported angle.

    Seen on a Tonal V1 (firmware 5.2.18.0), setting each detent by hand: raw 1 = arm folded,
    2 = pointing down (~36 deg) ... 6 = pointing up (~135 deg), 0 = between detents.
    Reported: folded -> 0 (ANGLE_FOLDED), 2..6 -> A1..A5, between -> None (keep the last value).
    Folded used to read A1, the same as pointing down, so a folded arm looked aligned.
    """
    raw = int(raw_telescope)
    if raw <= 0:
        return None
    if raw == 1:
        return ANGLE_FOLDED
    return min(5, raw - 1)


def decode_cart_position(payload: bytes) -> tuple[int, int]:
    """Decode swolectl 0x1020 (2 bytes: left height, right height)."""
    if len(payload) != 2:
        raise ValueError("cart position (0x1020) must be 2 bytes")
    return int(payload[0]), int(payload[1])


def decode_column_rotation(payload: bytes) -> tuple[int, bool, int, bool]:
    """Decode swolectl 0x1021 (4 bytes: [left_unlocked, left_pos, right_unlocked, right_pos])."""
    if len(payload) != 4:
        raise ValueError("column rotation (0x1021) must be 4 bytes")
    return int(payload[1]), bool(payload[0]), int(payload[3]), bool(payload[2])


def decode_arm_position(payload: bytes) -> dict[str, Any]:
    """Decode swolectl 0x1025 (4-byte LE per-side telescope, angle, side, lock flags)."""
    if len(payload) != 4:
        raise ValueError("arm position (0x1025) must be 4 bytes")
    packed = int.from_bytes(payload, "little")
    side_id = (packed >> 16) & 0x0F
    return {
        "telescope_position": packed & 0xFF,
        "angle": (packed >> 8) & 0xFF,
        "side": "left" if side_id == 0 else "right",
        "is_rotation_locked": bool(packed & (1 << 20)),
        "is_rotation_and_telescope_locked": bool(packed & (1 << 21)),
    }


def _is_accessory_button_press(payload: bytes) -> bool:
    """True only for a handle/bar button press in a 0x2003 frame (see _on_swolectl_frame).

    Seen on a Tonal V1 (firmware 5.2.18.0): byte 8 = (button << 4) | event, byte 9 = 0x01 on
    press for handles and the bar button, 0x21 for the arm rotation-release button (rejected:
    it only unlocks the arm). Each handle has two buttons, one at each end, which both toggle
    weight on the stock app: button 1 = 0x01, button 2 = 0x11. The motor board also engages
    by itself on a button-2 press, so ignoring it leaves resistance the daemon doesn't track.
    """
    if len(payload) < 10:
        return False
    return payload[8] in (0x01, 0x11) and payload[9] == 0x01


async def _to_thread(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    if hasattr(asyncio, "to_thread"):
        return await asyncio.to_thread(fn, *args, **kwargs)
    import functools
    loop = asyncio.get_running_loop()
    return await loop.run_in_executor(None, functools.partial(fn, *args, **kwargs))


async def _invoke_controller(fn: Callable[..., Any], *args: Any, **kwargs: Any) -> Any:
    """Invoke either an async mock method or a blocking synchronous swolectl method."""
    if inspect.iscoroutinefunction(fn):
        return await fn(*args, **kwargs)
    result = await _to_thread(fn, *args, **kwargs)
    if inspect.isawaitable(result):
        return await result
    return result


async def _finish_even_if_cancelled(awaitable: Any) -> Any:
    """Await `awaitable` to the end, even if the caller is cancelled meanwhile, then re-raise
    the cancellation. For controller calls running in a worker thread, which cancelling can't
    stop: the caller keeps holding its lock until the thread has returned."""
    fut = asyncio.ensure_future(awaitable)
    cancelled = False
    while True:
        try:
            result = await asyncio.shield(fut)
            break
        except asyncio.CancelledError:
            if fut.cancelled():
                raise
            cancelled = True  # wait on; the next pass returns once it is done
        except Exception:
            if cancelled:
                raise asyncio.CancelledError()
            raise
    if cancelled:
        raise asyncio.CancelledError()
    return result


class MotorLoadRefused(ValueError):
    """A ``require_disengaged`` load (weight / mode / attachment) was refused.

    Apps set ``require_disengaged`` on loads they start themselves (next routine step, a Work-In
    partner's settings, a remembered exercise), which must never land on an engaged motor: the
    lifter would get a different weight in hand, and on the BAR the attachment drives the bar-tilt
    cutout. The lifter's own +/- and mode buttons don't set it and still adjust the lift in hand.

    ``code`` is ``"ENGAGED"`` (the weight is on) or ``"LINK_LOST"`` (the motor board link is down,
    so the weight state isn't known). A ValueError, so callers that only catch ValueError still
    report it instead of dropping the client.
    """

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code


class CableState(BaseModel):
    position: float = 0.0
    velocity: float = 0.0
    load_lb: float = 0.0


class ArmRotationState(BaseModel):
    left: int = 2
    right: int = 2
    left_unlocked: bool = False
    right_unlocked: bool = False

    def __getitem__(self, key: str) -> Any:
        return getattr(self, key)

    def get(self, key: str, default: Any = None) -> Any:
        return getattr(self, key, default)

    def __eq__(self, other: Any) -> bool:
        if isinstance(other, dict):
            return self.model_dump() == other
        return super().__eq__(other)


class ArmPositions(BaseModel):
    height: Dict[str, int] = Field(default_factory=lambda: {"left": 4, "right": 4})
    rotation: ArmRotationState = Field(default_factory=ArmRotationState)
    angle: Dict[str, int] = Field(default_factory=lambda: {"left": 1, "right": 1})


class TelemetryFrame(BaseModel):
    type: str = "telemetry"
    mode: str = "CUSTOM"
    weight_enabled: bool = False
    target_weight_lb: float = 45.0
    applied_resistance_lb: float = 0.0
    profile_mode: str = "standard"
    modifier_pct: int = 0
    rep_count: int = 0
    accessory: str = "HANDLES"
    left_cable: CableState = Field(default_factory=CableState)
    right_cable: CableState = Field(default_factory=CableState)
    arm_positions: ArmPositions = Field(default_factory=ArmPositions)
    link_lost: bool = False  # True while the motor board link is down (values are not live)


# expected_accessory after a daemon restart when the kept declaration can't be read: matches no
# attachment, so button engages stay held until an app declares (or clears) one again.
UNKNOWN_ACCESSORY = "UNKNOWN"


class ButtonEngageRefused(RuntimeError):
    """A Smart Handle / Bar button press asked to engage while the app still owes an attachment.

    Raised by ``toggle_resistance(from_button=True)`` when an app has declared, with
    ``set_expected_accessory``, the attachment of the step it shows and the daemon's
    ``active_accessory`` is still another one (the app's ``set_accessory`` hasn't landed yet).
    Turning the weight off is never refused. A RuntimeError, so callers that already catch
    RuntimeError from toggle_resistance keep working.
    """

    code = "ACCESSORY_PENDING"

    def __init__(self, expected_accessory: str, active_accessory: str) -> None:
        super().__init__(
            "Refused: the attachment for this step (%s) has not reached the daemon yet "
            "(active: %s)" % (expected_accessory, active_accessory)
        )
        self.expected_accessory = expected_accessory
        self.active_accessory = active_accessory


class DisengageNotConfirmedError(RuntimeError):
    """The link came up, but the board did not confirm resistance off after the disengage.

    The bridge is left in FAULT with weight_enabled True; telemetry, the watchdog and
    disable_resistance() keep working, and a later initialize() tries again.
    """


class LinkLostDuringBringUpError(RuntimeError):
    """The motor link was lost (or its reader stopped) during a bring-up on that link.

    The bridge is left in FAULT with _link_lost set, so the telemetry loop reconnects the way it
    does after any link loss (new link, disengage first and confirmed).
    """

class _LatchSampleTap:
    """Collects the board's enable latch from every motor telemetry frame while capturing.

    `Controller.telemetry` only holds the newest sample, so when one 512-byte read decodes several
    frames, polling it misses the ones in between. swolectl calls frame callbacks from its reader
    thread for every frame, right after `_handle()` stored that frame's MotorTelemetry in
    `Controller.telemetry`, so the callback reads the latch of exactly that frame. Each latch is
    kept with the monotonic time the frame was received, so the settle window measures the
    frames themselves, not when the event loop got round to draining them.

    swolectl has no way to remove a callback, so one tap is registered per controller and stays
    idle (one flag check per frame) outside a capture.
    """

    def __init__(self, controller: Any):
        self._controller = controller
        self._lock = threading.Lock()
        self._capturing = False
        self._samples: list = []

    def on_frame(self, frame: Any) -> None:
        if getattr(frame, "message_type", None) != MSG_MOTOR_TELEMETRY:
            return
        with self._lock:
            if not self._capturing:
                return
            sample = getattr(self._controller, "telemetry", None)
            self._samples.append(
                (time.monotonic(), getattr(sample, "device_enabled", None), sample)
            )

    def start(self) -> None:
        """Capture from now on, dropping anything seen before."""
        with self._lock:
            self._samples = []
            self._capturing = True

    def stop(self) -> None:
        with self._lock:
            self._capturing = False
            self._samples = []

    def drain(self) -> list:
        """(received_at, latch, sample) of the frames received since the last drain, oldest
        first. `sample` is the MotorTelemetry object the callback read."""
        with self._lock:
            samples, self._samples = self._samples, []
        return samples


class MotorBridge:
    """Manages communication with Tonal V1 Luminary Micro controller or offline mock."""

    def __init__(
        self,
        config: dict,
        controller: Any = None,
        controller_factory: Optional[Callable[[str], Any]] = None,
    ):
        self.config = config
        env_mock = os.getenv("MOCK_TONAL", "").strip().lower() in {"1", "true", "yes"}
        self.mock_mode = env_mock or bool(config.get("daemon", {}).get("mock_mode", False))
        self.port = config.get("serial", {}).get("port", "/dev/ttyACM0")
        self._configured_port = self.port
        self._controller_factory = controller_factory
        self._link_lost = False
        self._link_io_errors = 0
        self._last_reconnect_attempt = 0.0

        safety_cfg = config.get("safety", {})
        self.max_weight = float(safety_cfg.get("maximum_resistance_lb", 200.0))
        self.min_weight = float(safety_cfg.get("minimum_resistance_lb", 5.0))
        self.bar_tilt_enabled = bool(safety_cfg.get("bar_tilt_cutoff_enabled", True))
        self.bar_tilt_threshold = float(safety_cfg.get("bar_tilt_threshold_delta", 35.0))
        self.bar_tilt_dwell_ms = float(safety_cfg.get("bar_tilt_dwell_ms", 250.0))
        self.inactivity_cutoff_sec = float(safety_cfg.get("inactivity_cutoff_sec", 45.0))
        self.experimental_modes_enabled = bool(safety_cfg.get("experimental_modes_enabled", False))
        self._pending_experimental_revert = False
        self.watchdog_timeout_sec = float(
            config.get("daemon", {}).get("watchdog_timeout_sec", 5.0)
        )
        self._bar_tilt_start_time: Optional[float] = None
        self._last_cable_activity_ts: float = time.monotonic()
        self._last_activity_cable_pos: Optional[tuple[float, float]] = None

        self.state = "DISCONNECTED"
        self.weight_enabled = False
        self.maintenance_locked = False
        # Start at the configured minimum, not a fixed 45 lb: a handle/bar press right after the
        # daemon starts (or the board engaging on its own) must not apply a weight nobody chose.
        self.target_weight_lb = self.min_weight
        self.profile_mode = "standard"
        self.modifier_pct = 0
        self.rep_count = 0
        self.active_accessory = "HANDLES"
        # Opt-in (set_expected_accessory): the attachment of the step an app shows. While it is
        # set and differs from active_accessory, a handle / bar button press can't engage. Kept on
        # disk (see _load_expected_accessory) so a daemon restart, which resets active_accessory
        # to a HANDLES guess, still holds button engages until the app confirms the attachment.
        daemon_cfg = config.get("daemon", {})
        expected_path = daemon_cfg.get("expected_accessory_path")
        if expected_path is None and not self.mock_mode:
            expected_path = "/data/local/swonal-expected-accessory.json"
        self._expected_accessory_path: Optional[Path] = (
            Path(expected_path) if expected_path else None
        )
        self.expected_accessory: Optional[str] = self._load_expected_accessory()
        # Whether the declaration in expected_accessory is the one kept on disk (True), isn't
        # (False: its save failed, or the kept file was unreadable), or there is no file (None).
        # Updated with every declaration, so a reply never pairs one declaration with another's
        # save result. _expected_seq counts declarations, to tell a caller it was superseded.
        if self._expected_accessory_path is None:
            self._expected_persisted: Optional[bool] = None
        else:
            self._expected_persisted = self.expected_accessory != UNKNOWN_ACCESSORY
        self._expected_seq = 0
        self.cable_zero_offsets = {"left": 0.0, "right": 0.0}
        self.last_calibrated_at: Optional[float] = None

        self.last_heartbeat = time.monotonic()
        self.last_interaction = time.monotonic()
        self._cmd_lock = asyncio.Lock()
        # WEIGHT OFF during a bring-up on a usable link (see disable_resistance()): while
        # _bring_up_link_unlocked() holds _cmd_lock, disable_resistance() (and a toggle that turns
        # the weight off) sends its disengage without waiting for the lock. The bring-up waits for
        # those writes before it releases the lock. Each one bumps _off_epoch, and so does a
        # bring-up that disengaged, so an enable that was already waiting for the lock is refused
        # when it gets it instead of undoing the off.
        self._bring_up_active = False
        # True from the start of a bring-up that will send its own disengage to end an engagement
        # the daemon commanded (e.g. a re-init from ACTIVE_WEIGHT_ON) until that disengage has
        # been confirmed or has failed, or a WEIGHT OFF has been sent meanwhile: until then the
        # uncommanded-engage guard leaves the latch to it.
        self._bring_up_disengaging = False
        self._bring_up_offs: list = []
        self._off_epoch = 0
        self._telemetry_callbacks: list[Callable[[dict], Any]] = []
        self._loop_task: Optional[asyncio.Task] = None
        self._controller = controller
        self._frame_callback_ctrl: Any = None  # the controller _on_swolectl_frame is registered on
        self._arm_cache_path = Path(
            config.get("daemon", {}).get(
                "arm_cache_path", "/data/local/swonal-arm-positions.json"
            )
        )
        self._hardware_arm_positions = self._load_cached_arm_positions()
        self._last_saved_arm_key = ""
        self._hardware_arm_0x1025_unlocked = {"left": False, "right": False}
        self._ble_button_callbacks: list[Callable[[dict], Any]] = []
        # Per-controller frame tap for the reconnect's disengage confirmation (see _LatchSampleTap).
        self._latch_tap: Optional[_LatchSampleTap] = None
        self._last_mcb_button_ts: float = 0.0
        # Uncommanded-engage guard: the motor board can latch resistance on by itself
        # (e.g. a handle button it handles in firmware) while weight_enabled stays False,
        # which would bypass the watchdog and inactivity cutoffs.
        self._last_enable_cmd_ts: float = 0.0
        self._last_disable_telemetry_obj: Any = None
        self._disengage_needs_confirmation: bool = False
        self._uncommanded_latch_since: Optional[float] = None
        self._last_uncommanded_alert_ts: float = 0.0
        self._connected_ble_accessories: dict[int, dict[str, Any]] = {}
        self._recent_aux_frames: list[dict[str, Any]] = []
        self._raw_column_rotation_bytes: Optional[bytes] = None
        self._prev_cable_pos: Optional[tuple[float, float]] = None
        self._prev_cable_ts: float = 0.0
        self._smoothed_cable_vel: tuple[float, float] = (0.0, 0.0)
        self._mock_sim = MockMotorSimulator(
            min_weight=self.min_weight, max_weight=self.max_weight
        )

    def register_ble_button_callback(self, cb: Callable[[dict], Any]) -> None:
        """Register callback invoked when MCB/Bobble relays a 0x1033 BLE_BUTTON event."""
        self._ble_button_callbacks.append(cb)

    def _on_swolectl_frame(self, frame: Any) -> None:
        """Handle asynchronous MCB/Bobble protocol frames (0x1031 BLE_CONNECTION, 0x1033 BLE_BUTTON, 0x1037 BLE_BATT_LEVEL)."""
        msg_type = getattr(frame, "message_type", None)
        payload = getattr(frame, "payload", b"") or b""
        source = int(getattr(frame, "source", 0))

        if msg_type == MSG_COLUMN_ROTATION and len(payload) == 4:
            raw_bytes = bytes(payload)
            if raw_bytes != self._raw_column_rotation_bytes:
                logger.info(
                    "MCB COLUMN_ROTATION (0x1021) raw=%s (L_unlk=%d L_pos=%d R_unlk=%d R_pos=%d)",
                    raw_bytes.hex(),
                    raw_bytes[0],
                    raw_bytes[1],
                    raw_bytes[2],
                    raw_bytes[3],
                )
            self._raw_column_rotation_bytes = raw_bytes

        # Record non-periodic/auxiliary protocol frames (BLE, device announcements, etc.) for diagnostics
        if msg_type not in (0x1024, 0x102E, 0x1020, 0x1021, 0x1025, 0x1001, 0x1018, 0x1019, 0x1010):
            entry = {
                "msg_type": hex(int(msg_type)) if msg_type is not None else "none",
                "source": source,
                "payload_hex": payload.hex(),
                "ts": round(time.time(), 2),
            }
            self._recent_aux_frames.append(entry)
            if len(self._recent_aux_frames) > 20:
                self._recent_aux_frames = self._recent_aux_frames[-20:]
            logger.info("MCB AUX FRAME type=%s src=%d payload=%s", entry["msg_type"], source, entry["payload_hex"])

        if msg_type in (MSG_BLE_CONNECTION, MSG_BLE_CONNECTION_V2):
            acc_key = int.from_bytes(payload[:4], "little") if len(payload) >= 4 else source
            logger.info("MCB BLE_CONNECTION (%s) src=%d payload=%s", hex(int(msg_type)), source, payload.hex())
            self._connected_ble_accessories[acc_key] = {
                "source": source,
                "device_id": payload[:8].hex() if len(payload) >= 8 else str(source),
                "payload_hex": payload.hex(),
                "last_seen": time.time(),
            }
        elif msg_type in (MSG_BLE_BATT_LEVEL, MSG_BLE_BATT_V2):
            if payload:
                acc_key = int.from_bytes(payload[:4], "little") if len(payload) >= 4 else source
                acc = self._connected_ble_accessories.setdefault(acc_key, {"source": source})
                acc["battery_payload_hex"] = payload.hex()
                acc["last_seen"] = time.time()
        elif msg_type in (MSG_BLE_BUTTON, MSG_BLE_BUTTON_V2):
            logger.info("MCB BLE_BUTTON (%s) src=%d payload=%s", hex(int(msg_type)), source, payload.hex())
            now = time.monotonic()
            if msg_type == MSG_BLE_BUTTON_V2:
                # Physical Tonal V1 0x2003 payload: [0:8]=device_id, [8]=(button << 4) | event
                # (event 0x1=press, 0x3=release), [9]=button state.
                # Handles and the bar button report [9]=0x01 on press / 0x00 on release.
                # The arm modules' rotation-release button uses the same message with
                # [9]=0x21/0x20; pressing it to adjust an arm must never toggle resistance.
                if not _is_accessory_button_press(payload):
                    return
            else:
                if len(payload) >= 2 and payload[1] == 0:
                    return
            if now - self._last_mcb_button_ts < 0.40:
                return
            self._last_mcb_button_ts = now
            event = {
                "type": "handle_event",
                "action": "toggle_weight",
                "source": "mcb_ble",
                "accessory_source": source,
                "payload_hex": payload.hex(),
                "timestamp": time.time(),
            }
            for cb in list(self._ble_button_callbacks):
                try:
                    cb(event)
                except Exception as exc:
                    logger.error("BLE button callback error: %s", exc)

    def _load_cached_arm_positions(self) -> ArmPositions:
        if not self.mock_mode and self._arm_cache_path.exists():
            try:
                raw = json.loads(self._arm_cache_path.read_text(encoding="utf-8"))
                arms = ArmPositions(**raw)
                arms.height = {
                    "left": max(1, min(12, int(arms.height.get("left", 1)))),
                    "right": max(1, min(12, int(arms.height.get("right", 1)))),
                }
                # Same scales as the live path: raw rotation detent 1..7 passed through,
                # angle 0 (folded) .. 5.
                arms.rotation = ArmRotationState(
                    left=max(1, min(7, int(arms.rotation.left))),
                    right=max(1, min(7, int(arms.rotation.right))),
                    left_unlocked=False,
                    right_unlocked=False,
                )
                arms.angle = {
                    "left": max(ANGLE_FOLDED, min(5, int(arms.angle.get("left", 1)))),
                    "right": max(ANGLE_FOLDED, min(5, int(arms.angle.get("right", 1)))),
                }
                return arms
            except Exception:
                pass
        return ArmPositions()

    def _save_cached_arm_positions(self, arms: ArmPositions) -> None:
        if self.mock_mode:
            return
        key = f"{arms.height}|{arms.rotation.left}:{arms.rotation.right}:{arms.rotation.left_unlocked}:{arms.rotation.right_unlocked}|{arms.angle}"
        if key == self._last_saved_arm_key:
            return
        self._last_saved_arm_key = key
        try:
            self._arm_cache_path.parent.mkdir(parents=True, exist_ok=True)
            self._arm_cache_path.write_text(
                json.dumps(arms.model_dump()), encoding="utf-8"
            )
        except Exception:
            pass

    def update_hardware_arm_packet(self, message_type: int, payload: bytes) -> ArmPositions:
        """Decode raw 0x1020/0x1021/0x1025 arm sensor payloads into live hardware arm state."""
        height = dict(self._hardware_arm_positions.height)
        rot_state = self._hardware_arm_positions.rotation
        rotation: Dict[str, Any] = {
            "left": int(rot_state.left),
            "right": int(rot_state.right),
            "left_unlocked": bool(rot_state.left_unlocked),
            "right_unlocked": bool(rot_state.right_unlocked),
        }
        angle = dict(self._hardware_arm_positions.angle)

        if message_type == MSG_CART_POSITION:
            left_h, right_h = decode_cart_position(payload)
            height = {"left": left_h, "right": right_h}
        elif message_type == MSG_COLUMN_ROTATION:
            left_r, left_unlk, right_r, right_unlk = decode_column_rotation(payload)
            rotation = {
                "left": left_r,
                "right": right_r,
                "left_unlocked": bool(left_unlk or self._hardware_arm_0x1025_unlocked["left"]),
                "right_unlocked": bool(right_unlk or self._hardware_arm_0x1025_unlocked["right"]),
            }
        elif message_type == MSG_ARM_POSITION:
            decoded = decode_arm_position(payload)
            side = decoded["side"]
            quant_angle = decode_telescope_angle_notch(decoded["telescope_position"])
            if quant_angle is not None:
                angle[side] = quant_angle
            unlocked = not (
                decoded["is_rotation_locked"] and decoded["is_rotation_and_telescope_locked"]
            )
            self._hardware_arm_0x1025_unlocked[side] = unlocked
            rotation[f"{side}_unlocked"] = bool(rotation.get(f"{side}_unlocked", False) or unlocked)

        self._hardware_arm_positions = ArmPositions(
            height=height,
            rotation=ArmRotationState(**rotation),
            angle=angle,
        )
        self._save_cached_arm_positions(self._hardware_arm_positions)
        return self._hardware_arm_positions

    def _read_swolectl_arm_positions(self) -> ArmPositions:
        """Read live 0x1020/0x1021/0x1025 arm positions from a swolectl.Controller instance."""
        ctrl = self._controller
        if ctrl is None:
            return self._hardware_arm_positions

        # Drain internal queue so swolectl._frames doesn't grow unbounded at 30Hz
        frames_q = getattr(ctrl, "_frames", None)
        if frames_q is not None and hasattr(frames_q, "empty") and hasattr(frames_q, "get_nowait"):
            try:
                while not frames_q.empty():
                    frames_q.get_nowait()
            except Exception:
                pass

        height = dict(self._hardware_arm_positions.height)
        rot_state = self._hardware_arm_positions.rotation
        rotation: Dict[str, Any] = {
            "left": int(rot_state.left),
            "right": int(rot_state.right),
            "left_unlocked": bool(rot_state.left_unlocked),
            "right_unlocked": bool(rot_state.right_unlocked),
        }
        angle = dict(self._hardware_arm_positions.angle)

        # 1. Horizontal Column Rotation (R) & Moving/Unlocked state from raw 0x1021
        # Disassembled from Tonal McbDevice::processUpstreamMessage (libmcb-service.so @ 0x4d328):
        #   byte 0 = left_unlocked  (0=locked, non-zero=moving/unlocked)
        #   byte 1 = left_position  (raw column detent: 1 = stowed, 2..6 = latching positions, 0 = between;
        #            seen on a Tonal V1, fw 5.2.18.0; passed through as R1..R6)
        #   byte 2 = right_unlocked (0=locked, non-zero=moving/unlocked)
        #   byte 3 = right_position (raw column detent)
        col_rot = getattr(ctrl, "column_rotation", None)
        arm_map = getattr(ctrl, "arm_positions", None)

        left_unlk = False
        right_unlk = False

        raw_1021 = self._raw_column_rotation_bytes
        if raw_1021 is not None and len(raw_1021) == 4:
            left_unlk = bool(raw_1021[0])
            left_r_raw = int(raw_1021[1])
            right_unlk = bool(raw_1021[2])
            right_r_raw = int(raw_1021[3])
            if 1 <= left_r_raw <= 7:
                rotation["left"] = left_r_raw
            if 1 <= right_r_raw <= 7:
                rotation["right"] = right_r_raw
        elif col_rot is not None and hasattr(col_rot, "left_position") and hasattr(col_rot, "right_position"):
            # Fallback when running against unit-test mock controller without raw 0x1021 frame callback
            if int(col_rot.left_position) != 0:
                left_unlk = True
            if int(col_rot.right_position) != 0:
                right_unlk = True

        if isinstance(arm_map, dict):
            for side in ("left", "right"):
                arm = arm_map.get(side)
                if arm is None:
                    continue
                rot_flag = bool(getattr(arm, "is_rotation_locked", False))
                both_flag = bool(getattr(arm, "is_rotation_and_telescope_locked", False))
                # Physical Tonal V1 0x1025 reports raw_flags=0x0/0x1 (bits 20 & 21 == 0) when LOCKED,
                # and sets bit 20/21 when UNLOCKED/in-transition.
                if rot_flag or both_flag:
                    if side == "left":
                        left_unlk = True
                    else:
                        right_unlk = True

        # 2. Vertical Cart Height (0x1020: 1..12)
        cart = getattr(ctrl, "cart_position", None)
        if cart is not None and hasattr(cart, "left") and hasattr(cart, "right"):
            cand_l = int(cart.left)
            cand_r = int(cart.right)
            if 1 <= cand_l <= 12:
                height["left"] = cand_l
            if 1 <= cand_r <= 12:
                height["right"] = cand_r

        # 3. Vertical Arm Angle (0x1025 detent: folded -> A0, 2..6 -> A1..A5, between -> keep last)
        if isinstance(arm_map, dict):
            for side in ("left", "right"):
                arm = arm_map.get(side)
                if arm is None:
                    continue

                if hasattr(arm, "telescope_position"):
                    raw_tele = int(getattr(arm, "telescope_position", 2))
                    quant_angle = decode_telescope_angle_notch(raw_tele)
                    if quant_angle is not None:
                        angle[side] = quant_angle
                elif raw_1021 is None:
                    # Fallback for mock controllers that only expose rotation_position
                    raw_rot_deg = int(getattr(arm, "rotation_position", getattr(arm, "angle", rotation[side])))
                    rotation[side] = quantize_arm_rotation_notch(raw_rot_deg, prev_notch=rotation[side])

        rotation["left_unlocked"] = bool(left_unlk)
        rotation["right_unlocked"] = bool(right_unlk)

        self._hardware_arm_positions = ArmPositions(
            height=height,
            rotation=ArmRotationState(**rotation),
            angle=angle,
        )
        self._save_cached_arm_positions(self._hardware_arm_positions)
        return self._hardware_arm_positions

    async def initialize(self) -> None:
        """Start hardware or mock motor loop."""
        self.update_heartbeat()
        self._link_io_errors = 0
        if self.mock_mode:
            self._link_lost = False
            logger.info("Initializing Motor Bridge in MOCK MODE")
            self.state = "IDLE_WEIGHT_OFF"
            if self._loop_task is None or self._loop_task.done():
                self._loop_task = asyncio.create_task(self._mock_telemetry_loop())
            return

        if not self._link_lost:
            async with self._cmd_lock:
                if not self._link_lost:
                    await self._bring_up_link_unlocked()
                    return
            # The telemetry loop declared link loss while we waited for _cmd_lock: reconnect.

        # release_port() clears _link_lost, so it is only still set if initialize() runs during an
        # outage (e.g. /api/mode/custom while reconnecting) or the old handle failed to close.
        # Don't just clear it: that would reuse the dead handle, or open a new link without a
        # disengage while weight_enabled may still be True. Reconnect the way the telemetry
        # loop does (close, reopen, disengage first), which clears the flag on success.
        if await self._try_reconnect():
            # _try_reconnect() also returns True when the flag was cleared while it waited for
            # _cmd_lock. release_port() (Stock handoff) clears it too, but leaves no controller
            # and no telemetry loop: that is not a reconnect, so don't report success.
            if self._controller is None:
                raise RuntimeError(
                    "Motor board link lost: port was released during reconnect; no controller open"
                )
            if self.state == "FAULT":
                # A read-only reconnect keeps a link whose latch reads on or unknown, but stays in
                # FAULT with the weight counted as possibly on. Link and telemetry are kept; this
                # is not a success. (Another caller's reconnect can also have ended in FAULT.)
                if not self._motor_commands_allowed():
                    raise DisengageNotConfirmedError(
                        "Motor board link restored, but its latch is not reported off "
                        "(read-only: no disengage can be sent)"
                    )
                raise DisengageNotConfirmedError(
                    "Motor board link restored, but the motor is still in FAULT"
                )
            return
        raise RuntimeError("Motor board link lost: reconnect failed (see log)")

    async def _bring_up_link_unlocked(self) -> None:
        """Open the controller if needed and bring it up (caller holds _cmd_lock, link not lost).

        Runs at daemon startup, on Stock -> Custom, and on re-init (/api/mode/custom while already
        in custom mode, on the live link). Unless the daemon already knows the weight is off (an
        idle link with weight_enabled False), the weight may be on: at startup or after the Stock
        app drove the motor nobody knows, and FAULT means a disengage or enable write failed. So
        send a disengage first and wait for the board to report resistance off, as the reconnect
        does, before saying IDLE_WEIGHT_OFF. If that fails, the link is still brought up (so
        telemetry, the watchdog and WEIGHT OFF keep working) but the bridge ends in FAULT with
        weight_enabled True and raises DisengageNotConfirmedError. A later initialize() retries.
        """
        was_state = self.state
        # IDLE_WEIGHT_OFF with weight_enabled False is only the daemon's record: on a live link
        # the board's own latch must read off in its newest sample too (it can latch on by
        # itself, e.g. a handle button the firmware handles). Otherwise the weight may be on.
        possibly_on = (
            self.weight_enabled
            or was_state != "IDLE_WEIGHT_OFF"
            or not self._read_only_latch_off()
        )
        self.port = self._detect_port()
        logger.info("Connecting to physical Tonal motor on %s", self.port)
        disengage_error: Optional[BaseException] = None
        off_error: Optional[BaseException] = None
        checked = True  # False: read-only, no disengage could be sent
        confirmed_off = False  # this bring-up's own disengage was confirmed by the board
        # The guard's own test of a commanded engagement (see _check_uncommanded_engage()), taken
        # before FAULT below would turn it into an uncommanded one.
        was_commanded_on = self.weight_enabled and was_state != "FAULT"
        if possibly_on:
            # Not shown off until this bring-up has confirmed it: FAULT from before the first
            # await until IDLE_WEIGHT_OFF is published at the end. A WEIGHT OFF that goes past the
            # lock meanwhile keeps FAULT (its write returning is no latch reading), so neither its
            # reply nor /health reads idle, and the uncommanded-engage guard treats a latch that
            # reads on as uncommanded.
            self.state = "FAULT"
            if self._hardware_reports_engaged():
                # The board reads its latch on (e.g. it latched on by itself while the daemon
                # recorded the weight off): count the weight as on until this bring-up confirms
                # it off, as its failure paths do. A button press meanwhile is then a WEIGHT OFF
                # (toggle_resistance()), not an engage request.
                self.weight_enabled = True
        # Whether the weight counted as on when this bring-up started: if it fails before it
        # has confirmed the weight off, it is counted on again (see the failure branch below).
        counted_on = self.weight_enabled
        self._bring_up_offs = []
        self._bring_up_active = True  # from here WEIGHT OFF doesn't wait for _cmd_lock
        # Only an engagement the daemon commanded is left to this bring-up's own disengage. A
        # latch that was already uncommanded (on while recorded off, or in FAULT) stays the
        # guard's, during the handshake too.
        self._bring_up_disengaging = possibly_on and was_commanded_on
        try:
            try:
                if self._controller is None:
                    self._controller = self._make_controller(self.port)
                await self._bring_up_handshake()
                if possibly_on:
                    try:
                        checked = await self._send_disengage_after_reconnect()
                        confirmed_off = checked
                    except Exception as exc:
                        # Logged here too: if the rest of the bring-up then fails, only that is
                        # raised.
                        logger.critical(
                            "Motor bring-up from %s: disengage NOT confirmed: %s", was_state, exc
                        )
                        disengage_error = exc
                        self.weight_enabled = True  # not confirmed off: counts as possibly on
                        self.state = "FAULT"
                self._bring_up_disengaging = False  # the guard watches the latch again
                # IDLE_WEIGHT_OFF is only published at the end, once the drain below has found no
                # failed WEIGHT OFF and the checks after it pass. A WEIGHT OFF that fails during
                # the bring-up sets FAULT, and nothing here overwrites it. (A bring-up that started
                # idle with the weight off keeps that state; one that may find it on is in FAULT.)
                await self._bring_up_finish(publish_idle=False)
            finally:
                self._bring_up_disengaging = False  # also when the handshake raised
                # Before anything is committed or the lock is released: no more WEIGHT OFF past
                # the lock, and every one already sent has finished.
                off_error = await self._end_bring_up_offs()
                if possibly_on:
                    # This bring-up turned the weight off. An enable (or a toggle, pressed while
                    # the weight still read on) that has waited for the lock since must not
                    # engage it now.
                    self._off_epoch += 1
            if not self._link_lost and self._controller_link_dead():
                # The telemetry loop would notice a dead reader, but at startup it has only just
                # been created, and poll_arm_sensors() swallows write errors. Check the reader
                # before trusting the result, as the reconnect does, and hand the link to the
                # reconnect (which disengages first): neither success nor "not confirmed".
                await self._on_link_lost("serial reader stopped during bring-up")
            if self._link_lost:
                # Declared by the telemetry loop (it doesn't take _cmd_lock) during the bring-up,
                # or just above.
                raise LinkLostDuringBringUpError(
                    "Motor board link lost during bring-up (reconnecting; the reconnect disengages first)"
                )
        except Exception as exc:
            logger.error("Failed to bind motor controller hardware: %s", exc)
            self.state = "FAULT"
            if off_error is not None or (
                possibly_on
                and ((counted_on and not confirmed_off) or self._hardware_reports_engaged())
            ):
                # Possibly on: a WEIGHT OFF sent meanwhile failed; or the weight counted as on
                # when this bring-up started and it didn't confirm it off (a WEIGHT OFF whose
                # write returned meanwhile cleared weight_enabled, but a returned write is no
                # latch reading); or the board reads the latch on. A bring-up that started with
                # the weight recorded off (e.g. from Stock) and found no latch on keeps it off,
                # as before.
                self.weight_enabled = True
            raise
        except asyncio.CancelledError:
            # E.g. daemon shutdown during the bring-up. Every WEIGHT OFF sent past the lock has
            # finished (see _end_bring_up_offs()), but nothing here is confirmed: never report
            # this bring-up as idle with the weight off.
            logger.error("Motor bring-up cancelled; staying in FAULT")
            self.state = "FAULT"
            if possibly_on:
                self.weight_enabled = True
            raise
        if off_error is not None and disengage_error is None:
            # A WEIGHT OFF sent during the bring-up failed. It may have been asked for because the
            # board latched on after any confirmation above, so don't report the weight off.
            logger.critical("Motor bring-up from %s: WEIGHT OFF sent meanwhile FAILED: %s", was_state, off_error)
            disengage_error = off_error
        if disengage_error is not None:
            self.state = "FAULT"  # already, unless the bring-up started idle: keep it explicit
            self.weight_enabled = True  # not confirmed off (a WEIGHT OFF meanwhile proves nothing)
            logger.critical(
                "Staying in FAULT with the weight counted as possibly on; enables are refused. "
                "WEIGHT OFF retries the disengage; Switch to Custom Mode checks again."
            )
            raise DisengageNotConfirmedError(
                "Motor board did not confirm resistance off: %s" % disengage_error
            ) from disengage_error
        if possibly_on and not checked and not self._read_only_latch_off():
            # Read-only: nothing was sent or checked, and the board's own latch doesn't read off.
            self.state = "FAULT"
            self.weight_enabled = True
            logger.critical(
                "Motor bring-up from %s (read-only: no disengage sent): the board's latch is on "
                "or unknown, so staying in FAULT with the weight counted as possibly on.",
                was_state,
            )
            raise DisengageNotConfirmedError(
                "Motor board latch not reported off (read-only: no disengage can be sent)"
            )
        self.state = "IDLE_WEIGHT_OFF"
        if possibly_on:
            self._mark_disengaged()
            if checked:
                logger.warning("Motor bring-up from %s: board reports resistance off.", was_state)
            else:
                logger.warning(
                    "Motor bring-up from %s (read-only: no disengage sent; the board's latch "
                    "reads off).",
                    was_state,
                )

    def _detect_port(self) -> str:
        """Configured serial port, else the first /dev/ttyACM* (the board re-enumerates on reset)."""
        if not os.path.exists(self._configured_port):
            candidates = sorted(glob.glob("/dev/ttyACM*"))
            if candidates:
                logger.warning(
                    "Configured port %s missing; using %s", self._configured_port, candidates[0]
                )
                return candidates[0]
        return self._configured_port

    def _make_controller(self, port: str) -> Any:
        if self._controller_factory is not None:
            return self._controller_factory(port)
        # Native swolectl integration boundary (guarded so mock/test runs without hardware pkg)
        from swolectl import Controller, SafetyPolicy

        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")
        safety_kwargs: dict[str, Any] = {
            "allow_motor_commands": bool(
                self.config.get("safety", {}).get("allow_motor_commands", True)
            ),
            "minimum_resistance_lb": self.min_weight,
            "maximum_resistance_lb": self.max_weight,
        }
        sig_params = inspect.signature(SafetyPolicy).parameters
        if "compatible_firmware_versions" in sig_params:
            safety_kwargs["compatible_firmware_versions"] = frozenset({expected_fw})
        if "allow_unverified_firmware" in sig_params:
            safety_kwargs["allow_unverified_firmware"] = True
        safety = SafetyPolicy(**safety_kwargs)
        return Controller(port=port, safety=safety)

    async def bring_up(self, disable_first: bool = False) -> bool:
        """Verify board/firmware revision and start hardware telemetry polling.

        With disable_first, returns whether the board confirmed resistance off (False only for a
        read-only daemon, which can't send the disengage); otherwise True.
        """
        if self.mock_mode:
            self.state = "IDLE_WEIGHT_OFF"
            return True
        await self._bring_up_handshake()
        confirmed = True
        if disable_first:
            # Reconnect after a link loss: the board should have dropped resistance when it reset
            # its link, but never assume it. The first motor command on a new link is a disengage.
            confirmed = await self._send_disengage_after_reconnect()
        await self._bring_up_finish()
        return confirmed

    async def _bring_up_handshake(self) -> None:
        """Board/firmware check and swolectl's bring-up (no motor command)."""
        expected_board = self.config.get("serial", {}).get(
            "expected_board", "501-0100_rev004"
        )
        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")

        # Both wait for the board's replies in a worker thread. If the bring-up is cancelled,
        # wait for that thread before the lock is released: a later bring-up on the same
        # controller must not interleave its handshake with this one (bounded by swolectl's
        # per-step timeouts).
        if hasattr(self._controller, "get_board_info") and callable(self._controller.get_board_info):
            board_info = await _finish_even_if_cancelled(
                _invoke_controller(self._controller.get_board_info)
            )
            if board_info.board != expected_board or board_info.firmware != expected_fw:
                self.state = "FAULT"
                raise RuntimeError(
                    f"Firmware mismatch: Detected {board_info.board} {board_info.firmware}"
                )

        await _finish_even_if_cancelled(_invoke_controller(self._controller.bring_up))

    async def _bring_up_finish(self, publish_idle: bool = True) -> None:
        """Frame callback, arm-sensor queries, announced-firmware check, telemetry loop.

        With publish_idle False the state is left to the caller, which publishes IDLE_WEIGHT_OFF
        only once the whole bring-up has succeeded."""
        expected_fw = self.config.get("serial", {}).get("expected_firmware", "5.2.18.0")
        if (
            self._frame_callback_ctrl is not self._controller
            and hasattr(self._controller, "add_frame_callback")
            and callable(self._controller.add_frame_callback)
        ):
            # Once per controller: re-init on the same live controller must not add it again.
            self._controller.add_frame_callback(self._on_swolectl_frame)
            self._frame_callback_ctrl = self._controller
        await self.poll_arm_sensors()

        announcement = getattr(self._controller, "last_announcement", None)
        if announcement is not None:
            detected_fw = getattr(announcement, "firmware_version", None)
            if isinstance(detected_fw, str) and detected_fw and detected_fw != expected_fw:
                self.state = "FAULT"
                raise RuntimeError(
                    f"Firmware mismatch: Detected {detected_fw} (expected {expected_fw})"
                )

        if publish_idle:
            self.state = "IDLE_WEIGHT_OFF"
        if self._loop_task is None or self._loop_task.done():
            self._loop_task = asyncio.create_task(self._hardware_telemetry_loop())

    async def poll_arm_sensors(self) -> None:
        """Query router component 9 (0x1005 / 0x1026) and component 1 so static arm height/rotation/angle sensors report immediately."""
        if self.mock_mode or self._controller is None:
            return
        if hasattr(self._controller, "send_raw") and callable(self._controller.send_raw):
            send_raw = self._controller.send_raw

            async def send(*args: Any, **kwargs: Any) -> None:
                # Each write runs in a worker thread. If the caller (a bring-up holding
                # _cmd_lock) is cancelled, wait for the write in flight to return, then stop:
                # CancelledError ends the sequence, so no further query is sent.
                await _finish_even_if_cancelled(_invoke_controller(send_raw, *args, **kwargs))

            try:
                msg_1005 = bytes.fromhex("a5 3a 00 00 66 00 01 00 02 00 01 00")
                await send(0x0000, b"", destination=1)
                await send(0x1005, msg_1005, destination=9)
                await send(0x0001, b"", destination=1)
                await asyncio.sleep(0.05)
                await send(0x0001, b"", destination=1)
                await asyncio.sleep(0.05)
                await send(0x0002, b"", destination=1)
                await send(0x0002, b"", destination=1)
                await send(0x1026, struct.pack("<H", 9), destination=9)
                await send(0x1026, struct.pack("<H", 2), destination=2)
                # Enable automatic Smart Handle / Bar discovery & link on nRF52 Bobble hub (router src=2 & dest=9)
                for ble_dest in (2, 9):
                    await send(MSG_BLE_CONTROL, bytes([1, 1, 1, 1, 1, 1]), destination=ble_dest)
            except Exception as exc:
                logger.debug("Arm sensor query skipped: %s", exc)

    def update_heartbeat(self) -> None:
        """Refresh watchdog heartbeat timestamp (monotonic clock, immune to NTP jumps)."""
        now = time.monotonic()
        self.last_heartbeat = now
        self.last_interaction = now

    async def _set_target_weight_unlocked(
        self, weight_lb: float, profile: str = "standard", modifier_pct: int = 0
    ) -> None:
        if self._link_lost and not self.mock_mode:
            # ValueError so the WebSocket/REST handlers report it instead of dropping the client.
            raise ValueError("Cannot change resistance: motor board link lost (reconnecting)")
        if profile not in VALID_PROFILES:
            raise ValueError(f"Unsupported resistance profile: {profile}")
        if profile in EXPERIMENTAL_PROFILES and not self.experimental_modes_enabled:
            raise ValueError(
                f"Experimental resistance mode '{profile}' is disabled; opt in from Admin & System settings first"
            )
        if modifier_pct < 0 or modifier_pct > 100:
            raise ValueError(f"Modifier percentage out of bounds: {modifier_pct}")
        if not math.isfinite(weight_lb):
            raise ValueError(f"Non-finite resistance requested: {weight_lb}")

        effective_mod = (
            min(60, modifier_pct)
            if (profile in ("eccentric", "smart_flex") or profile in EXPERIMENTAL_PROFILES)
            else modifier_pct
        )
        multiplier = 1.0 + (
            effective_mod / 100.0 if profile in MODIFIER_PROFILES else 0.0
        )
        total_load = weight_lb * multiplier
        if not math.isfinite(total_load) or total_load > self.max_weight or weight_lb < self.min_weight:
            raise ValueError(
                f"Requested resistance {total_load:.1f}lb exceeds safety bounds "
                f"({self.min_weight}-{self.max_weight}lb)"
            )

        previous_state = (self.target_weight_lb, self.profile_mode, self.modifier_pct)
        self.target_weight_lb = round(float(weight_lb), 1)
        self.profile_mode = profile
        self.modifier_pct = int(effective_mod if profile in MODIFIER_PROFILES else modifier_pct)
        self.last_interaction = time.monotonic()

        if self._controller and not self.mock_mode:
            try:
                if hasattr(self._controller, "configure_resistance") and callable(
                    self._controller.configure_resistance
                ):
                    try:
                        from swolectl.messages import ResistanceMode, ResistanceProfile

                        mode_map = {
                            "standard": ResistanceMode.BASIC,
                            "eccentric": ResistanceMode.ECCENTRIC,
                            "chains": ResistanceMode.CHAINS,
                            "spotter": ResistanceMode.SPOTTER,
                            "burnout": ResistanceMode.DROP_SET,
                            "smart_flex": ResistanceMode.SMART_FLEX,
                            "bell_eccentric": ResistanceMode.BELL_ECCENTRIC,
                            "reverse_chains_eccentric": ResistanceMode.REVERSE_CHAINS_ECCENTRIC,
                            "chains_eccentric": ResistanceMode.CHAINS_ECCENTRIC,
                            "quadratic_eccentric": ResistanceMode.QUADRATIC_ECCENTRIC,
                            "perturbation": ResistanceMode.PERTURBATION,
                            "reverse_chains": ResistanceMode.REVERSE_CHAINS,
                            "eccentric_reduction": ResistanceMode.ECCENTRIC_REDUCTION,
                        }
                        sw_mode = mode_map.get(self.profile_mode, ResistanceMode.BASIC)
                        intensity = float(self.modifier_pct)
                        if sw_mode is not ResistanceMode.CHAINS:
                            intensity = min(60.0, intensity)
                        profile_obj = ResistanceProfile.for_mode(
                            self.target_weight_lb,
                            sw_mode,
                            intensity_percent=intensity,
                            allow_experimental=self.experimental_modes_enabled,
                        )
                        await _finish_even_if_cancelled(
                            _invoke_controller(self._controller.configure_resistance, profile_obj)
                        )
                    except ImportError:
                        await _finish_even_if_cancelled(
                            _invoke_controller(
                                self._controller.configure_resistance, self.target_weight_lb
                            )
                        )
                elif hasattr(self._controller, "set_profile") and callable(self._controller.set_profile):
                    await _finish_even_if_cancelled(
                        _invoke_controller(
                            self._controller.set_profile,
                            weight_lb=self.target_weight_lb,
                            mode=self.profile_mode,
                            modifier_pct=self.modifier_pct,
                        )
                    )
            except Exception:
                self.target_weight_lb, self.profile_mode, self.modifier_pct = previous_state
                raise

    def _check_disengaged_for_load(self) -> None:
        """Raise MotorLoadRefused unless a ``require_disengaged`` load may go to the motor now."""
        if self._link_lost:
            raise MotorLoadRefused("LINK_LOST", "Refused: motor board link lost (reconnecting)")
        if self.weight_enabled or self._hardware_reports_engaged():
            raise MotorLoadRefused("ENGAGED", "Refused: weight is engaged")

    def _hardware_reports_engaged(self) -> bool:
        """The motor board's own enable latch (device_enabled) is on.

        It can be on while ``weight_enabled`` is False: the board engages by itself on a handle
        button it handles in firmware, until _check_uncommanded_engage disengages it after its
        grace period. A flagged load must not land on the motor in that window either.
        """
        if self.mock_mode or self._controller is None:
            return False
        telemetry = getattr(self._controller, "telemetry", None)
        return bool(getattr(telemetry, "device_enabled", False))

    async def set_target_weight(
        self,
        weight_lb: float,
        profile: str = "standard",
        modifier_pct: int = 0,
        require_disengaged: bool = False,
    ) -> None:
        """Validate safety bounds and configure target resistance profile.

        With ``require_disengaged`` the change is refused (MotorLoadRefused) if the weight is
        engaged or the motor board link is lost when it runs under the command lock, so an app
        load queued behind an enable can never change the lift in hand. Without it (the lifter's
        own adjustments) it behaves as before.
        """
        if require_disengaged:  # refuse now, don't queue behind a reconnect
            self._check_disengaged_for_load()
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise ValueError("Cannot change resistance: motor board link lost (reconnecting)")
        async with self._cmd_lock:
            if require_disengaged:
                self._check_disengaged_for_load()
            await self._set_target_weight_unlocked(weight_lb, profile, modifier_pct)

    def _board_disengage_confirmed(self) -> bool:
        """True only when resistance is confirmed disengaged (including a fresh board frame after disable)."""
        if self.weight_enabled:
            return False
        if self.mock_mode or self._controller is None:
            return True
        if self._link_lost:
            return False
        sample = getattr(self._controller, "telemetry", None)
        if getattr(sample, "device_enabled", None) is not False:
            return False
        if self._disengage_needs_confirmation:
            if sample is self._last_disable_telemetry_obj:
                return False
            self._disengage_needs_confirmation = False
        return True

    async def _enable_resistance_unlocked(self) -> None:
        if self._link_lost and not self.mock_mode:
            raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
        if self.maintenance_locked:
            raise RuntimeError("Cannot enable resistance: system update maintenance lock active")
        if self.state == "FAULT":
            raise RuntimeError("Cannot enable resistance: Motor controller in FAULT state")
        if self.state == "STOCK_MODE":
            raise RuntimeError("Cannot enable resistance while in STOCK_MODE")
        # If experimental modes were disabled while a lift was in progress (or an earlier revert
        # write failed), ensure the motor never re-engages with a stale experimental profile.
        # Never mutate the profile if weight is already engaged (e.g., repeated enable_weight).
        if (not self.experimental_modes_enabled and self.profile_mode in EXPERIMENTAL_PROFILES) or (
            self._pending_experimental_revert
        ):
            if self.weight_enabled or self._hardware_reports_engaged():
                return
            if not self._board_disengage_confirmed():
                raise RuntimeError("Cannot reset experimental profile before board disengagement is confirmed")
            await self._set_target_weight_unlocked(self.target_weight_lb, "standard", 0)
            self._pending_experimental_revert = False
        self._last_enable_cmd_ts = time.monotonic()
        if self._controller and not self.mock_mode:
            if getattr(self._controller, "configured_profile", None) is None:
                await self._set_target_weight_unlocked(
                    self.target_weight_lb, self.profile_mode, self.modifier_pct
                )
            # The telemetry loop declares link loss without _cmd_lock, so it can happen while the
            # profile write above runs in a worker thread. Don't send the enable after that.
            if self._link_lost:
                raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
            try:
                if hasattr(self._controller, "enable_resistance") and callable(
                    self._controller.enable_resistance
                ):
                    await _invoke_controller(self._controller.enable_resistance)
                elif hasattr(self._controller, "enable_power") and callable(
                    self._controller.enable_power
                ):
                    await _invoke_controller(self._controller.enable_power)
            except Exception as exc:
                if self._link_lost or self._is_link_error(exc) or self._is_short_write(exc):
                    # The write failed mid-way or the link dropped under it, so the enable may
                    # still have reached the board. Treat the weight as possibly engaged and
                    # enter FAULT, as for a failed disengage.
                    logger.critical("Hardware enable_resistance FAILED (weight may be on): %s", exc)
                    self.weight_enabled = True
                    self.state = "FAULT"
                    if not self._link_lost:
                        # The link may still work (the reader is alive): send a disengage now
                        # instead of leaving a possible engagement to the watchdog or inactivity
                        # cutoff, which fresh heartbeats and moving cables can hold off, and which
                        # the uncommanded-engage guard skips while weight_enabled is True. FAULT
                        # stays either way; weight_enabled is only cleared if the write succeeds.
                        # A lost link is left to the reconnect, which disengages first.
                        try:
                            await self._disable_resistance_unlocked()
                        except Exception as off_exc:
                            logger.critical(
                                "Fail-safe disengage after the failed enable also failed: %s",
                                off_exc,
                            )
                raise
            if self._link_lost:
                # Lost during the enable write. It may have reached the board, so count the weight
                # as possibly engaged (like a loss with weight on), but keep FAULT: the reconnect
                # disengages first and clears weight_enabled.
                self.weight_enabled = True
                raise RuntimeError(
                    "Motor board link lost during enable (reconnecting; the reconnect disengages first)"
                )
        self.weight_enabled = True
        self.state = "ACTIVE_WEIGHT_ON"
        self._last_cable_activity_ts = time.monotonic()
        self._last_activity_cable_pos = None
        self.update_heartbeat()

    async def enable_resistance(self) -> None:
        """Engage motor resistance (serialized under command lock)."""
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise RuntimeError("Cannot enable resistance: motor board link lost (reconnecting)")
        epoch = self._off_epoch
        async with self._cmd_lock:
            self._refuse_enable_after_weight_off(epoch)
            await self._enable_resistance_unlocked()

    async def _disable_resistance_unlocked(self) -> None:
        self._bar_tilt_start_time = None
        self._mock_sim.clear_bar_tilt()
        self.last_interaction = time.monotonic()
        if self._link_lost and not self.mock_mode:
            # Writes to the dead link only fail with EIO. The board drops resistance itself when
            # it stops hearing the host, and the reconnect sends a disengage before anything else.
            raise RuntimeError(
                "Motor board link lost: cannot send disengage until it reconnects "
                "(the reconnect disengages first; use the power switch if in doubt)"
            )
        if self._controller and not self.mock_mode:
            self._last_disable_telemetry_obj = getattr(self._controller, "telemetry", None)
            self._disengage_needs_confirmation = True
            try:
                if hasattr(self._controller, "disable_resistance") and callable(
                    self._controller.disable_resistance
                ):
                    await _invoke_controller(self._controller.disable_resistance)
                elif hasattr(self._controller, "disable_power") and callable(
                    self._controller.disable_power
                ):
                    await _invoke_controller(self._controller.disable_power)
            except Exception as exc:
                # Keep weight_enabled=True and enter FAULT so watchdogs keep retrying disengage
                logger.critical("Hardware disable_resistance FAILED: %s", exc)
                self.state = "FAULT"
                raise
        self.weight_enabled = False
        if self.state not in ("FAULT", "STOCK_MODE"):
            self.state = "IDLE_WEIGHT_OFF"

    async def disable_resistance(self) -> None:
        """Zero and disengage motor resistance (serialized under command lock).

        Used by WEIGHT OFF (REST, WebSocket, the emergency_stop button) and by every cutoff:
        heartbeat watchdog, bar tilt, inactivity, uncommanded engage.
        """
        if self._can_preempt_bring_up():
            # A bring-up (startup, Stock -> Custom, re-init) holds _cmd_lock on a link that can
            # still take writes. Its handshake can wait seconds for a frame, then up to
            # LINK_DISENGAGE_CONFIRM_SEC for the board to report off: don't queue behind it.
            await self._disengage_during_bring_up()
            return
        # Otherwise wait for the lock. Unlike enable/toggle/set_target, this deliberately does NOT
        # fail fast on _link_lost first. If a reconnect holds the lock, waiting lets it finish
        # (bounded by bring_up()'s per-step timeouts, 3 s each, plus LINK_DISENGAGE_CONFIRM_SEC
        # while it waits for the board to report resistance off), so a disengage during an outage
        # is then sent on the new link and confirmed instead of refused: the old link is dead and
        # the board drops resistance by itself when it stops hearing the host. If the link is
        # still down once we hold the lock, _disable_resistance_unlocked() raises.
        async with self._cmd_lock:
            await self._disable_resistance_unlocked()

    def _can_preempt_bring_up(self) -> bool:
        """True while _bring_up_link_unlocked() holds _cmd_lock and the controller can be written
        to (open, link not lost). Before swolectl has opened a fresh port there is nothing to send
        on, so WEIGHT OFF waits for the lock as before."""
        ctrl = self._controller
        return (
            self._bring_up_active
            and not self.mock_mode
            and not self._link_lost
            and ctrl is not None
            and bool(getattr(ctrl, "is_open", True))
        )

    async def _disengage_during_bring_up(self) -> None:
        """Send the disengage now, without _cmd_lock (see _can_preempt_bring_up()).

        Safe without the lock because the bring-up holds it: no enable and no controller
        replacement (reconnect, release_port) can run meanwhile; swolectl serializes the bytes of
        concurrent writes (its _write_lock), and a disengage waits for no reply, so it doesn't
        disturb the handshake. The bring-up waits for this write before releasing the lock, and
        a failure keeps it in FAULT. Bumping _off_epoch refuses enables queued before this.

        It also ends a commanded engagement that the bring-up was going to disengage itself: the
        weight was asked off, so a latch that still reads on after this is the guard's again
        (as outside a bring-up), not left to the bring-up's own disengage after the handshake.
        """
        self._off_epoch += 1
        self._bring_up_disengaging = False
        off = asyncio.ensure_future(self._disable_resistance_unlocked())
        self._bring_up_offs.append(off)
        # Shielded: if the caller gives up (e.g. a closed request), the write still completes
        # and the bring-up still waits for it and sees its result.
        await asyncio.shield(off)

    async def _end_bring_up_offs(self) -> Optional[BaseException]:
        """Stop letting WEIGHT OFF past the lock and wait for those already sent. Returns the
        first failure, if any. No await between the last check and clearing the flag, so none
        can slip in after it.

        If the bring-up is cancelled meanwhile (e.g. daemon shutdown), the writes still finish
        and are still waited for, so the caller keeps _cmd_lock until they have; then
        CancelledError is raised."""
        error: Optional[BaseException] = None
        cancelled = False
        try:
            while self._bring_up_offs:
                offs, self._bring_up_offs = self._bring_up_offs, []
                # Shielded: cancelling a plain gather would cancel the off tasks, whose executor
                # writes run on without their bookkeeping.
                gathered = asyncio.gather(*offs, return_exceptions=True)
                while True:
                    try:
                        results = await asyncio.shield(gathered)
                        break
                    except asyncio.CancelledError:
                        if gathered.cancelled():
                            raise
                        cancelled = True  # wait on; the next pass returns once they are done
                for result in results:
                    if isinstance(result, BaseException) and error is None:
                        error = result
        finally:
            self._bring_up_active = False
        if cancelled:
            if error is not None:
                self.weight_enabled = True  # a failed WEIGHT OFF: possibly on (as below)
            raise asyncio.CancelledError()
        return error

    def _refuse_enable_after_weight_off(self, epoch: int) -> None:
        """Raise if the weight was turned off after this enable was asked for, by a WEIGHT OFF
        that went past the lock during a bring-up or by the bring-up's own disengage: the enable
        was waiting for that lock, and engaging now would undo the off."""
        if self._off_epoch != epoch:
            raise RuntimeError(
                "Cannot enable resistance: the weight was turned off (WEIGHT OFF or the motor "
                "bring-up's disengage) while this enable waited; ask again"
            )

    async def set_maintenance_lock(self, locked: bool) -> dict:
        """Engage/release maintenance lock (immediately disengages weight and blocks all engagement paths)."""
        async with self._cmd_lock:
            self.maintenance_locked = bool(locked)
            if self.maintenance_locked and self.weight_enabled:
                await self._disable_resistance_unlocked()
            return {
                "maintenance_locked": self.maintenance_locked,
                "weight_enabled": self.weight_enabled,
                "state": self.state,
            }

    def _toggle_turns_off(self) -> bool:
        """A toggle turns the weight off while it is on, and in FAULT (where enables are refused
        anyway) while the board reads its latch on: a WEIGHT OFF whose write returned clears
        weight_enabled, but that is no latch reading, so a second press must not be taken for an
        engage request."""
        return self.weight_enabled or (self.state == "FAULT" and self._hardware_reports_engaged())

    async def set_experimental_modes_enabled(self, enabled: bool) -> dict:
        """Enable or disable experimental unverified Tonal V1 firmware ROM curve modes.

        When disabling while an experimental mode is selected and weight is disengaged,
        automatically reverts the active profile back to ``standard``. If weight is engaged
        or the revert write fails, marks ``_pending_experimental_revert`` so the next enable
        must successfully configure ``standard`` before engaging.
        """
        async with self._cmd_lock:
            self.experimental_modes_enabled = bool(enabled)
            if self.experimental_modes_enabled:
                if self.profile_mode in EXPERIMENTAL_PROFILES:
                    self._pending_experimental_revert = False
            else:
                configured = getattr(self._controller, "configured_profile", None)
                configured_is_exp = bool(
                    configured is not None and (getattr(configured, "flags", 0) & 0x1F) in {1, 2, 3, 5, 6, 7, 8}
                )
                if self.profile_mode in EXPERIMENTAL_PROFILES or configured_is_exp:
                    self._pending_experimental_revert = True
                    if self._board_disengage_confirmed():
                        await self._set_target_weight_unlocked(self.target_weight_lb, "standard", 0)
                        self._pending_experimental_revert = False
            return {
                "status": "ok",
                "experimental_modes_enabled": self.experimental_modes_enabled,
                "profile_mode": self.profile_mode,
            }

    async def toggle_resistance(self, from_button: bool = False) -> bool:
        """Toggle weight ON/OFF and return resulting enabled state.

        ``from_button`` marks a Smart Handle / Bar button press. Such a press is refused
        (ButtonEngageRefused) if it would engage while an app's declared expected attachment
        differs from the active one; checked again under the command lock, so a declaration that
        lands while the press waits for the lock still holds it. Turning the weight off is never
        refused. Without a declaration (or without ``from_button``) it behaves as before.
        """
        if self._link_lost and not self.mock_mode:  # refuse now, don't queue behind a reconnect
            raise RuntimeError("Cannot toggle resistance: motor board link lost (reconnecting)")
        if self._toggle_turns_off() and self._can_preempt_bring_up():
            # A toggle that turns the weight off is a WEIGHT OFF: don't queue it behind the
            # bring-up, where it would find the weight already off and engage it instead.
            await self._disengage_during_bring_up()
            return self.weight_enabled
        if from_button and not self._toggle_turns_off():
            self._check_button_engage_allowed()
        epoch = self._off_epoch
        async with self._cmd_lock:
            if self._toggle_turns_off():
                await self._disable_resistance_unlocked()
            else:
                if from_button:
                    self._check_button_engage_allowed()
                self._refuse_enable_after_weight_off(epoch)
                await self._enable_resistance_unlocked()
            return self.weight_enabled

    async def set_accessory(self, accessory: str, require_disengaged: bool = False) -> None:
        """Set the selected accessory (HANDLES, BAR, ROPE, ANKLE_STRAPS, BODYWEIGHT).

        Changing the attachment while resistance is on turns resistance off first, so a switch
        away from BAR can't drop the bar-tilt cutout mid-set. Re-selecting the current
        attachment changes nothing.

        With ``require_disengaged`` it is instead refused (MotorLoadRefused) while the weight is
        engaged or the motor board link is lost, checked under the command lock: an app load
        neither changes the attachment nor ends the lifter's set.
        """
        normalized = accessory.upper().strip()
        if normalized not in VALID_ACCESSORIES:
            raise ValueError(f"Unsupported accessory: {accessory}")
        if require_disengaged:  # refuse now, don't queue behind a reconnect
            self._check_disengaged_for_load()
        async with self._cmd_lock:
            if require_disengaged:
                self._check_disengaged_for_load()
            if normalized != self.active_accessory and self.weight_enabled:
                logger.info(
                    "Accessory change %s -> %s: disengaging resistance first",
                    self.active_accessory,
                    normalized,
                )
                await self._disable_resistance_unlocked()
            self.active_accessory = normalized
            if normalized != "BAR":
                self._bar_tilt_start_time = None

    def _check_button_engage_allowed(self) -> None:
        """Raise ButtonEngageRefused while a declared expected attachment isn't the active one."""
        expected = self.expected_accessory
        if expected is not None and expected != self.active_accessory:
            raise ButtonEngageRefused(expected, self.active_accessory)

    async def set_expected_accessory(self, accessory: Optional[str]) -> dict:
        """Declare the attachment of the step an app shows (None clears the declaration).

        Opt-in: until an app declares one, button presses engage as before. Applied at once,
        before waiting for the command lock, so a button press that queued behind an in-flight
        command is held by it too. Changes no weight, mode or attachment, so it is never refused
        for an engaged weight. Returns, under the command lock (after any command that was
        already running, such as a button engage), the state the app needs to know whether its
        declaration came in time: if ``weight_enabled`` is True the weight went on before it.
        ``persisted`` says whether it was kept for after a daemon restart: True, False (the save
        failed; it still holds until the daemon restarts), or None when no file is configured.
        It describes the declaration the reply shows, which is the caller's own unless another
        declaration landed while this one waited for the lock: then ``superseded`` is True and
        ``expected_accessory`` / ``persisted`` describe the newer declaration.
        """
        if accessory is None:
            normalized: Optional[str] = None
        else:
            normalized = str(accessory).upper().strip()
            if normalized not in VALID_ACCESSORIES:
                raise ValueError(f"Unsupported accessory: {accessory}")
        if normalized != self.expected_accessory:
            logger.info(
                "Expected attachment %s -> %s (active %s)",
                self.expected_accessory,
                normalized,
                self.active_accessory,
            )
        self._expected_seq += 1
        seq = self._expected_seq
        self.expected_accessory = normalized
        # No await between setting the declaration and its save result, so they stay paired.
        self._expected_persisted = self._save_expected_accessory()
        async with self._cmd_lock:
            state = self.accessory_expectation_state()
            state["superseded"] = seq != self._expected_seq
        return state

    def _load_expected_accessory(self) -> Optional[str]:
        """The declaration kept from before a daemon restart, if any.

        After a restart active_accessory is a HANDLES guess, not what the app last sent. A kept
        declaration that differs keeps button engages held until the app's set_accessory confirms
        it. A file that can't be read or names no known attachment holds them too (as BAR's
        safety depends on it), until the app declares again.
        """
        path = self._expected_accessory_path
        if path is None:
            return None
        try:
            # No exists() check first: on Python 3.8 it raises (PermissionError) for a parent
            # directory the daemon can't enter, which would abort construction.
            raw = json.loads(path.read_text(encoding="utf-8")).get("expected_accessory")
        except FileNotFoundError:
            return None
        except Exception as exc:
            logger.warning("Unreadable expected attachment %s (%s): holding button engages", path, exc)
            return UNKNOWN_ACCESSORY
        if raw is None:
            return None
        normalized = str(raw).upper().strip()
        if normalized not in VALID_ACCESSORIES:
            logger.warning("Unknown expected attachment %r in %s: holding button engages", raw, path)
            return UNKNOWN_ACCESSORY
        logger.info("Kept expected attachment %s (active %s)", normalized, self.active_accessory)
        return normalized

    def _save_expected_accessory(self) -> Optional[bool]:
        """Keep the declaration for after a restart: True if kept (or the file removed on a
        clear), False if that failed, None when no file is configured (``--mock``)."""
        path = self._expected_accessory_path
        if path is None:
            return None
        try:
            if self.expected_accessory is None:
                try:
                    path.unlink()
                except FileNotFoundError:
                    pass
            else:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(
                    json.dumps({"expected_accessory": self.expected_accessory}), encoding="utf-8"
                )
        except Exception as exc:
            # The in-memory declaration still holds; only a daemon restart would lose it (or, for
            # a failed clear, keep holding the old one). The reply reports it (persisted: false).
            logger.warning("Could not save expected attachment to %s: %s", path, exc)
            return False
        return True

    def accessory_expectation_state(self) -> dict:
        expected = self.expected_accessory
        return {
            "expected_accessory": expected,
            "active_accessory": self.active_accessory,
            "button_engage_held": expected is not None and expected != self.active_accessory,
            "weight_enabled": self.weight_enabled,
            "persisted": self._expected_persisted,
        }

    def set_arm_positions(
        self,
        height_left: int,
        height_right: int,
        rot_left: int,
        rot_right: int,
        angle_left: int,
        angle_right: int,
    ) -> None:
        """Update simulated arm positions (0x1020, 0x1021, 0x1025) in mock mode."""
        self._mock_sim.set_arm_positions(
            height_left=height_left,
            height_right=height_right,
            rot_left=rot_left,
            rot_right=rot_right,
            angle_left=angle_left,
            angle_right=angle_right,
        )

    def reset_reps(self) -> None:
        """Reset current set rep counter to zero."""
        self.rep_count = 0
        self._mock_sim.reset_cycle()

    def get_calibration_status(self) -> dict:
        """Return cable zero-offset and hardware board calibration diagnostics."""
        return {
            "state": self.state,
            "mock_mode": self.mock_mode,
            "port": self.port,
            "expected_board": self.config.get("serial", {}).get("expected_board", "501-0100_rev004"),
            "expected_firmware": self.config.get("serial", {}).get("expected_firmware", "5.2.18.0"),
            "zero_offsets": dict(self.cable_zero_offsets),
            "last_calibrated_at": self.last_calibrated_at,
            "bar_tilt_threshold_delta": self.bar_tilt_threshold,
            "bar_tilt_dwell_ms": int(self.bar_tilt_dwell_ms),
            "raw_arm_sensors": self.get_raw_arm_sensors(),
        }

    def get_raw_arm_sensors(self) -> dict:
        """Return raw decoded 0x1020/0x1021/0x1025 sensor attributes from swolectl.Controller for diagnostics."""
        ctrl = self._controller
        if ctrl is None:
            return {"connected": False}
        cart = getattr(ctrl, "cart_position", None)
        col = getattr(ctrl, "column_rotation", None)
        arms = getattr(ctrl, "arm_positions", None) or {}
        return {
            "connected": True,
            "connected_ble_accessories": list(self._connected_ble_accessories.values()),
            "recent_aux_frames": list(self._recent_aux_frames),
            "raw_0x1021_hex": self._raw_column_rotation_bytes.hex() if self._raw_column_rotation_bytes else None,
            "cart_position": (
                {"left": int(cart.left), "right": int(cart.right)}
                if cart is not None
                else None
            ),
            "column_rotation": (
                {
                    "left_position": int(col.left_position),
                    "left_unlocked": bool(col.left_unlocked),
                    "right_position": int(col.right_position),
                    "right_unlocked": bool(col.right_unlocked),
                }
                if col is not None
                else None
            ),
            "arm_positions": {
                side: {
                    "telescope_position": int(getattr(arm, "telescope_position", 0)),
                    "rotation_position": int(getattr(arm, "rotation_position", 0)),
                    "side": int(getattr(arm, "side", 0)),
                    "is_rotation_locked": bool(getattr(arm, "is_rotation_locked", False)),
                    "is_rotation_and_telescope_locked": bool(
                        getattr(arm, "is_rotation_and_telescope_locked", False)
                    ),
                    "raw_flags": hex(int(getattr(arm, "raw_flags", 0))),
                }
                for side, arm in arms.items()
                if arm is not None
            },
        }

    def zero_cable_offsets(self) -> dict:
        """Capture current resting cable encoder positions as zero offsets (must be weight-off)."""
        if self.weight_enabled:
            raise RuntimeError("Cannot zero cable calibration while weight is engaged")
        motor_t = getattr(self._controller, "telemetry", None) if self._controller is not None else None
        if motor_t is not None and not self.mock_mode:
            self.cable_zero_offsets = {
                "left": round(float(getattr(motor_t, "left_cable_position", 0.0)), 1),
                "right": round(float(getattr(motor_t, "right_cable_position", 0.0)), 1),
            }
        else:
            self.cable_zero_offsets = {"left": 0.0, "right": 0.0}
        self.last_calibrated_at = time.time()
        self._mock_sim.reset_cycle()
        return self.get_calibration_status()

    def trigger_bar_tilt(self, delta: float = 45.0, duration_sec: float = 0.6) -> None:
        """Inject simulated bar tilt offset in mock mode."""
        self._mock_sim.inject_bar_tilt(delta=delta, duration_sec=duration_sec)

    def register_telemetry_callback(self, cb: Callable[[dict], Any]) -> None:
        """Register callback invoked on telemetry and safety events."""
        self._telemetry_callbacks.append(cb)

    def _emit_event(self, payload: dict) -> None:
        for cb in list(self._telemetry_callbacks):
            try:
                cb(payload)
            except Exception as exc:
                logger.error("Telemetry callback error: %s", exc)

    async def _check_bar_tilt_safety(self, left_pos: float, right_pos: float) -> bool:
        """Phase 1.5 Bar Tilt Safety Cutout ('Auto-Unrack').

        Disables resistance if left and right cables diverge beyond threshold
        for at least `bar_tilt_dwell_ms` while using the Smart Bar.
        Returns True if cutout triggered.
        """
        if (
            not self.bar_tilt_enabled
            or not self.weight_enabled
            or self.active_accessory != "BAR"
            or self._read_only_link()
        ):
            self._bar_tilt_start_time = None
            return False

        delta = abs(left_pos - right_pos)
        if delta > self.bar_tilt_threshold:
            now = time.monotonic()
            if self._bar_tilt_start_time is None:
                self._bar_tilt_start_time = now
            elif (now - self._bar_tilt_start_time) * 1000.0 >= self.bar_tilt_dwell_ms:
                logger.warning("Bar Tilt Cutout Triggered! Cable delta=%.1f", delta)
                await self.disable_resistance()
                self._bar_tilt_start_time = None
                event = {
                    "type": "safety_event",
                    "reason": "BAR_TILT_CUTOUT",
                    "delta": round(delta, 1),
                    "timestamp": time.time(),
                }
                self._emit_event(event)
                return True
        else:
            self._bar_tilt_start_time = None
        return False

    async def _check_watchdog(self) -> bool:
        """Emergency disable resistance if client heartbeat expired (monotonic clock)."""
        now = time.monotonic()
        if now - self.last_heartbeat > self.watchdog_timeout_sec:
            if self.weight_enabled and not self._read_only_link():
                logger.warning("Heartbeat missed! Emergency disabling resistance.")
                await self.disable_resistance()
                self._emit_event(
                    {
                        "type": "safety_event",
                        "reason": "WATCHDOG_HEARTBEAT_TIMEOUT",
                        "timestamp": time.time(),
                    }
                )
                return True
        return False

    async def _check_inactivity_safety(
        self, left_pos: float, right_pos: float, left_vel: float, right_vel: float
    ) -> bool:
        """Auto-disengage resistance if cables remain stationary for `inactivity_cutoff_sec` (default 45s)."""
        now = time.monotonic()
        if not self.weight_enabled or self.inactivity_cutoff_sec <= 0 or self._read_only_link():
            self._last_cable_activity_ts = now
            self._last_activity_cable_pos = None
            return False

        if self._last_activity_cable_pos is None:
            self._last_activity_cable_pos = (left_pos, right_pos)
            self._last_cable_activity_ts = now
            return False

        moved = (
            abs(left_pos - self._last_activity_cable_pos[0]) >= 2.0
            or abs(right_pos - self._last_activity_cable_pos[1]) >= 2.0
            or abs(left_vel) >= 2.0
            or abs(right_vel) >= 2.0
        )
        if moved:
            self._last_activity_cable_pos = (left_pos, right_pos)
            self._last_cable_activity_ts = now
            return False

        if now - self._last_cable_activity_ts >= self.inactivity_cutoff_sec:
            logger.warning(
                "Inactivity Auto-Cutoff triggered after %.1fs with no cable movement!",
                self.inactivity_cutoff_sec,
            )
            await self.disable_resistance()
            self._last_activity_cable_pos = None
            self._emit_event(
                {
                    "type": "safety_event",
                    "reason": "INACTIVITY_AUTO_CUTOFF",
                    "timeout_sec": self.inactivity_cutoff_sec,
                    "timestamp": time.time(),
                }
            )
            return True
        return False

    def _controller_link_dead(self) -> bool:
        """True when swolectl's serial reader thread has died (it exits on a read error, e.g. the
        board's USB link reset) while the port is still nominally open."""
        ctrl = self._controller
        if ctrl is None or self.mock_mode:
            return False
        thread = getattr(ctrl, "_thread", None)
        return (
            isinstance(thread, threading.Thread)
            and not thread.is_alive()
            and bool(getattr(ctrl, "is_open", False))
        )

    @staticmethod
    def _is_link_error(exc: BaseException) -> bool:
        # pyserial's SerialException subclasses OSError ("write failed: [Errno 5] I/O error").
        return isinstance(exc, OSError) and not isinstance(exc, TimeoutError)

    @staticmethod
    def _is_short_write(exc: BaseException) -> bool:
        # swolectl's _send() raises ControllerError("short write: n/m") after part of a frame was
        # written. Its other ControllerErrors (not open, SafetyError) are raised before any byte
        # is sent, so match this one by its message, by class name to avoid importing swolectl.
        return type(exc).__name__ == "ControllerError" and str(exc).startswith("short write")

    async def _on_link_lost(self, detail: str) -> None:
        if self._link_lost:
            return
        self._link_lost = True
        self._last_reconnect_attempt = 0.0
        self.state = "FAULT"
        logger.critical(
            "Motor board serial link LOST (%s). Board telemetry is no longer live; reconnecting. "
            "The board drops resistance when it stops hearing the host.",
            detail,
        )
        self._emit_event(
            {
                "type": "safety_event",
                "reason": "MOTOR_LINK_LOST",
                "detail": detail,
                "timestamp": time.time(),
            }
        )

    def _link_lost_frame(self) -> TelemetryFrame:
        """Telemetry while the link is down: never repeat the last (stale) weight-on/load values."""
        return TelemetryFrame(
            type="telemetry",
            mode="CUSTOM",
            weight_enabled=False,
            target_weight_lb=self.target_weight_lb,
            applied_resistance_lb=0.0,
            profile_mode=self.profile_mode,
            modifier_pct=self.modifier_pct,
            rep_count=self.rep_count,
            accessory=self.active_accessory,
            arm_positions=self._hardware_arm_positions,
            link_lost=True,
        )

    def _latch_tap_for(self, ctrl: Any) -> Optional[_LatchSampleTap]:
        """The frame tap for this controller, registered once per controller. None if the
        controller can't call back per frame (then the confirmation polls `telemetry`)."""
        tap = self._latch_tap
        if tap is not None and tap._controller is ctrl:
            return tap
        add = getattr(ctrl, "add_frame_callback", None)
        if not callable(add):
            return None
        tap = _LatchSampleTap(ctrl)
        add(tap.on_frame)
        self._latch_tap = tap
        return tap

    async def _send_disengage_after_reconnect(self) -> bool:
        """Send a disengage and wait for the board to confirm it (raises if it doesn't).

        Returns False, without raising, only for a read-only daemon whose disengage swolectl
        refused: nothing was sent and nothing was checked, which is not "confirmed off" (see
        _read_only_latch_off()). True when the board confirmed resistance off.
        """
        ctrl = self._controller
        tap = self._latch_tap_for(ctrl)
        try:
            # The write runs in a worker thread: if the caller is cancelled, keep its lock until
            # the write has returned. The confirmation wait below stays cancellable.
            if hasattr(ctrl, "disable_resistance") and callable(ctrl.disable_resistance):
                await _finish_even_if_cancelled(_invoke_controller(ctrl.disable_resistance))
            elif hasattr(ctrl, "disable_power") and callable(ctrl.disable_power):
                await _finish_even_if_cancelled(_invoke_controller(ctrl.disable_power))
        except Exception as exc:
            if self._motor_commands_allowed():
                raise
            # Read-only daemon: swolectl's SafetyPolicy refuses disable too; nothing to send.
            logger.warning("Read-only: no disengage sent (%s)", exc)
            return False
        # A completed write is not proof the board applied it. Wait for its own feedback, from
        # samples received after the write returned: one that arrived while it was pending
        # says nothing about it.
        after_write = getattr(ctrl, "telemetry", None)
        if tap is not None:
            tap.start()
        try:
            await self._wait_for_board_resistance_off(ctrl, after_write, tap)
        finally:
            if tap is not None:
                tap.stop()
        return True

    def _motor_commands_allowed(self) -> bool:
        return bool(self.config.get("safety", {}).get("allow_motor_commands", True))

    def _read_only_link(self) -> bool:
        """A hardware link on which swolectl's SafetyPolicy refuses every motor command, disable
        included. The automatic cutoffs (watchdog, bar tilt, inactivity) send nothing there: their
        disable would only raise, every telemetry tick, and stop the frames from being published.
        FAULT and weight_enabled ("possibly on") are left as they are."""
        return not self.mock_mode and not self._motor_commands_allowed()

    def _read_only_latch_off(self) -> bool:
        """True only if the board's own enable latch reads off in its newest telemetry sample. On,
        or no sample yet, is not reported as off. Used after a read-only bring-up or reconnect (no
        disengage could be sent), and before a bring-up decides it needn't send one."""
        sample = getattr(self._controller, "telemetry", None)
        return getattr(sample, "device_enabled", None) is False

    def _mark_disengaged(self) -> None:
        """After bring_up(disable_first=True) succeeded: weight off, safety timers restarted."""
        self.weight_enabled = False
        self._disengage_needs_confirmation = False
        self._bar_tilt_start_time = None
        self._last_cable_activity_ts = time.monotonic()
        self._last_activity_cable_pos = None
        self._prev_cable_pos = None
    async def _wait_for_board_resistance_off(
        self, ctrl: Any, before: Any, tap: Optional[_LatchSampleTap] = None
    ) -> None:
        """Wait until the board's enable latch (device_enabled, read from its 0x1024 status word)
        reads off in every telemetry sample received after the disengage write for
        LINK_DISENGAGE_SETTLE_SEC, and in at least LINK_DISENGAGE_SETTLE_SAMPLES of them. A sample
        with the latch on (or unknown) restarts the window. Gives up after
        LINK_DISENGAGE_CONFIRM_SEC.

        With a frame tap, every motor telemetry frame is seen, including the ones decoded together
        from one read. Until the tap delivers a frame (or without one), `ctrl.telemetry` is polled:
        swolectl decodes a new MotorTelemetry object per frame, so a different object means a newer
        frame.

        The window is only accepted on a fresh off sample, and it is measured between the receipt
        times of the samples themselves (the tap stamps each frame as it arrives), so off samples
        drained late after an event-loop stall cannot stretch it. If telemetry stops, the deadline
        is reached and the reconnect retries: silence is no proof the latch stayed off."""
        deadline = time.monotonic() + LINK_DISENGAGE_CONFIRM_SEC
        last = before
        off_since = None  # receipt time of the first sample in the current run of off samples
        off_samples = 0
        tap_live = False  # the tap has delivered a frame: from then on it is the only source
        while True:
            now = time.monotonic()
            polled = []
            sample = getattr(ctrl, "telemetry", None)
            if sample is not None and sample is not last:
                last = sample
                # No receipt time without the tap: the poll time is the closest bound we have.
                polled = [(now, getattr(sample, "device_enabled", None))]
            # The baseline (`before`, read right after the write) says nothing about the write.
            # swolectl stores a frame before it calls the tap, so the baseline's own callback can
            # still arrive after the capture started: drop it.
            tapped = (
                [(t, latch) for t, latch, s in tap.drain() if before is None or s is not before]
                if tap is not None
                else []
            )
            if tapped and not tap_live:
                tap_live = True
                # The frames polled so far can come again in this first tapped batch (swolectl
                # stores a frame in `telemetry` before it calls the tap). Start the run over from
                # the tap's frames so no frame is counted twice.
                off_since = None
                off_samples = 0
            # swolectl calls the tap right after storing the frame in `telemetry`, so on real
            # hardware the tap delivers the same frames polling sees, and more. A controller that
            # offers add_frame_callback but never calls it still gets the polled samples.
            latches = tapped if tap_live else polled
            for received_at, latch in latches:
                if latch is False:
                    if off_since is None:
                        off_since = received_at
                    off_samples += 1
                else:
                    off_since = None
                    off_samples = 0
            if (
                latches
                and off_since is not None
                and off_samples >= LINK_DISENGAGE_SETTLE_SAMPLES
                and latches[-1][0] - off_since >= LINK_DISENGAGE_SETTLE_SEC
            ):
                return
            if now >= deadline:
                raise RuntimeError(
                    "motor board did not report resistance off within %.1f s of the disengage"
                    % LINK_DISENGAGE_CONFIRM_SEC
                )
            await asyncio.sleep(0.02)

    async def _try_reconnect(self) -> bool:
        """Close the dead controller, reopen the (re-enumerated) port, disengage first."""
        async with self._cmd_lock:
            if not self._link_lost:
                return True  # another caller (initialize() or the loop) reconnected while we waited
            old, self._controller = self._controller, None
            if old is not None and hasattr(old, "close"):
                try:
                    await _invoke_controller(old.close)
                except Exception as exc:
                    logger.warning("Closing dead motor link failed (ignored): %s", exc)
            port = self._detect_port()
            try:
                self._controller = self._make_controller(port)
                self.port = port
                confirmed = await self.bring_up(disable_first=True)
                if self._controller_link_dead():
                    # poll_arm_sensors() swallows write errors, so check the new reader directly.
                    raise RuntimeError("serial reader stopped during reconnect bring-up")
            except Exception as exc:
                logger.warning("Motor link reconnect on %s failed: %s", port, exc)
                failed, self._controller = self._controller, None
                if failed is not None and hasattr(failed, "close"):
                    try:
                        await _invoke_controller(failed.close)
                    except Exception:
                        pass
                self.state = "FAULT"
                return False
            self._link_lost = False
            self._link_io_errors = 0
            self._mark_disengaged()
            if not confirmed and not self._read_only_latch_off():
                # Read-only: no disengage was sent, and the board's own latch doesn't read off.
                # Keep the link (retrying it would change nothing) but don't report the weight off.
                self.weight_enabled = True
                self.state = "FAULT"
        # With motor commands allowed, bring_up(disable_first=True) only returns once the board
        # reported resistance off. A read-only daemon cannot send a disengage, so don't claim one.
        disengaged = confirmed
        if disengaged:
            logger.warning("Motor board link restored on %s; board reports resistance off.", port)
        elif self.state == "FAULT":
            logger.critical(
                "Motor board link restored on %s (read-only: no disengage sent); the board's latch "
                "is on or unknown, so staying in FAULT.",
                port,
            )
        else:
            logger.warning("Motor board link restored on %s (read-only: no disengage sent).", port)
        self._emit_event(
            {
                "type": "motor_link",
                "status": "restored",
                "port": port,
                "disengaged": disengaged,
                "timestamp": time.time(),
            }
        )
        return True

    async def _link_recovery_step(self) -> None:
        self._emit_event(self._link_lost_frame().model_dump())
        now = time.monotonic()
        if now - self._last_reconnect_attempt >= LINK_RECONNECT_INTERVAL_SEC:
            self._last_reconnect_attempt = now
            await self._try_reconnect()

    UNCOMMANDED_LATCH_GRACE_SEC = 0.5
    ENABLE_CMD_SETTLE_SEC = 1.5

    async def _check_uncommanded_engage(self, hw_enabled: bool) -> bool:
        """Disengage if the motor board reports resistance on that the daemon did not command.

        weight_enabled only means a commanded engagement outside FAULT. In FAULT enables are
        refused, and weight_enabled True only means "possibly on" (a disengage or enable write
        failed, or a bring-up could not confirm off), so a latch that reads on there is not
        commanded either: the guard retries the disengage at its bounded rate. FAULT stays.
        """
        now = time.monotonic()
        commanded_on = self.weight_enabled and self.state != "FAULT"
        if (
            not hw_enabled
            or commanded_on
            or self.mock_mode
            or self.state == "STOCK_MODE"
            # A bring-up that ends a commanded engagement (a re-init from ACTIVE_WEIGHT_ON) reads
            # FAULT and sends its own disengage, which it confirms: until that is done, the latch
            # it is turning off is not uncommanded. Any other time, including the rest of that
            # bring-up and a bring-up that finds a latch on that nobody commanded, the guard
            # watches the latch.
            or self._bring_up_disengaging
        ):
            self._uncommanded_latch_since = None
            return False
        if now - self._last_enable_cmd_ts < self.ENABLE_CMD_SETTLE_SEC:
            return False
        if self._uncommanded_latch_since is None:
            self._uncommanded_latch_since = now
            return False
        if now - self._uncommanded_latch_since < self.UNCOMMANDED_LATCH_GRACE_SEC:
            return False
        if now - self._last_uncommanded_alert_ts < 2.0:
            return False
        self._last_uncommanded_alert_ts = now
        if self.state == "FAULT":
            logger.critical(
                "Motor board still reports resistance ENGAGED in FAULT. Retrying the disengage."
            )
        else:
            logger.critical(
                "Motor board reports resistance ENGAGED that the daemon did not command "
                "(e.g. a handle button handled by firmware). Disengaging."
            )
        self._emit_event(
            {
                "type": "safety_event",
                "reason": "UNCOMMANDED_HARDWARE_ENGAGE",
                "timestamp": time.time(),
            }
        )
        try:
            await self.disable_resistance()
        except Exception as exc:
            logger.critical("Could not disengage uncommanded resistance: %s", exc)
        return True

    async def _hardware_telemetry_loop(self) -> None:
        while True:
            try:
                if self._link_lost:
                    await self._link_recovery_step()
                    await asyncio.sleep(0.2)
                    continue
                if self._controller_link_dead():
                    await self._on_link_lost("serial reader stopped (device disconnected?)")
                    continue

                await self._check_watchdog()

                if hasattr(self._controller, "read_telemetry_frame") and callable(
                    self._controller.read_telemetry_frame
                ):
                    raw = await _invoke_controller(self._controller.read_telemetry_frame)
                    frame = self._parse_hardware_frame(raw)
                else:
                    frame = self._build_frame_from_swolectl()

                await self._check_uncommanded_engage(bool(frame.weight_enabled))
                await self._check_bar_tilt_safety(
                    frame.left_cable.position, frame.right_cable.position
                )
                await self._check_inactivity_safety(
                    frame.left_cable.position,
                    frame.right_cable.position,
                    frame.left_cable.velocity,
                    frame.right_cable.velocity,
                )
                self._emit_event(frame.model_dump())
                self._link_io_errors = 0
                await asyncio.sleep(0.033)  # ~30Hz
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.error("Error in hardware telemetry loop: %s", exc)
                if self._is_link_error(exc):
                    self._link_io_errors += 1
                    if self._link_io_errors >= LINK_LOST_IO_ERRORS:
                        await self._on_link_lost(str(exc))
                await asyncio.sleep(0.1)

    def _build_frame_from_swolectl(self) -> TelemetryFrame:
        """Build a unified 30Hz TelemetryFrame from live swolectl.Controller state."""
        ctrl = self._controller
        arm_positions = self._read_swolectl_arm_positions()
        motor_t = getattr(ctrl, "telemetry", None) if ctrl is not None else None
        if motor_t is not None:
            left_pos = round(
                float(getattr(motor_t, "left_cable_position", 0.0))
                - self.cable_zero_offsets["left"],
                1,
            )
            right_pos = round(
                float(getattr(motor_t, "right_cable_position", 0.0))
                - self.cable_zero_offsets["right"],
                1,
            )
            left_vel = round(float(getattr(motor_t, "left_cable_speed", 0.0)), 1)
            right_vel = round(float(getattr(motor_t, "right_cable_speed", 0.0)), 1)
            now_mono = time.monotonic()
            if self._prev_cable_pos is not None and self._prev_cable_ts > 0.0:
                dt = now_mono - self._prev_cable_ts
                if 0.015 <= dt <= 0.5:
                    delta_l = abs(left_pos - self._prev_cable_pos[0])
                    delta_r = abs(right_pos - self._prev_cable_pos[1])
                    # Deadzone (>= 0.4) + conservative scale so micro-jitter never spikes VBT
                    raw_dl = (delta_l / dt) * 0.5 if delta_l >= 0.4 else 0.0
                    raw_dr = (delta_r / dt) * 0.5 if delta_r >= 0.4 else 0.0
                    sm_l = 0.18 * raw_dl + 0.82 * self._smoothed_cable_vel[0]
                    sm_r = 0.18 * raw_dr + 0.82 * self._smoothed_cable_vel[1]
                    if sm_l < 1.0:
                        sm_l = 0.0
                    if sm_r < 1.0:
                        sm_r = 0.0
                    self._smoothed_cable_vel = (sm_l, sm_r)
                    if abs(left_vel) < 0.1 and sm_l >= 1.5:
                        left_vel = round(sm_l, 1)
                    if abs(right_vel) < 0.1 and sm_r >= 1.5:
                        right_vel = round(sm_r, 1)
            self._prev_cable_pos = (left_pos, right_pos)
            self._prev_cable_ts = now_mono
            applied = round(
                float(
                    getattr(
                        motor_t,
                        "applied_resistance_lb",
                        getattr(motor_t, "total_weight_lb", 0.0),
                    )
                ),
                1,
            )
            reps = int(getattr(motor_t, "rep_count", self.rep_count))
            self.rep_count = reps
            hw_enabled = bool(getattr(motor_t, "device_enabled", self.weight_enabled))
            return TelemetryFrame(
                type="telemetry",
                mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
                weight_enabled=hw_enabled,
                target_weight_lb=self.target_weight_lb,
                applied_resistance_lb=applied if hw_enabled else 0.0,
                profile_mode=self.profile_mode,
                modifier_pct=self.modifier_pct,
                rep_count=reps,
                accessory=self.active_accessory,
                left_cable=CableState(
                    position=left_pos,
                    velocity=left_vel,
                    load_lb=round(applied / 2.0, 1) if hw_enabled else 0.0,
                ),
                right_cable=CableState(
                    position=right_pos,
                    velocity=right_vel,
                    load_lb=round(applied / 2.0, 1) if hw_enabled else 0.0,
                ),
                arm_positions=arm_positions,
            )
        return TelemetryFrame(
            type="telemetry",
            mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
            weight_enabled=self.weight_enabled,
            target_weight_lb=self.target_weight_lb,
            profile_mode=self.profile_mode,
            modifier_pct=self.modifier_pct,
            rep_count=self.rep_count,
            accessory=self.active_accessory,
            arm_positions=arm_positions,
        )

    async def _mock_telemetry_loop(self) -> None:
        try:
            while True:
                await asyncio.sleep(0.033)
                await self._check_watchdog()

                (
                    left_pos,
                    right_pos,
                    left_vel,
                    right_vel,
                    applied,
                    rep_done,
                ) = self._mock_sim.step(
                    dt=0.033,
                    weight_enabled=self.weight_enabled,
                    target_weight_lb=self.target_weight_lb,
                    profile_mode=self.profile_mode,
                    modifier_pct=self.modifier_pct,
                    current_rep_count=self.rep_count,
                )
                if rep_done:
                    self.rep_count += 1

                await self._check_bar_tilt_safety(left_pos, right_pos)
                await self._check_inactivity_safety(left_pos, right_pos, left_vel, right_vel)

                frame = TelemetryFrame(
                    type="telemetry",
                    mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
                    weight_enabled=self.weight_enabled,
                    target_weight_lb=self.target_weight_lb,
                    applied_resistance_lb=applied if self.weight_enabled else 0.0,
                    profile_mode=self.profile_mode,
                    modifier_pct=self.modifier_pct,
                    rep_count=self.rep_count,
                    accessory=self.active_accessory,
                    left_cable=CableState(
                        position=left_pos,
                        velocity=left_vel,
                        load_lb=round(applied / 2.0, 1) if self.weight_enabled else 0.0,
                    ),
                    right_cable=CableState(
                        position=right_pos,
                        velocity=right_vel,
                        load_lb=round(applied / 2.0, 1) if self.weight_enabled else 0.0,
                    ),
                    arm_positions=ArmPositions(**self._mock_sim.arm_positions),
                )
                self._emit_event(frame.model_dump())
        except asyncio.CancelledError:
            logger.info("Mock telemetry loop stopped.")

    def _parse_hardware_frame(self, raw: Union[bytes, dict]) -> TelemetryFrame:
        """Decode raw 0x1024/0x1020/0x1021/0x1025 telemetry payload into TelemetryFrame."""
        if isinstance(raw, dict):
            return TelemetryFrame(**raw)
        if isinstance(raw, (bytes, bytearray)) and len(raw) >= 24:
            # Standard packed little-endian telemetry struct (left_pos, right_pos, left_vel, right_vel, load, reps)
            left_pos, right_pos, left_vel, right_vel, applied, reps = struct.unpack(
                "<fffffI", raw[:24]
            )
            return TelemetryFrame(
                type="telemetry",
                mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
                weight_enabled=self.weight_enabled,
                target_weight_lb=self.target_weight_lb,
                applied_resistance_lb=round(applied, 1),
                profile_mode=self.profile_mode,
                modifier_pct=self.modifier_pct,
                rep_count=int(reps),
                accessory=self.active_accessory,
                left_cable=CableState(
                    position=round(left_pos, 1),
                    velocity=round(left_vel, 1),
                    load_lb=round(applied / 2.0, 1),
                ),
                right_cable=CableState(
                    position=round(right_pos, 1),
                    velocity=round(right_vel, 1),
                    load_lb=round(applied / 2.0, 1),
                ),
                arm_positions=self._read_swolectl_arm_positions(),
            )
        return TelemetryFrame(
            mode="STOCK" if self.state == "STOCK_MODE" else "CUSTOM",
            weight_enabled=self.weight_enabled,
            target_weight_lb=self.target_weight_lb,
            profile_mode=self.profile_mode,
            modifier_pct=self.modifier_pct,
            rep_count=self.rep_count,
            accessory=self.active_accessory,
            arm_positions=self._read_swolectl_arm_positions(),
        )

    async def release_port(self) -> None:
        """Disengage motor power, stop telemetry loop, and release serial port for Stock mode / shutdown."""
        async with self._cmd_lock:
            try:
                await self._disable_resistance_unlocked()
            except Exception as exc:
                logger.error("Failed to disable resistance before port release: %s", exc)
            self.weight_enabled = False
            if self._loop_task and not self._loop_task.done():
                self._loop_task.cancel()
                try:
                    await self._loop_task
                except asyncio.CancelledError:
                    pass
            self._loop_task = None

            if self._controller:
                await _invoke_controller(self._controller.close)
                self._controller = None
            # Link-loss state belonged to the controller just closed; the next initialize()
            # (switch_to_custom) opens a fresh link and must not start in recovery.
            self._link_lost = False
            self._link_io_errors = 0
            self.state = "STOCK_MODE"
