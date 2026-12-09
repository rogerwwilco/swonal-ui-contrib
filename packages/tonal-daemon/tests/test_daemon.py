"""Unit and integration tests for packages/tonal-daemon."""

import asyncio
import subprocess
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch

from fastapi.testclient import TestClient
import pytest

from src.ble_handles import BLEHandleManager
import src.main as daemon_main
from src.mode_switcher import ModeSwitcher
import src.mode_switcher as mode_switcher_mod
from src.motor_bridge import (
    ANGLE_FOLDED,
    MSG_ARM_POSITION,
    MSG_CART_POSITION,
    MSG_COLUMN_ROTATION,
    ButtonEngageRefused,
    MotorBridge,
    MotorLoadRefused,
    decode_arm_position,
    decode_cart_position,
    decode_column_rotation,
    decode_telescope_angle_notch,
)


def make_test_config(mock_mode: bool = True, watchdog_timeout_sec: float = 5.0) -> dict:
    return {
        "daemon": {
            "host": "127.0.0.1",
            "port": 8765,
            "mock_mode": mock_mode,
            "watchdog_timeout_sec": watchdog_timeout_sec,
            "server_url": "http://localhost:3000",
        },
        "serial": {
            "port": "/dev/ttyACM0",
            "baudrate": 115200,
            "expected_board": "501-0100_rev004",
            "expected_firmware": "5.2.18.0",
        },
        "safety": {
            "allow_motor_commands": True,
            "minimum_resistance_lb": 5.0,
            "maximum_resistance_lb": 200.0,
            "bar_tilt_cutoff_enabled": True,
            "bar_tilt_threshold_delta": 35.0,
            "bar_tilt_dwell_ms": 250,
        },
        "bluetooth": {
            "handle_left_mac": "AA:BB:CC:DD:EE:01",
            "gatt_characteristic_uuid": "00002a37-0000-1000-8000-00805f9b34fb",
        },
    }


class _SampleStream:
    """Stands in for the board's ~50 Hz telemetry on a simple fake controller: replaces
    ctrl.telemetry with a fresh copy every 20 ms (swolectl decodes a new object per frame), so the
    bring-up's disengage-then-confirm sees new samples. Pass `lock` when the fake also changes
    ctrl.telemetry in place (e.g. its disable), so a copy can't bring back a stale value. Stop it
    before the test itself mutates ctrl.telemetry."""

    def __init__(self, ctrl, lock=None, **initial):
        import threading

        self._ctrl = ctrl
        self._lock = lock if lock is not None else threading.Lock()
        if initial:
            ctrl.telemetry = SimpleNamespace(**initial)
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def _run(self) -> None:
        while not self._stop.wait(0.02):
            with self._lock:
                self._ctrl.telemetry = SimpleNamespace(**vars(self._ctrl.telemetry))

    def stop(self) -> None:
        self._stop.set()
        self._thread.join(timeout=1.0)


@pytest.mark.asyncio
async def test_safety_bounds_enforced():
    bridge = MotorBridge(make_test_config(mock_mode=True))

    await bridge.set_target_weight(5.0, profile="standard", modifier_pct=0)
    assert bridge.target_weight_lb == 5.0

    await bridge.set_target_weight(200.0, profile="standard", modifier_pct=0)
    assert bridge.target_weight_lb == 200.0

    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(4.5, profile="standard", modifier_pct=0)

    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(201.0, profile="standard", modifier_pct=0)

    # 170 lb with +25% eccentric = 212.5 lb -> exceeds 200 lb limit
    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(170.0, profile="eccentric", modifier_pct=25)

    # 160 lb with +25% chains = 200.0 lb -> valid
    await bridge.set_target_weight(160.0, profile="chains", modifier_pct=25)
    assert bridge.target_weight_lb == 160.0
    assert bridge.profile_mode == "chains"


@pytest.mark.asyncio
async def test_heartbeat_watchdog_disables_resistance():
    bridge = MotorBridge(make_test_config(mock_mode=True, watchdog_timeout_sec=0.2))
    events = []
    bridge.register_telemetry_callback(events.append)

    await bridge.enable_resistance()
    assert bridge.weight_enabled is True
    assert bridge.state == "ACTIVE_WEIGHT_ON"

    # Simulate stale heartbeat older than 0.2s (monotonic clock)
    bridge.last_heartbeat = time.monotonic() - 0.5
    triggered = await bridge._check_watchdog()

    assert triggered is True
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"
    assert any(e.get("reason") == "WATCHDOG_HEARTBEAT_TIMEOUT" for e in events)


@pytest.mark.asyncio
async def test_bar_tilt_safety_cutout():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    events = []
    bridge.register_telemetry_callback(events.append)

    # 1. Should NOT trigger with HANDLES even with large delta
    await bridge.set_accessory("HANDLES")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(120.0, 20.0) is False
    await asyncio.sleep(0.28)
    assert await bridge._check_bar_tilt_safety(120.0, 20.0) is False
    assert bridge.weight_enabled is True

    # 2. Switch to BAR (weight off for the switch, then back on): delta <= 35.0 should NOT trigger
    await bridge.disable_resistance()
    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(100.0, 70.0) is False
    await asyncio.sleep(0.28)
    assert await bridge._check_bar_tilt_safety(100.0, 70.0) is False
    assert bridge.weight_enabled is True

    # 3. Delta > 35.0 on BAR: starts dwell timer, does not cut immediately before 250ms
    assert await bridge._check_bar_tilt_safety(120.0, 75.0) is False
    assert bridge.weight_enabled is True

    # 4. After 250ms dwell with delta > 35.0, cuts out resistance and emits safety_event
    await asyncio.sleep(0.27)
    triggered = await bridge._check_bar_tilt_safety(120.0, 75.0)
    assert triggered is True
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"
    safety_events = [e for e in events if e.get("type") == "safety_event"]
    assert len(safety_events) == 1
    assert safety_events[0]["reason"] == "BAR_TILT_CUTOUT"
    assert safety_events[0]["delta"] == 45.0


@pytest.mark.asyncio
async def test_set_accessory_accepts_ankle_straps_and_rejects_unknown():
    bridge = MotorBridge(make_test_config(mock_mode=True))

    await bridge.set_accessory("ANKLE_STRAPS")
    assert bridge.active_accessory == "ANKLE_STRAPS"

    # Same normalization as the other attachments (case and surrounding spaces ignored).
    await bridge.set_accessory("  ankle_straps ")
    assert bridge.active_accessory == "ANKLE_STRAPS"

    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("ANKLE_STRAP")
    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("KETTLEBELL")
    assert bridge.active_accessory == "ANKLE_STRAPS"


@pytest.mark.asyncio
async def test_bar_tilt_cutout_stays_off_with_ankle_straps_and_rearms_on_bar():
    """Ankle straps are used one leg at a time, so a big left/right cable gap is normal."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    events = []
    bridge.register_telemetry_callback(events.append)

    await bridge.set_accessory("ANKLE_STRAPS")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False
    await asyncio.sleep(0.28)
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False
    assert bridge.weight_enabled is True
    assert not [e for e in events if e.get("type") == "safety_event"]

    # Back on the bar (weight off for the switch, then back on), the same gap cuts out after the dwell.
    await bridge.disable_resistance()
    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is False
    await asyncio.sleep(0.27)
    assert await bridge._check_bar_tilt_safety(120.0, 0.0) is True
    assert bridge.weight_enabled is False
    safety_events = [e for e in events if e.get("type") == "safety_event"]
    assert [e["reason"] for e in safety_events] == ["BAR_TILT_CUTOUT"]


@pytest.mark.asyncio
async def test_set_accessory_change_disengages_resistance_first():
    """Switching attachments with the weight on turns it off (BAR -> straps would drop the tilt cutout)."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    events = []
    bridge.register_telemetry_callback(events.append)

    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    await bridge.set_accessory("ANKLE_STRAPS")
    assert bridge.active_accessory == "ANKLE_STRAPS"
    assert bridge.weight_enabled is False
    assert bridge.state == "IDLE_WEIGHT_OFF"

    # Any real change does the same, not only leaving BAR.
    await bridge.enable_resistance()
    await bridge.set_accessory("HANDLES")
    assert bridge.weight_enabled is False

    # Re-selecting the current attachment (case/spaces ignored) leaves the weight on.
    await bridge.enable_resistance()
    await bridge.set_accessory(" handles ")
    assert bridge.weight_enabled is True

    # With the weight off, switching just switches and never engages.
    await bridge.disable_resistance()
    await bridge.set_accessory("BAR")
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is False

    # An unknown name is rejected without touching the weight or the selection.
    await bridge.enable_resistance()
    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("KETTLEBELL")
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True
    assert not [e for e in events if e.get("type") == "safety_event"]


def test_websocket_set_accessory_ankle_straps_reported_in_telemetry(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "set_accessory", "accessory": "ANKLE_STRAPS"})
            reported = None
            for _ in range(15):
                msg = ws.receive_json()
                assert msg.get("type") != "error", msg
                if msg.get("type") == "telemetry" and msg.get("accessory") == "ANKLE_STRAPS":
                    reported = msg
                    break
            assert reported is not None
            assert daemon_main.motor.active_accessory == "ANKLE_STRAPS"

            ws.send_json({"type": "set_accessory", "accessory": "NOT_A_THING"})
            got_error = False
            for _ in range(15):
                msg = ws.receive_json()
                if msg.get("type") == "error":
                    assert "Unsupported accessory" in msg["message"]
                    got_error = True
                    break
            assert got_error is True
            assert daemon_main.motor.active_accessory == "ANKLE_STRAPS"

        assert client.get("/health").json()["accessory"] == "ANKLE_STRAPS"
        daemon_main.motor.active_accessory = "HANDLES"


# --- require_disengaged: app-initiated loads never reach an engaged motor (review on PR #73) ------


@pytest.mark.asyncio
async def test_flagged_loads_refused_while_engaged():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(50.0, profile="standard", modifier_pct=0)
    await bridge.enable_resistance()

    with pytest.raises(MotorLoadRefused, match="weight is engaged") as weight_exc:
        await bridge.set_target_weight(
            120.0, profile="chains", modifier_pct=50, require_disengaged=True
        )
    assert weight_exc.value.code == "ENGAGED"
    with pytest.raises(MotorLoadRefused) as acc_exc:
        await bridge.set_accessory("HANDLES", require_disengaged=True)
    assert acc_exc.value.code == "ENGAGED"
    # Still a ValueError, so callers that only catch ValueError report it
    assert isinstance(acc_exc.value, ValueError)

    # Nothing changed: same weight, mode and attachment, and the lift in hand stays engaged
    # (a refused attachment change must not disengage like an unflagged one does)
    assert bridge.target_weight_lb == 50.0
    assert bridge.profile_mode == "standard"
    assert bridge.modifier_pct == 0
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_flagged_loads_accepted_while_weight_off():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.weight_enabled is False

    await bridge.set_target_weight(
        75.0, profile="eccentric", modifier_pct=20, require_disengaged=True
    )
    await bridge.set_accessory("ROPE", require_disengaged=True)
    assert bridge.target_weight_lb == 75.0
    assert bridge.profile_mode == "eccentric"
    assert bridge.modifier_pct == 20
    assert bridge.active_accessory == "ROPE"
    assert bridge.weight_enabled is False

    # The usual validation still applies
    with pytest.raises(ValueError, match="safety bounds"):
        await bridge.set_target_weight(250.0, require_disengaged=True)
    with pytest.raises(ValueError, match="Unsupported accessory"):
        await bridge.set_accessory("KETTLEBELL", require_disengaged=True)


@pytest.mark.asyncio
async def test_flagged_loads_refused_while_hardware_latch_engaged():
    """A firmware-handled handle press engages the board while the daemon's flag stays off."""

    class LatchedCtrl:
        def __init__(self):
            self.telemetry = SimpleNamespace(device_enabled=True)
            self.configured_profile = object()
            self.profiles = []

        def configure_resistance(self, profile):
            self.profiles.append(profile)

    ctrl = LatchedCtrl()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"
    assert bridge.weight_enabled is False

    with pytest.raises(MotorLoadRefused) as weight_exc:
        await bridge.set_target_weight(80.0, require_disengaged=True)
    assert weight_exc.value.code == "ENGAGED"
    with pytest.raises(MotorLoadRefused) as acc_exc:
        await bridge.set_accessory("ROPE", require_disengaged=True)
    assert acc_exc.value.code == "ENGAGED"
    assert ctrl.profiles == []
    assert bridge.active_accessory == "HANDLES"

    # Both report weight off: accepted
    ctrl.telemetry.device_enabled = False
    await bridge.set_accessory("ROPE", require_disengaged=True)
    assert bridge.active_accessory == "ROPE"


@pytest.mark.asyncio
async def test_unflagged_loads_unchanged_while_engaged():
    """The lifter's own +/- and mode adjust the lift in hand; an attachment change disengages first."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(50.0)
    await bridge.enable_resistance()

    await bridge.set_target_weight(55.0, profile="chains", modifier_pct=25)
    assert bridge.target_weight_lb == 55.0
    assert bridge.profile_mode == "chains"
    assert bridge.weight_enabled is True

    await bridge.set_accessory("HANDLES")
    assert bridge.active_accessory == "HANDLES"
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_flagged_load_queued_behind_enable_is_refused_under_the_lock():
    """Checked when the command runs, not when it arrives: an enable ahead of it in the queue wins."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(50.0)

    await bridge._cmd_lock.acquire()
    try:
        weight_task = asyncio.ensure_future(
            bridge.set_target_weight(140.0, require_disengaged=True)
        )
        acc_task = asyncio.ensure_future(
            bridge.set_accessory("HANDLES", require_disengaged=True)
        )
        await asyncio.sleep(0)  # both passed the early check (weight still off) and wait on the lock
        assert not weight_task.done() and not acc_task.done()
        bridge.weight_enabled = True  # the enable that held the lock engaged the weight
    finally:
        bridge._cmd_lock.release()

    for task in (weight_task, acc_task):
        with pytest.raises(MotorLoadRefused) as exc:
            await task
        assert exc.value.code == "ENGAGED"
    assert bridge.target_weight_lb == 50.0
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_flagged_load_queued_behind_a_handle_button_engage_is_refused():
    """The handle / bar button engages inside the daemon (no app gate sees it until the press is
    broadcast): an app load that queued behind that toggle is refused once it runs."""
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.set_target_weight(100.0)

    await bridge._cmd_lock.acquire()
    try:
        toggle_task = asyncio.ensure_future(bridge.toggle_resistance())
        await asyncio.sleep(0)  # the button press is first in line for the lock
        weight_task = asyncio.ensure_future(
            bridge.set_target_weight(150.0, require_disengaged=True)
        )
        acc_task = asyncio.ensure_future(
            bridge.set_accessory("HANDLES", require_disengaged=True)
        )
        await asyncio.sleep(0)
        assert not toggle_task.done() and not weight_task.done() and not acc_task.done()
    finally:
        bridge._cmd_lock.release()

    assert await toggle_task is True
    for task in (weight_task, acc_task):
        with pytest.raises(MotorLoadRefused) as exc:
            await task
        assert exc.value.code == "ENGAGED"
    assert bridge.target_weight_lb == 100.0
    assert bridge.active_accessory == "BAR"
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_flagged_loads_refused_while_link_lost():
    for mock_mode in (True, False):
        bridge = MotorBridge(make_test_config(mock_mode=True))
        await bridge.set_target_weight(50.0)
        bridge.mock_mode = mock_mode
        bridge._link_lost = True
        bridge.weight_enabled = False  # weight state unknown while the link is down

        with pytest.raises(MotorLoadRefused, match="link lost") as weight_exc:
            await bridge.set_target_weight(90.0, require_disengaged=True)
        assert weight_exc.value.code == "LINK_LOST"
        with pytest.raises(MotorLoadRefused) as acc_exc:
            await bridge.set_accessory("BAR", require_disengaged=True)
        assert acc_exc.value.code == "LINK_LOST"
        assert bridge.target_weight_lb == 50.0
        assert bridge.active_accessory == "HANDLES"


def _receive_until(ws, pred, limit: int = 30):
    for _ in range(limit):
        msg = ws.receive_json()
        if pred(msg):
            return msg
    return None


def test_websocket_require_disengaged_refuses_with_error_code(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        try:
            with client.websocket_connect("/ws") as ws:
                ws.send_json({"type": "set_accessory", "accessory": "BAR"})
                ws.send_json({"type": "set_weight", "weight_lb": 50})
                ws.send_json({"type": "enable_weight"})
                assert _receive_until(
                    ws, lambda m: m.get("type") == "telemetry" and m.get("weight_enabled") is True
                ) is not None

                ws.send_json(
                    {"type": "set_weight", "weight_lb": 120, "require_disengaged": True}
                )
                err = _receive_until(ws, lambda m: m.get("type") == "error")
                assert err == {
                    "type": "error",
                    "code": "ENGAGED",
                    "command": "set_weight",
                    "message": "Refused: weight is engaged",
                }
                ws.send_json(
                    {"type": "set_accessory", "accessory": "HANDLES", "require_disengaged": True}
                )
                err = _receive_until(ws, lambda m: m.get("type") == "error")
                assert err is not None
                assert err["code"] == "ENGAGED"
                assert err["command"] == "set_accessory"
                assert bridge.target_weight_lb == 50.0
                assert bridge.active_accessory == "BAR"
                assert bridge.weight_enabled is True

                # Only JSON true opts in; no flag (the lifter's own +/-) adjusts the lift in hand
                ws.send_json({"type": "set_weight", "weight_lb": 55, "require_disengaged": "yes"})
                ws.send_json({"type": "set_weight", "weight_lb": 60})
                ws.send_json({"type": "ping"})
                got = _receive_until(ws, lambda m: m.get("type") in ("error", "pong"))
                assert got == {"type": "pong"}
                assert bridge.target_weight_lb == 60.0
                assert bridge.weight_enabled is True

                # Weight off: the flagged load goes through
                ws.send_json({"type": "disable_weight"})
                ws.send_json(
                    {
                        "type": "set_weight",
                        "weight_lb": 80,
                        "profile": "chains",
                        "modifier_pct": 10,
                        "require_disengaged": True,
                    }
                )
                ws.send_json(
                    {"type": "set_accessory", "accessory": "ROPE", "require_disengaged": True}
                )
                ws.send_json({"type": "ping"})
                got = _receive_until(ws, lambda m: m.get("type") in ("error", "pong"))
                assert got == {"type": "pong"}
                assert bridge.target_weight_lb == 80.0
                assert bridge.profile_mode == "chains"
                assert bridge.active_accessory == "ROPE"
                assert bridge.weight_enabled is False
        finally:
            bridge.weight_enabled = False
            bridge.active_accessory = "HANDLES"


@pytest.mark.asyncio
async def test_mock_simulator_reps_and_dynamic_modes():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_target_weight(50.0, profile="eccentric", modifier_pct=25)
    await bridge.enable_resistance()

    observed_applied = []
    reps_completed = 0
    # Step ~3.2 seconds at 30Hz (enough for 1 full 2*pi cycle at 2.2 rad/s)
    for _ in range(100):
        l_pos, r_pos, l_vel, r_vel, applied, rep_done = bridge._mock_sim.step(
            dt=0.033,
            weight_enabled=True,
            target_weight_lb=50.0,
            profile_mode="eccentric",
            modifier_pct=25,
            current_rep_count=reps_completed,
        )
        observed_applied.append(applied)
        if rep_done:
            reps_completed += 1
        assert 0.0 <= l_pos <= 200.0
        assert 0.0 <= r_pos <= 200.0

    assert reps_completed >= 1
    assert max(observed_applied) == pytest.approx(62.5, abs=0.1)
    assert min(observed_applied) == pytest.approx(50.0, abs=0.1)


@pytest.mark.asyncio
async def test_ble_handle_clicks_and_long_press():
    events = []
    manager = BLEHandleManager(make_test_config(), events.append, mock_mode=True)

    # Single click (<350ms press) -> toggle_weight after 380ms debounce
    manager._notification_handler(0, bytearray([0x01]), now=100.0)
    manager._notification_handler(0, bytearray([0x00]), now=100.1)
    await asyncio.sleep(0.45)
    assert any(e["action"] == "toggle_weight" for e in events)

    # Double click -> spotify_next
    events.clear()
    manager._notification_handler(0, bytearray([0x01]), now=200.0)
    manager._notification_handler(0, bytearray([0x00]), now=200.05)
    manager._notification_handler(0, bytearray([0x01]), now=200.15)
    manager._notification_handler(0, bytearray([0x00]), now=200.20)
    assert len(events) == 1
    assert events[0]["action"] == "spotify_next"

    # Long press (>1000ms) -> emergency_stop
    events.clear()
    manager._notification_handler(0, bytearray([0x01]), now=300.0)
    manager._notification_handler(0, bytearray([0x00]), now=301.2)
    assert len(events) == 1
    assert events[0]["action"] == "emergency_stop"


async def test_ble_start_again_keeps_one_listener_per_accessory(monkeypatch):
    """switch_to_custom() starts BLE on every call, also when it reports a motor error and is
    retried while the listeners still run: start() adds no second listener for an accessory
    whose listener is alive. After disconnect_all() (Stock mode) it starts them again."""
    cfg = make_test_config(mock_mode=False)
    cfg["bluetooth"] = {"handle_left_mac": "AA:AA", "bar_control_mac": "BB:BB"}
    manager = BLEHandleManager(cfg, lambda _: None, mock_mode=False)
    started: list = []

    async def listen(mac):
        started.append(mac)
        while True:
            await asyncio.sleep(1.0)

    monkeypatch.setattr(manager, "_connect_and_listen", listen)
    await manager.start()
    await asyncio.sleep(0)
    await manager.start()  # e.g. Switch to Custom Mode retried after a motor error
    await asyncio.sleep(0)
    assert sorted(started) == ["AA:AA", "BB:BB"]
    assert len([t for t in manager._tasks if not t.done()]) == 2
    await manager.disconnect_all()
    await manager.start()
    await asyncio.sleep(0)
    assert sorted(started) == ["AA:AA", "AA:AA", "BB:BB", "BB:BB"]
    await manager.disconnect_all()


async def test_ble_start_during_disconnect_all_keeps_its_listeners(monkeypatch):
    """An overlapping Stock -> Custom switch: start() runs while disconnect_all() still waits for
    the cancelled listeners. The new listeners stay running and tracked, so a later start() adds
    none and disconnect_all() still stops them."""
    cfg = make_test_config(mock_mode=False)
    cfg["bluetooth"] = {"handle_left_mac": "AA:AA", "bar_control_mac": "BB:BB"}
    manager = BLEHandleManager(cfg, lambda _: None, mock_mode=False)
    started: list = []

    async def listen(mac):
        started.append(mac)
        try:
            while True:
                await asyncio.sleep(1.0)
        except asyncio.CancelledError:
            await asyncio.sleep(0.2)  # a BLE disconnect takes a while to unwind
            raise

    monkeypatch.setattr(manager, "_connect_and_listen", listen)
    await manager.start()
    await asyncio.sleep(0)
    stopping = asyncio.ensure_future(manager.disconnect_all())
    await asyncio.sleep(0.05)  # disconnect_all() is waiting for the old listeners
    await manager.start()
    await asyncio.sleep(0)
    await stopping
    live = [t for t in manager._tasks if not t.done()]
    assert len(live) == 2
    assert sorted(manager._task_by_mac) == ["AA:AA", "BB:BB"]
    await manager.start()  # nothing new: both listeners are alive and tracked
    await asyncio.sleep(0)
    assert sorted(started) == ["AA:AA", "AA:AA", "BB:BB", "BB:BB"]
    await manager.disconnect_all()
    assert all(t.done() for t in live)


def _switcher_with_ble_listeners(monkeypatch, order: list):
    """A ModeSwitcher on real-hardware paths with a fake motor bridge and a BLE manager whose
    listeners take 0.2 s to unwind when cancelled. `order` records listener ends and
    release_port() calls."""
    cfg = make_test_config(mock_mode=False)
    cfg["bluetooth"] = {"handle_left_mac": "AA:AA", "bar_control_mac": "BB:BB"}
    ble = BLEHandleManager(cfg, lambda _: None, mock_mode=False)

    async def listen(mac):
        try:
            while True:
                await asyncio.sleep(1.0)
        except asyncio.CancelledError:
            await asyncio.sleep(0.2)  # a BLE disconnect takes a while to unwind
            order.append("listener stopped")
            raise

    monkeypatch.setattr(ble, "_connect_and_listen", listen)

    async def release_port():
        order.append("release_port")

    motor = SimpleNamespace(
        mock_mode=False,
        weight_enabled=False,
        disable_resistance=AsyncMock(),
        release_port=release_port,
        initialize=AsyncMock(),
    )
    return ModeSwitcher(motor, ble, "http://192.168.1.50:3000"), ble


def _ok_subprocess() -> MagicMock:
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))
    return proc


async def test_overlapping_switches_to_stock_both_wait_for_the_ble_teardown(monkeypatch):
    """Two Switch to Stock requests at once run one after the other: neither releases the serial
    port before the BLE listeners have stopped."""
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    await ble.start()
    await asyncio.sleep(0)
    proc = _ok_subprocess()
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)):
        first = asyncio.ensure_future(switcher.switch_to_stock())
        await asyncio.sleep(0)
        second = asyncio.ensure_future(switcher.switch_to_stock())
        results = await asyncio.gather(first, second)
    assert [r["status"] for r in results] == ["success", "success"]
    assert order == ["listener stopped", "listener stopped", "release_port", "release_port"]


@pytest.mark.parametrize("first", ["custom", "custom_motor_fault", "stock"])
async def test_crossing_stock_and_custom_switches_end_in_the_last_ones_state(monkeypatch, first):
    """A Switch to Custom and a Switch to Stock that cross run one after the other, so the BLE
    listeners end as the later request left them: running after Custom, stopped after Stock.
    That includes a Custom switch whose motor re-init fails: it still restarts BLE and relaunches
    the kiosk before it reports the fault, and only then does the Stock switch run."""
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    if first == "custom_motor_fault":
        switcher.motor_bridge.initialize = AsyncMock(
            side_effect=motor_bridge_mod.DisengageNotConfirmedError("not confirmed")
        )
        first = "custom"
        expected = ["error", "success"]
    else:
        expected = ["success", "success"]
    await ble.start()
    await asyncio.sleep(0)
    proc = _ok_subprocess()
    switches = {"custom": switcher.switch_to_custom, "stock": switcher.switch_to_stock}
    last = "stock" if first == "custom" else "custom"
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ):
            a = asyncio.ensure_future(switches[first]())
            await asyncio.sleep(0)
            b = asyncio.ensure_future(switches[last]())
            results = await asyncio.gather(a, b)
        assert [r["status"] for r in results] == expected
        live = [t for t in ble._tasks if not t.done()]
        if last == "custom":
            assert len(live) == 2 and sorted(ble._task_by_mac) == ["AA:AA", "BB:BB"]
        else:
            assert live == [] and ble._task_by_mac == {}
            # Stock released the port only after both listeners had stopped.
            assert order == ["listener stopped", "listener stopped", "release_port"]
    finally:
        await ble.disconnect_all()


async def test_a_hung_su_command_times_out_and_the_next_switch_runs(monkeypatch):
    """A switch holds the transition lock, so a hung su must not block every later switch: it is
    killed after SU_COMMAND_TIMEOUT_SEC, the switch reports the error, and the next one runs."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess()
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)):
        res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
    assert res["status"] == "error" and "did not finish within" in res["message"]
    hung.kill.assert_called_once()
    assert hung.returncode == -9  # reaped
    assert not switcher._transition_lock.locked()
    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())):
        res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
    assert res["status"] == "success"


async def _wait_for_as_in_python_3_8_6_to_3_11(aw, timeout):
    """asyncio.wait_for() as from Python 3.8.6 until 3.12 (simplified): cancelled while the
    awaited future has just completed, it returns that result instead of raising."""
    loop = asyncio.get_running_loop()
    fut = asyncio.ensure_future(aw)
    waiter = loop.create_future()

    def release(_fut=None):
        if not waiter.done():
            waiter.set_result(None)

    handle = loop.call_later(timeout, release)
    fut.add_done_callback(release)
    try:
        try:
            await waiter
        except asyncio.CancelledError:
            if fut.done():
                return fut.result()
            fut.remove_done_callback(release)
            fut.cancel()
            await asyncio.wait({fut})
            raise
        if fut.done():
            return fut.result()
        fut.remove_done_callback(release)
        fut.cancel()
        await asyncio.wait({fut})
        raise asyncio.TimeoutError()
    finally:
        handle.cancel()


async def test_a_switch_cancelled_as_its_su_command_finishes_is_still_cancelled(monkeypatch):
    """A Switch to Custom cancelled (e.g. daemon shutdown) in the same loop step as its Stock
    teardown finishes stays cancelled: it doesn't go on to bring the motor up. Run with the
    asyncio.wait_for() of Python 3.8.6 to 3.11, which returned the result then."""
    monkeypatch.setattr(asyncio, "wait_for", _wait_for_as_in_python_3_8_6_to_3_11)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    finish = asyncio.Event()

    async def communicate():
        await finish.wait()
        return (b"", b"")

    teardown = MagicMock()
    teardown.returncode = 0
    teardown.stdout, teardown.stderr = asyncio.StreamReader(), asyncio.StreamReader()
    teardown.stdout.feed_eof()
    teardown.stderr.feed_eof()
    teardown.kill = MagicMock(side_effect=ProcessLookupError)  # it has exited
    teardown.communicate = AsyncMock(side_effect=communicate)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=teardown)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            custom = asyncio.ensure_future(switcher.switch_to_custom())
            assert await _wait_for(lambda: teardown.communicate.called)
            await asyncio.sleep(0.02)  # waiting for the teardown
            finish.set()  # the teardown finishes ...
            custom.cancel()  # ... in the loop step the switch is cancelled
            await asyncio.wait({custom}, timeout=5.0)
        assert custom.cancelled()
        switcher.motor_bridge.initialize.assert_not_awaited()
        assert not switcher._transition_lock.locked()
    finally:
        await _let_cut_short_commands_finish(switcher)
        await ble.disconnect_all()


def _fake_proc(root, own_pid: int, holder: bool) -> int:
    """A /proc tree: our own process and an idle one have the motor port open or nothing, a
    third (the stock motor service) has it open if `holder`, and one has no fd dir (vanished).
    Returns the third one's pid. The other pids are derived from `own_pid`, so they never collide
    with it."""
    import os as _os

    def process(pid, links, cmdline=b""):
        fd = root / str(pid) / "fd"
        fd.mkdir(parents=True)
        for i, target in enumerate(links):
            _os.symlink(target, fd / str(i))
        (root / str(pid) / "cmdline").write_bytes(cmdline)

    service = own_pid + 2
    process(own_pid, ["/dev/ttyACM0", "socket:[1]"])  # the daemon itself: never counted
    process(own_pid + 1, ["/dev/null", "pipe:[2]"])
    process(
        service,
        ["/dev/ttyACM0"] if holder else ["/dev/null"],
        b"com.riptlabs.mcb.service --rewritten-arg\0--some-arg\0",
    )
    (root / str(own_pid + 3)).mkdir()  # exited while listed: no fd dir
    (root / "self").mkdir()
    return service


def test_motor_port_holders_reads_the_fd_links(tmp_path):
    """Holders are named by pid and the first word of their command line only (its arguments can
    hold anything, and the result goes back in the HTTP error)."""
    import os as _os

    service = _fake_proc(tmp_path, _os.getpid(), holder=True)
    assert mode_switcher_mod._motor_port_holders(["/dev/ttyACM0"], str(tmp_path), _os.getpid()) == [
        f"{service} (com.riptlabs.mcb.service)"
    ]
    free = tmp_path / "free"
    free.mkdir()
    _fake_proc(free, _os.getpid(), holder=False)
    assert mode_switcher_mod._motor_port_holders(["/dev/ttyACM0"], str(free), _os.getpid()) == []


async def test_a_cut_short_command_is_tracked_until_its_pipes_close(tmp_path):
    """A real subprocess: its direct child (as the su client) is killed and reaped at once, while
    a background child it started (as the command Magisk runs) keeps the pipes open until the
    test releases it. The cleanup returns while that child still waits; the recorded future
    completes once it has exited."""
    import shlex

    release = tmp_path / "release"
    proc = await asyncio.create_subprocess_shell(
        "(while [ ! -e %s ]; do sleep 0.05; done) & exec sleep 100" % shlex.quote(str(release)),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    unfinished: list = []
    cleanup = asyncio.ensure_future(
        mode_switcher_mod._communicate_bounded(proc, "test command", 0.2, unfinished)
    )
    try:
        # Returns on the killed client's exit, not on the pipes, which stay open until released.
        await asyncio.wait({cleanup}, timeout=10.0)
        assert cleanup.done()
        with pytest.raises(mode_switcher_mod.SuCommandTimeout):
            cleanup.result()
        assert proc.returncode is not None
        [(what, fut)] = unfinished
        assert what == "test command" and not fut.done()  # the background child holds the pipes
        release.touch()
        await asyncio.wait_for(fut, 10.0)
    finally:
        release.touch()
        await asyncio.wait({cleanup}, timeout=5.0)
        if proc.returncode is None:
            proc.kill()


async def test_an_fd_link_that_cannot_be_read_leaves_the_motor_port_unchecked(
    monkeypatch, tmp_path
):
    """An fd link that can't be read (EACCES) may be the stock motor service's: the check can't
    tell, so the port counts as held."""
    import errno as _errno
    import os as _os

    service = _fake_proc(tmp_path, _os.getpid(), holder=False)
    real_readlink = _os.readlink

    def readlink(path, *args, **kwargs):
        if str(path).startswith(str(tmp_path / str(service))):
            raise PermissionError(_errno.EACCES, "Permission denied", str(path))
        return real_readlink(path, *args, **kwargs)

    monkeypatch.setattr(mode_switcher_mod.os, "readlink", readlink)
    with pytest.raises(PermissionError):
        mode_switcher_mod._motor_port_holders(["/dev/ttyACM0"], str(tmp_path), _os.getpid())
    monkeypatch.setattr(mode_switcher_mod, "PROC_ROOT", str(tmp_path))
    problem = await mode_switcher_mod._motor_port_still_held(["/dev/ttyACM0"])
    assert problem is not None and "could not check whether it is free" in problem


async def _let_cut_short_commands_finish(switcher, *procs) -> None:
    """Test cleanup: the commands the killed su clients of `procs` started exit (both pipes at
    EOF), and the switcher's pipe tasks for them complete, so none is left pending."""
    for proc in procs:
        proc.stdout.feed_eof()
        proc.stderr.feed_eof()
    futs = [fut for _what, fut in switcher._unfinished]
    if futs:
        await asyncio.wait(futs, timeout=1.0)


@pytest.mark.parametrize("cut", ["timed_out", "cancelled", "cancelled_while_reaping"])
async def test_a_stock_launch_cut_short_keeps_the_motor_port_closed_until_it_has_finished(
    monkeypatch, cut
):
    """Killing a timed-out (or cancelled) Stock launch's su client doesn't stop the command it
    started, which can still start Stock. A cancelled launch's su client is killed and reaped
    before the switch ends too, also when the cancellation comes while a timed-out one is being
    reaped. While that command still holds its pipes, Switch to Custom runs the teardown, BLE
    and the kiosk as usual but leaves the motor port closed and says why. Once the command has
    finished, the next Switch to Custom opens it."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    ble_start = AsyncMock(wraps=ble.start)
    monkeypatch.setattr(ble, "start", ble_start)
    launch = _hung_subprocess(
        command_runs_on=True, exits_after=1.0 if cut == "cancelled_while_reaping" else 0.0
    )
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=launch)):
            if cut == "timed_out":
                res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
                assert res["status"] == "error" and "did not finish within" in res["message"]
            else:
                stock = asyncio.ensure_future(switcher.switch_to_stock())
                if cut == "cancelled":
                    assert await _wait_for(lambda: launch.communicate.called)
                    await asyncio.sleep(0.02)  # waiting in communicate()
                else:
                    # Timed out: the su client is killed, and the switch waits for it to exit.
                    assert await _wait_for(lambda: launch.kill.called)
                    await asyncio.sleep(0.05)
                    assert launch.returncode is None
                stock.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await stock
        launch.kill.assert_called_once()
        assert launch.returncode == -9  # reaped before the switch ended
        assert not switcher._transition_lock.locked()

        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ) as kiosk:
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app launch that was cut short is still running" in res["message"]
        switcher.motor_bridge.initialize.assert_not_awaited()
        assert ble_start.await_count == 1
        assert kiosk.call_count == 1  # the kiosk is back on screen

        launch.stdout.feed_eof()  # the command su started has exited
        launch.stderr.feed_eof()
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "success"
        switcher.motor_bridge.initialize.assert_awaited_once()
    finally:
        await _let_cut_short_commands_finish(switcher, launch)
        await ble.disconnect_all()


async def test_a_stock_launch_cut_short_that_ends_during_the_teardown_still_keeps_the_port_closed(
    monkeypatch,
):
    """The command of a Stock launch cut short has to be over before Switch to Custom's teardown
    runs: if it ends during the teardown, its last step (`monkey`) may have started Stock again
    after the teardown stopped it, so the motor port stays closed for this switch."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    launch = _hung_subprocess(command_runs_on=True)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=launch)):
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "error"

        teardown = _ok_subprocess()

        async def teardown_runs():
            launch.stdout.feed_eof()  # the stale launch ends while the teardown runs
            launch.stderr.feed_eof()
            await asyncio.sleep(0.05)
            return (b"", b"")

        teardown.communicate = AsyncMock(side_effect=teardown_runs)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=teardown)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app launch that was cut short is still running" in res["message"]
        switcher.motor_bridge.initialize.assert_not_awaited()
    finally:
        await _let_cut_short_commands_finish(switcher, launch)
        await ble.disconnect_all()


@pytest.mark.parametrize("port", ["free", "held", "check_fails", "teardown_runs_on"])
async def test_a_hung_stock_teardown_does_not_stop_the_switch_to_custom(monkeypatch, tmp_path, port):
    """A hung Stock teardown is killed after STOCK_TEARDOWN_TIMEOUT_SEC. If its command has
    finished and no other process has the motor port open, the switch goes on as before. If one
    does (the stock motor service), or that can't be checked, or the command the killed su
    started is still running (Stock may not be stopped yet), the motor link is not opened, but
    BLE and the kiosk still come back and the switch reports why."""
    import os as _os

    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    service = None
    if port == "check_fails":
        monkeypatch.setattr(mode_switcher_mod, "PROC_ROOT", str(tmp_path / "no-proc-here"))
    else:
        service = _fake_proc(tmp_path, _os.getpid(), holder=(port == "held"))
        monkeypatch.setattr(mode_switcher_mod, "PROC_ROOT", str(tmp_path))
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    ble_start = AsyncMock(wraps=ble.start)
    monkeypatch.setattr(ble, "start", ble_start)
    hung = _hung_subprocess(command_runs_on=(port == "teardown_runs_on"))
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ) as launch:
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        hung.kill.assert_called_once()
        assert ble_start.await_count == 1
        assert launch.call_count == 1  # the kiosk is back on screen either way
        if port == "free":
            assert res["status"] == "success"
            switcher.motor_bridge.initialize.assert_awaited_once()
            return
        assert res["status"] == "error"
        switcher.motor_bridge.initialize.assert_not_awaited()
        if port == "held":
            assert f"still held by pid {service} (com.riptlabs.mcb.service)" in res["message"]
        elif port == "teardown_runs_on":
            assert "Stock app teardown that was cut short is still running" in res["message"]
        else:
            assert "could not check whether it is free" in res["message"]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.parametrize("cut", ["teardown", "kiosk_launch"])
async def test_a_custom_switch_command_cut_short_holds_the_switch_to_stock_until_it_has_finished(
    monkeypatch, cut
):
    """A Stock teardown or kiosk launch of a Switch to Custom that was cut short can still run
    after it: a late `am force-stop` would stop the Stock app a later Switch to Stock launched, a
    late `am start` would bring the kiosk over it. While that command still holds its pipes,
    Switch to Stock turns the weight off, then stops with an error before BLE or the motor port
    is released and without launching Stock. Once it has finished, the next one goes through."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess(command_runs_on=True)
    teardown = hung if cut == "teardown" else _ok_subprocess()
    kiosk = hung if cut == "kiosk_launch" else _ok_subprocess()
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=teardown)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=kiosk)
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        hung.kill.assert_called_once()
        assert len([t for t in ble._tasks if not t.done()]) == 2

        switcher.motor_bridge.disable_resistance.reset_mock()
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "error"
        what = "Stock app teardown" if cut == "teardown" else "kiosk launch"
        assert f"the {what} that was cut short is still running" in res["message"]
        # The weight is off: zeroed first, and again after the wait.
        assert switcher.motor_bridge.disable_resistance.await_count == 2
        stock_launch.assert_not_called()
        assert "release_port" not in order
        assert len([t for t in ble._tasks if not t.done()]) == 2  # BLE is still up

        hung.stdout.feed_eof()  # the command su started has exited
        hung.stderr.feed_eof()
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "success"
        assert stock_launch.call_count == 1
        assert order[-1] == "release_port"
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


async def test_a_switch_to_stock_that_waited_for_an_earlier_command_zeroes_the_weight_again(
    monkeypatch,
):
    """Switch to Stock waits for a cut-short command after it has zeroed the weight, while the
    kiosk is still up, so the weight could be turned on meanwhile. When the command finishes
    during the wait, the weight is zeroed again before BLE and the motor port are released."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess(command_runs_on=True)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"  # the teardown is still running

        monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 3.0)
        switcher.motor_bridge.disable_resistance = AsyncMock(
            side_effect=lambda: order.append("weight off")
        )

        def teardown_finishes():
            order.append("teardown finished")
            hung.stdout.feed_eof()
            hung.stderr.feed_eof()

        asyncio.get_running_loop().call_later(0.2, teardown_finishes)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())):
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "success"
        assert order == [
            "weight off",
            "teardown finished",
            "weight off",
            "listener stopped",
            "listener stopped",
            "release_port",
        ]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.parametrize("second_off", ["works", "fails"])
async def test_a_switch_to_stock_refused_after_its_wait_turns_the_weight_off_again_first(
    monkeypatch, second_off
):
    """The weight can be turned on while Switch to Stock waits for a cut-short command (the kiosk
    is still up). If the command is still running at the end of the wait, the switch zeroes the
    weight again before it refuses, so its "turned the weight off" holds. If that disengage fails
    with the weight on, it reports that failure instead, and never says the weight is off."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    motor = switcher.motor_bridge
    hung = _hung_subprocess(command_runs_on=True)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"  # the teardown is still running

        monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.5)
        offs = [0]

        async def disable_resistance():
            offs[0] += 1
            if offs[0] == 2 and second_off == "fails":
                order.append("weight off failed")
                raise RuntimeError("disengage write failed")
            motor.weight_enabled = False
            order.append("weight off")

        motor.disable_resistance = disable_resistance

        def weight_on():  # e.g. an enable from the kiosk during the wait
            motor.weight_enabled = True
            order.append("weight on")

        asyncio.get_running_loop().call_later(0.2, weight_on)
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        stock_launch.assert_not_called()
        assert "release_port" not in order
        if second_off == "works":
            assert order == ["weight off", "weight on", "weight off"]
            assert "still running" in res["message"]
            assert "stopped before releasing anything" in res["message"]
            assert motor.weight_enabled is False
        else:
            assert order == ["weight off", "weight on", "weight off failed"]
            assert "disengage write failed" in res["message"]
            assert "weight off" not in res["message"]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.parametrize(
    "off", ["works", "latch_stays_on", "fails", "fails_with_the_latch_on_unrecorded"]
)
async def test_a_custom_switch_that_leaves_the_port_closed_turns_a_live_controllers_weight_off(
    monkeypatch, off
):
    """Switch to Custom while already in Custom, with the weight on: if this switch leaves the
    motor port closed (here a Stock teardown cut short still runs), there is no re-init and so
    none of its disengage, and the controller already open stays live. The switch sends it a
    WEIGHT OFF instead, and says the board hasn't confirmed it, or that its latest reading still
    shows the weight on (the write returned, the latch didn't drop). If the write fails, it says
    the weight may be on, also when only the board's latch reads on (it latched on by itself
    while the daemon recorded the weight off)."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    if off == "fails_with_the_latch_on_unrecorded":
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        log: list = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
    else:
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    if off == "latch_stays_on":
        ctrl.disable_takes_effect = False
    elif off != "works":

        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = disable_eio
    ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    hung = _hung_subprocess(command_runs_on=True)
    try:
        mark = len(log)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app teardown that was cut short is still running" in res["message"]
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        if off == "works":
            assert bridge.weight_enabled is False
            assert ctrl.telemetry.device_enabled is False
            assert "may be on" not in res["message"]
            assert "WEIGHT OFF was sent but not yet confirmed by the board" in res["message"]
        elif off == "latch_stays_on":
            assert ctrl.telemetry.device_enabled is True
            assert (
                "not yet confirmed (the board's latest reading still shows the weight on)"
                in res["message"]
            )
        else:
            assert bridge.state == "FAULT"
            assert bridge.weight_enabled is (off == "fails")
            assert "WEIGHT OFF failed too" in res["message"]
            assert "the weight may be on" in res["message"]
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["latch_drops", "latch_stays_on"])
async def test_a_switch_to_stock_refused_for_an_earlier_command_says_only_what_it_knows(
    monkeypatch, board
):
    """Switch to Stock refused because an earlier command is still running has sent WEIGHT OFF,
    but a returned write is no proof the board disengaged and it waits for no reading after it:
    the error says WEIGHT OFF was sent and not confirmed, or that the board's latest reading
    still shows the weight on, and never that the weight is off."""
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    if board == "latch_stays_on":
        ctrl.disable_takes_effect = False
    ble = MagicMock()
    ble.disconnect_all = AsyncMock()
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    # A cut-short teardown, still running.
    teardown_runs = asyncio.get_running_loop().create_future()
    switcher._unfinished.append((mode_switcher_mod.STOCK_TEARDOWN, teardown_runs))
    try:
        mark = len(log)
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app teardown that was cut short is still running" in res["message"]
        stock_launch.assert_not_called()
        ble.disconnect_all.assert_not_awaited()
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert "turning the weight off" not in res["message"]
        assert "weight is off" not in res["message"]
        if board == "latch_stays_on":
            assert (
                "not yet confirmed (the board's latest reading still shows the weight on)"
                in res["message"]
            )
        else:
            assert "WEIGHT OFF was sent but not yet confirmed by the board" in res["message"]
    finally:
        teardown_runs.set_result(None)
        await _stop_loop(bridge)


async def test_a_switch_to_stock_refused_after_a_weight_off_that_failed_says_it_was_not_sent(
    monkeypatch,
):
    """A WEIGHT OFF that fails while the weight is recorded off (e.g. the link is lost) lets
    Switch to Stock go on. If it then stops for an earlier command still running, its error says
    the WEIGHT OFF could not be sent, not that it was."""
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    motor = switcher.motor_bridge
    motor._controller = object()  # a motor link is still open (here: lost)
    motor.disable_resistance = AsyncMock(
        side_effect=RuntimeError("Motor board link lost: cannot send disengage")
    )
    # A cut-short teardown, still running.
    teardown_runs = asyncio.get_running_loop().create_future()
    switcher._unfinished.append((mode_switcher_mod.STOCK_TEARDOWN, teardown_runs))
    try:
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        assert "still running" in res["message"]
        stock_launch.assert_not_called()
        assert "WEIGHT OFF could not be sent (Motor board link lost" in res["message"]
        assert "was sent" not in res["message"]
    finally:
        teardown_runs.set_result(None)
        await ble.disconnect_all()


async def test_switch_to_stock_stops_when_its_weight_off_fails_and_the_board_reads_the_latch_on(
    monkeypatch,
):
    """Switch to Stock goes on past a failed WEIGHT OFF only while the weight is off. The daemon's
    record (weight_enabled) misses a latch the board set by itself: with the write failed (FAULT)
    and the board's newest sample reading on, the switch stops before BLE or the motor port is
    released, and the error doesn't say the weight is off."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    await bridge.initialize()
    ble = MagicMock()
    ble.disconnect_all = AsyncMock()
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself

        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = disable_eio
        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ) as stock_launch:
            res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=5.0)
        assert res["status"] == "error"
        assert "weight off" not in res["message"]
        stock_launch.assert_not_called()
        ble.disconnect_all.assert_not_awaited()
        assert bridge._controller is ctrl and bridge.state == "FAULT"  # the port is still ours
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("latch", ["off", "on"])
async def test_a_custom_switch_that_leaves_the_port_closed_sends_nothing_on_a_read_only_link(
    monkeypatch, latch
):
    """On a read-only link (swolectl refuses every motor command, disable included) the
    port-closed path of Switch to Custom sends no WEIGHT OFF, as the automatic cutoffs don't: it
    would only be refused and put an idle bridge in FAULT. If the board reads its latch on, the
    error says the weight may be on, also while the bridge still records it idle and off."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "STOCK_TEARDOWN_TIMEOUT_SEC", 0.3)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    refused: list = []

    def disable_refused():
        refused.append("disable_resistance")
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = disable_refused
    bridge = MotorBridge(cfg, controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the switch acts
    await bridge.initialize()
    ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    hung = _hung_subprocess(command_runs_on=True)
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        refused.clear()  # the startup bring-up's own attempt
        if latch == "on":
            ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())
        ):
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        assert res["status"] == "error"
        assert "Stock app teardown that was cut short is still running" in res["message"]
        assert refused == []
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert ("the weight may be on" in res["message"]) is (latch == "on")
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await _stop_loop(bridge)


@pytest.mark.parametrize("cut", ["kiosk_launch", "stock_launch"])
async def test_a_command_cut_short_holds_only_the_switch_it_could_undo(monkeypatch, cut):
    """A kiosk launch cut short can't take the motor port, so the next Switch to Custom still
    brings the motor up. A Stock launch cut short only starts Stock, so the next Switch to Stock
    still goes through."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(mode_switcher_mod, "UNFINISHED_COMMAND_WAIT_SEC", 0.2)
    order: list = []
    switcher, ble = _switcher_with_ble_listeners(monkeypatch, order)
    hung = _hung_subprocess(command_runs_on=True)
    again = switcher.switch_to_custom if cut == "kiosk_launch" else switcher.switch_to_stock
    try:
        if cut == "kiosk_launch":
            with patch(
                "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
            ), patch("asyncio.create_subprocess_exec", AsyncMock(return_value=hung)):
                res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=5.0)
        else:
            with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=hung)):
                res = await asyncio.wait_for(switcher.switch_to_stock(), timeout=3.0)
        assert res["status"] == "error" and "did not finish within" in res["message"]
        assert len(switcher._unfinished) == 1  # tracked, still running

        with patch(
            "asyncio.create_subprocess_shell", AsyncMock(return_value=_ok_subprocess())
        ), patch("asyncio.create_subprocess_exec", AsyncMock(return_value=_ok_subprocess())):
            res = await asyncio.wait_for(again(), timeout=5.0)
        assert res["status"] == "success"
        if cut == "kiosk_launch":
            assert switcher.motor_bridge.initialize.await_count == 2
    finally:
        await _let_cut_short_commands_finish(switcher, hung)
        await ble.disconnect_all()


@pytest.mark.asyncio
async def test_mode_switcher_mock_and_hardware_transitions():
    # Mock mode transition
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.initialize()
    await bridge.enable_resistance()
    ble = BLEHandleManager(make_test_config(mock_mode=True), lambda _: None, mock_mode=True)
    await ble.start()
    switcher = ModeSwitcher(bridge, ble, "http://localhost:3000")

    stock_res = await switcher.switch_to_stock()
    assert stock_res["status"] == "success"
    assert stock_res["mode"] == "STOCK"
    assert bridge.weight_enabled is False
    assert bridge.state == "STOCK_MODE"

    custom_res = await switcher.switch_to_custom()
    assert custom_res["status"] == "success"
    assert custom_res["mode"] == "CUSTOM"
    assert bridge.state == "IDLE_WEIGHT_OFF"

    await bridge.release_port()

    # Non-mock transition checks su -c subprocess calls with fake controller
    fake_ctrl = MagicMock()
    fake_ctrl.get_board_info = AsyncMock(
        return_value=SimpleNamespace(board="501-0100_rev004", firmware="5.2.18.0")
    )
    fake_ctrl.bring_up = AsyncMock()
    fake_ctrl.disable_power = AsyncMock()
    fake_ctrl.close = AsyncMock()
    fake_ctrl.read_telemetry_frame = AsyncMock(return_value={})

    hw_bridge = MotorBridge(make_test_config(mock_mode=False), controller=fake_ctrl)
    stream = _SampleStream(fake_ctrl, device_enabled=False)
    try:
        await hw_bridge.initialize()
    finally:
        stream.stop()
    hw_ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    hw_switcher = ModeSwitcher(hw_bridge, hw_ble, "http://192.168.1.50:3000")

    mock_proc = MagicMock()
    mock_proc.returncode = 0
    mock_proc.communicate = AsyncMock(return_value=(b"ok", b""))

    with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=mock_proc)) as sub_mock:
        res = await hw_switcher.switch_to_stock()
        assert res["status"] == "success"
        assert hw_bridge.state == "STOCK_MODE"
        stock_cmd = sub_mock.call_args.args[0]
        assert "pm enable com.tonal.apps.machineclient2.beta" in stock_cmd
        assert "pm enable com.riptlabs.mcb.service" in stock_cmd
        assert "pm enable com.tonal.app" in stock_cmd

    hw_bridge._controller = fake_ctrl
    stream2 = _SampleStream(fake_ctrl, device_enabled=False)
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=mock_proc)) as sub_mock:
            custom_res = await hw_switcher.switch_to_custom()
            assert custom_res["status"] == "success"
            teardown_cmd = sub_mock.call_args_list[0].args[0]
            assert "pm disable com.riptlabs.mcb.service" in teardown_cmd
            assert "pm disable com.tonal.apps.machineclient2.beta" in teardown_cmd
            assert "pm disable com.tonal.app" in teardown_cmd
    finally:
        stream2.stop()
        await hw_bridge.release_port()


def test_fastapi_rest_and_websocket_integration(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        health = client.get("/health")
        assert health.status_code == 200
        body = health.json()
        assert body["status"] == "ok"
        assert body["mock_mode"] is True
        assert body["mode"] == "CUSTOM"

        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "ping"})
            got_pong = False
            got_telemetry = False
            for _ in range(10):
                msg = ws.receive_json()
                if msg.get("type") == "pong":
                    got_pong = True
                elif msg.get("type") == "telemetry":
                    got_telemetry = True
                if got_pong and got_telemetry:
                    break
            assert got_pong is True
            assert got_telemetry is True

            ws.send_json(
                {
                    "type": "set_weight",
                    "weight_lb": 85,
                    "profile": "chains",
                    "modifier_pct": 25,
                }
            )
            ws.send_json({"type": "enable_weight"})

            saw_enabled = False
            for _ in range(15):
                msg = ws.receive_json()
                if msg.get("type") == "telemetry" and msg.get("weight_enabled"):
                    assert msg["target_weight_lb"] == 85.0
                    assert msg["profile_mode"] == "chains"
                    saw_enabled = True
                    break
            assert saw_enabled is True

            # Trigger simulated BLE emergency_stop via REST
            ble_resp = client.post("/api/mock/ble-event", json={"action": "emergency_stop"})
            assert ble_resp.status_code == 200
            assert daemon_main.motor.weight_enabled is False

        stock_resp = client.post("/api/mode/stock")
        assert stock_resp.status_code == 200
        assert stock_resp.json()["mode"] == "STOCK"

        custom_resp = client.post("/api/mode/custom")
        assert custom_resp.status_code == 200
        assert custom_resp.json()["mode"] == "CUSTOM"

        cal_resp = client.get("/api/calibration")
        assert cal_resp.status_code == 200
        cal_body = cal_resp.json()
        assert cal_body["zero_offsets"] == {"left": 0.0, "right": 0.0}
        assert isinstance(cal_body["bar_tilt_dwell_ms"], int)
        assert cal_body["bar_tilt_dwell_ms"] == 250

        zero_resp = client.post("/api/calibration/zero")
        assert zero_resp.status_code == 200
        assert zero_resp.json()["status"] == "calibrated"

        # Dedicated safety-critical /api/motor/disable endpoint works in mock mode
        asyncio.run(daemon_main.motor.enable_resistance())
        assert daemon_main.motor.weight_enabled is True
        dis_resp = client.post("/api/motor/disable")
        assert dis_resp.status_code == 200
        assert dis_resp.json()["weight_enabled"] is False
        assert daemon_main.motor.weight_enabled is False


def test_mock_endpoints_rejected_on_live_hardware_and_motor_disable_works(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        # Simulate live hardware mode (mock_mode = False, ble = None)
        daemon_main.motor.mock_mode = False
        orig_ble = daemon_main.ble
        daemon_main.ble = None
        try:
            assert client.post("/api/mock/ble-event", json={"action": "toggle_weight"}).status_code == 403
            bar_tilt = client.post("/api/mock/bar-tilt", json={"auto_enable": True, "delta": 48.0})
            assert bar_tilt.status_code == 403
            assert daemon_main.motor.weight_enabled is False
            assert client.post("/api/mock/arm-positions", json={"height_left": 2}).status_code == 403

            # Dedicated /api/motor/disable STILL works when mock_mode=False and ble=None
            daemon_main.motor.weight_enabled = True
            daemon_main.motor.state = "ACTIVE_WEIGHT_ON"
            dis_resp = client.post("/api/motor/disable")
            assert dis_resp.status_code == 200
            assert dis_resp.json()["weight_enabled"] is False
            assert daemon_main.motor.weight_enabled is False
        finally:
            daemon_main.ble = orig_ble
            daemon_main.motor.mock_mode = True


@pytest.mark.asyncio
async def test_swolectl_arm_sensor_packets_and_sync_controller_telemetry():
    # 1. Verify raw 0x1020 / 0x1021 / 0x1025 decoders match swolectl wire format
    assert decode_cart_position(bytes([3, 5])) == (3, 5)
    assert decode_column_rotation(bytes([0, 2, 1, 1])) == (2, False, 1, True)
    # 0x1025: telescope=2, angle=1, side=0 (left), rot_locked=1 (bit 20), both_locked=1 (bit 21)
    left_locked_word = (2) | (1 << 8) | (0 << 16) | (1 << 20) | (1 << 21)
    left_arm = decode_arm_position(left_locked_word.to_bytes(4, "little"))
    assert left_arm["side"] == "left"
    assert left_arm["angle"] == 1
    assert left_arm["is_rotation_locked"] is True
    assert left_arm["is_rotation_and_telescope_locked"] is True

    # Right arm unlocked (bit 21 = 0)
    right_unlocked_word = (2) | (2 << 8) | (1 << 16) | (1 << 20)
    right_arm = decode_arm_position(right_unlocked_word.to_bytes(4, "little"))
    assert right_arm["side"] == "right"
    assert right_arm["angle"] == 2
    assert right_arm["is_rotation_and_telescope_locked"] is False

    # 2. Verify MotorBridge reads live swolectl.Controller attributes (sync API, no read_telemetry_frame)
    class FakeSwolectlController:
        def __init__(self):
            import threading

            self.sample_lock = threading.Lock()  # shared with _SampleStream
            self.brought_up = False
            self.closed = False
            self.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
            self.cart_position = SimpleNamespace(left=1, right=9)
            self.column_rotation = SimpleNamespace(
                left_position=0,
                left_unlocked=True,
                right_position=0,
                right_unlocked=True,
            )
            self.arm_positions = {
                "left": SimpleNamespace(
                    telescope_position=2,
                    rotation_position=37,
                    is_rotation_locked=False,
                    is_rotation_and_telescope_locked=False,
                ),
                "right": SimpleNamespace(
                    telescope_position=6,
                    rotation_position=138,
                    is_rotation_locked=False,
                    is_rotation_and_telescope_locked=False,
                ),
            }
            self.telemetry = SimpleNamespace(
                left_cable_position=12.4,
                right_cable_position=12.6,
                left_cable_speed=5.2,
                right_cable_speed=5.1,
                applied_resistance_lb=45.0,
                rep_count=3,
                device_enabled=True,
            )

        def bring_up(self):
            self.brought_up = True

        def enable_resistance(self):
            with self.sample_lock:
                self.telemetry.device_enabled = True

        def disable_resistance(self):
            with self.sample_lock:
                self.telemetry.device_enabled = False

        def close(self):
            self.closed = True

    ctrl = FakeSwolectlController()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    stream = _SampleStream(ctrl, lock=ctrl.sample_lock)
    try:
        await bridge.initialize()
    finally:
        stream.stop()
    assert ctrl.brought_up is True
    assert bridge.state == "IDLE_WEIGHT_OFF"
    assert ctrl.telemetry.device_enabled is False  # the bring-up disengaged first
    ctrl.telemetry.device_enabled = True  # weight on again for the frame checks below

    # Simulate live Tonal V1 0x1021 raw wire format (from libmcb-service.so @ 0x4d328):
    # [left_unlk, left_R, right_unlk, right_R]
    bridge._on_swolectl_frame(
        SimpleNamespace(message_type=MSG_COLUMN_ROTATION, payload=bytes.fromhex("00010003"), source=2)
    )
    frame = bridge._build_frame_from_swolectl()
    assert frame.arm_positions.height == {"left": 1, "right": 9}
    assert frame.arm_positions.rotation == {
        "left": 1,
        "right": 3,
        "left_unlocked": False,
        "right_unlocked": False,
    }
    assert frame.arm_positions.angle == {"left": 1, "right": 5}
    assert frame.rep_count == 3
    assert frame.applied_resistance_lb == 45.0

    # Verify live capture: Left=5, Right=3 -> 00050003
    bridge._on_swolectl_frame(
        SimpleNamespace(message_type=MSG_COLUMN_ROTATION, payload=bytes.fromhex("00050003"), source=2)
    )
    frame_r53 = bridge._build_frame_from_swolectl()
    assert frame_r53.arm_positions.rotation["left"] == 5
    assert frame_r53.arm_positions.rotation["right"] == 3

    # 0x2003 button frames (Tonal V1, fw 5.2.18.0): [8] = (button << 4) | event (1=press, 3=release),
    # [9] = 0x01/0x00 for handles + bar button, 0x21/0x20 for the arm rotation-release button.
    btn_events = []
    bridge.register_ble_button_callback(lambda ev: btn_events.append(ev))

    def send_button(hex_payload: str) -> None:
        bridge._last_mcb_button_ts = 0.0  # bypass the 0.4 s debounce between test frames
        bridge._on_swolectl_frame(
            SimpleNamespace(message_type=0x2003, payload=bytes.fromhex(hex_payload), source=2)
        )

    # Arm rotation-release button (adjusting an arm): press + release must NOT toggle weight
    send_button("ed232000c800030001210000fe130100fe130100")
    send_button("ed232000c8000300032000009815010098150100")
    send_button("ed232000c800030002210000a0150100a0150100")
    assert btn_events == []

    # Handle button 1 (one end): press toggles, release does not
    send_button("aabbcc002c01030001010000ffffffff65010000")
    send_button("aabbcc002c010300030000001101000065010000")
    assert len(btn_events) == 1
    assert btn_events[0]["action"] == "toggle_weight"

    # Handle button 2 (other end, [8] = 0x11 press / 0x13 release): also toggles, like the stock app
    send_button("aabbcc002c01030011010000ffffffff65010000")
    send_button("aabbcc002c010300130000001101000065010000")
    assert len(btn_events) == 2

    # Bar button press toggles
    send_button("ddeeff004c040200010100002505000025050000")
    assert len(btn_events) == 3

    # Simulate physical user unlocking right arm telescope/rotation pin (raw_flags bit 20/21 set)
    ctrl.arm_positions["right"].is_rotation_locked = True
    ctrl.arm_positions["right"].is_rotation_and_telescope_locked = True
    frame_unlk = bridge._build_frame_from_swolectl()
    assert frame_unlk.arm_positions.rotation["left_unlocked"] is False
    assert frame_unlk.arm_positions.rotation["right_unlocked"] is True

    # Simulate raw packet updates (0x1021 wire format: [left_unlk, left_pos, right_unlk, right_pos])
    bridge.update_hardware_arm_packet(MSG_CART_POSITION, bytes([4, 4]))
    bridge.update_hardware_arm_packet(MSG_COLUMN_ROTATION, bytes([1, 3, 0, 3]))
    bridge.update_hardware_arm_packet(MSG_ARM_POSITION, left_locked_word.to_bytes(4, "little"))
    assert bridge._hardware_arm_positions.height == {"left": 4, "right": 4}
    assert bridge._hardware_arm_positions.rotation["left_unlocked"] is True
    assert bridge._hardware_arm_positions.rotation["right_unlocked"] is False

    # Verify NaN and Infinity resistance are rejected by safety bounds
    with pytest.raises(ValueError, match="Non-finite"):
        await bridge.set_target_weight(float("nan"))
    with pytest.raises(ValueError, match="Non-finite"):
        await bridge.set_target_weight(float("inf"))

    await bridge.release_port()
    assert ctrl.closed is True


def test_arm_angle_detent_folded_is_distinct_from_pointing_down():
    # Tonal V1 (fw 5.2.18.0) detents: 1 = folded, 2 = down ... 6 = up, 0 = between
    assert decode_telescope_angle_notch(1) == ANGLE_FOLDED == 0
    assert decode_telescope_angle_notch(2) == 1
    assert decode_telescope_angle_notch(4) == 3
    assert decode_telescope_angle_notch(6) == 5
    assert decode_telescope_angle_notch(7) == 5
    assert decode_telescope_angle_notch(0) is None


@pytest.mark.asyncio
async def test_swolectl_folded_arm_reports_angle_zero_and_between_keeps_last():
    arms = {
        side: SimpleNamespace(
            telescope_position=2,
            rotation_position=36,
            is_rotation_locked=False,
            is_rotation_and_telescope_locked=False,
        )
        for side in ("left", "right")
    }
    ctrl = SimpleNamespace(
        cart_position=SimpleNamespace(left=1, right=1),
        column_rotation=None,
        arm_positions=arms,
    )
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    assert bridge._read_swolectl_arm_positions().angle == {"left": 1, "right": 1}

    arms["left"].telescope_position = 1  # folded
    arms["right"].telescope_position = 0  # between detents
    assert bridge._read_swolectl_arm_positions().angle == {"left": 0, "right": 1}

    # Raw 0x1025 packet path: folded left arm (detent 1, degrees byte 4)
    folded_word = (1) | (4 << 8) | (0 << 16)
    bridge.update_hardware_arm_packet(MSG_ARM_POSITION, folded_word.to_bytes(4, "little"))
    assert bridge._hardware_arm_positions.angle["left"] == 0


def test_cached_arm_positions_keep_real_rotation_and_folded_angle(tmp_path):
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=SimpleNamespace())
    bridge._arm_cache_path = tmp_path / "arms.json"
    bridge._arm_cache_path.write_text(
        '{"height": {"left": 9, "right": 1}, "rotation": {"left": 5, "right": 4},'
        ' "angle": {"left": 0, "right": 3}}',
        encoding="utf-8",
    )
    arms = bridge._load_cached_arm_positions()
    assert (arms.rotation.left, arms.rotation.right) == (5, 4)
    assert arms.angle == {"left": 0, "right": 3}


def test_librespot_bridge_endpoints(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        st = client.get("/api/spotify/status")
        assert st.status_code == 200
        body = st.json()
        assert body["device_name"] == "Tonal Speakers"
        assert body["pcm_stream_port"] == 41478

        auth_res = client.post("/api/spotify/auth", json={"access_token": "mock-keymaster-token"})
        assert auth_res.status_code == 200
        assert auth_res.json()["authenticated_user"] == "mock-spotify-user"

        wake_res = client.post("/api/spotify/wake")
        assert wake_res.status_code == 200
        assert wake_res.json()["running"] is True


async def test_inactivity_auto_cutoff_disables_resistance():
    cfg = make_test_config(mock_mode=True)
    cfg.setdefault("safety", {})["inactivity_cutoff_sec"] = 45.0
    bridge = MotorBridge(cfg)
    bridge.state = "IDLE_WEIGHT_OFF"
    events = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))

    await bridge.enable_resistance()
    assert bridge.weight_enabled is True

    # First check establishes baseline cable position
    assert await bridge._check_inactivity_safety(10.0, 10.0, 0.0, 0.0) is False
    assert bridge.weight_enabled is True

    # Simulate 46 seconds elapsed with stationary cables -> must auto-disengage
    bridge._last_cable_activity_ts -= 46.0
    assert await bridge._check_inactivity_safety(10.2, 10.1, 0.0, 0.0) is True
    assert bridge.weight_enabled is False
    assert any(ev.get("reason") == "INACTIVITY_AUTO_CUTOFF" for ev in events)


async def test_maintenance_lock_disengages_and_blocks_enable():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    bridge.state = "IDLE_WEIGHT_OFF"
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True

    res = await bridge.set_maintenance_lock(True)
    assert res["maintenance_locked"] is True
    assert res["weight_enabled"] is False
    assert bridge.weight_enabled is False

    with pytest.raises(RuntimeError, match="maintenance lock"):
        await bridge.enable_resistance()

    await bridge.set_maintenance_lock(False)
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True


# --- Motor serial link loss (Tonal V1 fw 5.2.18.0: the board resets its USB link after ~3 s of
# host silence and re-enumerates; the old serial handle then fails every write with EIO) --------

import threading

import src.motor_bridge as motor_bridge_mod
from swolectl.controller import ControllerError


_LINK_FAKES: list = []


@pytest.fixture(autouse=True)
def _stop_link_fake_readers():
    """Stop every fake reader thread a test created, including replacements the bridge never got."""
    yield
    while _LINK_FAKES:
        fake = _LINK_FAKES.pop()
        fake._stop.set()
        fake._thread.join(timeout=1.0)


class LinkFakeController:
    """swolectl-like sync controller whose serial link can be 'reset'.

    Its reader thread starts streaming samples in __init__, so seed the board's latch with
    `latch_on`, not by mutating `telemetry` afterwards: the reader rebuilds the sample from a copy
    and can overwrite an unlocked change. Later changes go through _new_sample() (under the lock).
    """

    def __init__(self, name: str, log: list, latch_on: bool = False):
        self.name = name
        self.log = log
        self.broken = False
        self.closed = False
        self.disable_takes_effect = True  # False: the board keeps reporting its latch on
        self.sends_samples = True  # False: no telemetry arrives after open (stale last sample)
        self.configured_profile = object()
        self.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
        self.telemetry = SimpleNamespace(
            left_cable_position=10.0,
            right_cable_position=10.0,
            left_cable_speed=0.0,
            right_cable_speed=0.0,
            applied_resistance_lb=0.0,
            rep_count=0,
            device_enabled=latch_on,
        )
        self._sample_lock = threading.Lock()
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._stream_samples, daemon=True)
        self._thread.start()
        _LINK_FAKES.append(self)

    def _stream_samples(self) -> None:
        """The reader thread: the board streams motor telemetry at about 50 Hz."""
        while not self._stop.wait(0.02):
            self._new_sample()

    @property
    def is_open(self) -> bool:
        return not self.closed

    def _write(self, what: str) -> None:
        self.log.append((self.name, what))
        if self.broken:
            raise OSError(5, "write failed: [Errno 5] I/O error")

    def break_link(self) -> None:
        """Board reset its USB link: the reader thread exits, writes fail with EIO."""
        self.broken = True
        self._stop.set()
        self._thread.join(timeout=1.0)

    def bring_up(self):
        self.log.append((self.name, "bring_up"))

    def _new_sample(self, **changes) -> None:
        """A new telemetry sample (swolectl decodes a new MotorTelemetry object per frame)."""
        with self._sample_lock:
            if self.sends_samples:
                self.telemetry = SimpleNamespace(**dict(vars(self.telemetry), **changes))

    def enable_resistance(self):
        self._write("enable_resistance")
        self._new_sample(device_enabled=True, applied_resistance_lb=20.0)

    def disable_resistance(self):
        self._write("disable_resistance")
        if self.disable_takes_effect:
            self._new_sample(device_enabled=False, applied_resistance_lb=0.0)
        else:
            self._new_sample()

    def close(self):
        self.log.append((self.name, "close"))
        self.closed = True
        self._stop.set()


async def _wait_for(pred, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return True
        await asyncio.sleep(0.02)
    return pred()


async def test_motor_link_loss_reports_refuses_then_reconnects_disengaging_first(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log)
    reconnect_allowed = {"ok": False}
    factory_ports = []

    def factory(port: str):
        factory_ports.append(port)
        if not reconnect_allowed["ok"]:
            raise OSError(2, "No such file or directory: device still re-enumerating")
        return second

    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    bridge = MotorBridge(cfg, controller=first, controller_factory=factory)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        assert await _wait_for(
            lambda: any(e.get("type") == "telemetry" and e.get("weight_enabled") for e in events)
        )

        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        ), "link loss was not detected"
        lost_at = next(i for i, e in enumerate(events) if e.get("reason") == "MOTOR_LINK_LOST")
        assert bridge.state == "FAULT"

        # While down: commands are refused with a clear error, nothing is queued
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.enable_resistance()
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.toggle_resistance()
        with pytest.raises(ValueError, match="link lost"):
            await bridge.set_target_weight(10.0)
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.disable_resistance()

        # Reconnect keeps retrying until the device is back; outage telemetry is never stale
        assert await _wait_for(lambda: len(factory_ports) >= 2)
        after = [e for e in events[lost_at:] if e.get("type") == "telemetry"]
        assert after, "no telemetry during the outage"
        assert all(e["weight_enabled"] is False and e["applied_resistance_lb"] == 0.0 for e in after)
        assert all(e.get("link_lost") is True for e in after)

        reconnect_allowed["ok"] = True
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        ), "link was not restored"

        assert first.closed is True
        new_calls = [what for name, what in log if name == "new"]
        assert new_calls[:2] == ["bring_up", "disable_resistance"]
        assert "enable_resistance" not in new_calls
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert sum(1 for e in events if e.get("reason") == "MOTOR_LINK_LOST") == 1

        # Normal operation resumes on the new link
        await bridge.enable_resistance()
        assert ("new", "enable_resistance") in log
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_single_io_error_is_not_link_loss_but_repeated_ones_are():
    reads = {"fail": 1}

    async def read_telemetry_frame():
        if reads["fail"] != 0:
            if reads["fail"] > 0:
                reads["fail"] -= 1
            raise OSError(5, "read failed: [Errno 5] I/O error")
        return {}

    ctrl = MagicMock()
    ctrl.get_board_info = None
    ctrl.bring_up = AsyncMock()
    ctrl.close = AsyncMock()
    ctrl.read_telemetry_frame = read_telemetry_frame
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    stream = _SampleStream(ctrl, device_enabled=False)
    try:
        await bridge.initialize()
    finally:
        stream.stop()
    try:
        await asyncio.sleep(0.4)  # one transient error, then normal frames
        assert not any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        assert bridge.state == "IDLE_WEIGHT_OFF"

        reads["fail"] = -1  # fail forever
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))
        assert bridge.state == "FAULT"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


# --- Link loss vs. the WebSocket-cleanup and BLE-button paths (review on PR #21) ------------------

import json


def test_ws_cleanup_survives_disengage_refused_during_link_loss(monkeypatch, caplog):
    """While the motor link is down, disable_resistance() raises. The WebSocket disconnect and
    error cleanups must log that, not crash the handler, and must not mark the weight as off."""
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        bridge = daemon_main.motor
        try:
            for trigger in ("disconnect", "bad_message"):
                caplog.clear()
                with client.websocket_connect("/ws") as ws:
                    ws.send_json({"type": "ping"})
                    for _ in range(20):
                        if ws.receive_json().get("type") == "pong":
                            break
                    # Live-hardware rules, link down, weight engaged
                    bridge.mock_mode = False
                    bridge._link_lost = True
                    bridge.weight_enabled = True
                    if trigger == "bad_message":
                        ws.send_text("not json")  # -> the generic `except Exception` cleanup
                # Leaving the block closes the client; the TestClient re-raises here any
                # exception that escaped the server-side handler.
                assert bridge.weight_enabled is True, trigger  # never claimed off while down
                assert any(
                    "Safety disengage after WebSocket client" in r.getMessage()
                    for r in caplog.records
                ), trigger
        finally:
            bridge._link_lost = False
            bridge.weight_enabled = False
            bridge.mock_mode = True


async def test_ble_buttons_during_link_loss_are_broadcast_and_reconnect_disengages(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log)
    reconnect_allowed = {"ok": False}

    def factory(port: str):
        if not reconnect_allowed["ok"]:
            raise OSError(2, "No such file or directory: device still re-enumerating")
        return second

    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=factory,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    await bridge.initialize()
    try:
        await bridge.enable_resistance()
        first.break_link()
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))
        writes_before = len(log)

        for action in ("emergency_stop", "toggle_weight"):
            await daemon_main.handle_ble_event(
                {"type": "handle_event", "action": action, "source": "ble"}
            )
        assert [b["action"] for b in broadcasts] == ["emergency_stop", "toggle_weight"]
        assert bridge.weight_enabled is True  # refused, so not claimed off while the link is down
        assert log[writes_before:] == []  # nothing was written to the dead link

        reconnect_allowed["ok"] = True
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        )
        new_calls = [what for name, what in log if name == "new"]
        assert new_calls[:2] == ["bring_up", "disable_resistance"]
        assert "enable_resistance" not in new_calls  # the refused toggle is not replayed
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_release_port_and_initialize_do_not_inherit_stale_link_lost(monkeypatch):
    # The telemetry loop never reconnects by itself here, so only release_port()/initialize() act.
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    made: list = []

    def factory(port: str):
        ctrl = LinkFakeController("c%d" % len(made), log)
        made.append(ctrl)
        return ctrl

    first = LinkFakeController("first", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=factory,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))

    def lost_count() -> int:
        return sum(1 for e in events if e.get("reason") == "MOTOR_LINK_LOST")

    await bridge.initialize()
    try:
        # 1. switch_to_stock() -> switch_to_custom() during an outage: release_port, initialize
        first.break_link()
        assert await _wait_for(lambda: lost_count() == 1)
        await bridge.release_port()
        assert bridge._link_lost is False
        assert bridge._link_io_errors == 0
        assert bridge.state == "STOCK_MODE"

        mark = len(events)
        await bridge.initialize()
        assert await _wait_for(
            lambda: sum(1 for e in events[mark:] if e.get("type") == "telemetry") >= 3
        )
        assert not any(e.get("link_lost") for e in events[mark:])
        assert lost_count() == 1
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge._controller is made[0] and made[0].closed is False

        # 2. initialize() while still link-lost (no release_port, e.g. /api/mode/custom):
        #    goes through the reconnect path, so the new link's first command is a disengage.
        made[0].break_link()
        assert await _wait_for(lambda: lost_count() == 2)
        await bridge.initialize()
        assert bridge._link_lost is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert made[0].closed is True
        assert [what for name, what in log if name == "c1"][:2] == ["bring_up", "disable_resistance"]
        mark = len(events)
        assert await _wait_for(
            lambda: sum(1 for e in events[mark:] if e.get("type") == "telemetry") >= 3
        )
        assert not any(e.get("link_lost") for e in events[mark:])
        assert lost_count() == 2
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_initialize_waiting_on_reconnect_fails_if_release_port_runs_first(monkeypatch):
    # The telemetry loop never reconnects by itself here, so only release_port()/initialize() act.
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    first = LinkFakeController("first", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: LinkFakeController("unexpected", log),
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    first.break_link()
    assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))

    # Stock handoff (release_port) and a custom switch (initialize) race during the outage.
    # asyncio.Lock is FIFO: release_port queues on _cmd_lock first, then initialize() sees
    # _link_lost still set and queues behind it inside _try_reconnect().
    await bridge._cmd_lock.acquire()
    release = asyncio.ensure_future(bridge.release_port())
    await asyncio.sleep(0.05)
    init = asyncio.ensure_future(bridge.initialize())
    await asyncio.sleep(0.05)
    assert not release.done() and not init.done()
    bridge._cmd_lock.release()

    await release
    with pytest.raises(RuntimeError, match="port was released"):
        await init
    # Still in Stock mode with the port released: no controller, no telemetry loop, no new link.
    assert bridge.state == "STOCK_MODE"
    assert bridge._controller is None
    assert bridge._loop_task is None
    assert not any(name == "unexpected" for name, _ in log)


@pytest.mark.parametrize("lost_during", ["profile", "enable"])
async def test_link_lost_during_enable_keeps_fault_and_skips_later_writes(monkeypatch, lost_during):
    """The telemetry loop declares link loss without _cmd_lock, so it can happen while
    enable_resistance() waits on the profile write or the enable write (worker threads)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    ctrl.configured_profile = None  # enable_resistance() has to send the profile first

    def lose_reader_and_wait():
        # The reader thread exits but the transport still accepts writes; the bridge's
        # telemetry loop notices the dead reader while this write is still "in flight".
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)
        time.sleep(0.3)

    def configure_resistance(profile):
        ctrl._write("configure_resistance")
        if lost_during == "profile":
            lose_reader_and_wait()
        ctrl.configured_profile = profile

    real_enable = ctrl.enable_resistance

    def enable_resistance():
        real_enable()
        if lost_during == "enable":
            lose_reader_and_wait()

    ctrl.configure_resistance = configure_resistance
    ctrl.enable_resistance = enable_resistance

    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        with pytest.raises(RuntimeError, match="link lost"):
            await bridge.enable_resistance()
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        assert bridge.state == "FAULT"  # not overwritten with ACTIVE_WEIGHT_ON
        if lost_during == "profile":
            assert ("ctrl", "enable_resistance") not in log  # nothing sent after the loss
            assert bridge.weight_enabled is False
        else:
            # The enable write went out, so the weight counts as possibly engaged (as for a loss
            # with weight on) until the reconnect's disengage-first clears it.
            assert bridge.weight_enabled is True
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.parametrize(
    "failure",
    [
        "link_lost_then_raises",
        "link_lost_then_runtime_error",
        "write_raises_eio",
        "short_write",
        "write_raises_eio_disengage_fails",
        "refused_before_write",
    ],
)
async def test_enable_that_raises_after_a_possible_send_counts_weight_as_on(monkeypatch, failure):
    """An enable call that raises after its write may have reached the board (link lost under
    it, or an I/O error from the write) enters FAULT with the weight counted as possibly on.
    While the link is still usable a disengage is sent at once; only if it succeeds is the weight
    counted off (FAULT stays). A refusal raised before anything is written (swolectl's
    SafetyError) changes nothing."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    def disable_fails():
        log.append(("ctrl", "disable_resistance"))
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def enable_resistance():
        if failure == "refused_before_write":
            raise RuntimeError("motor-controller firmware is unknown")  # SafetyError's base
        log.append(("ctrl", "enable_resistance"))  # the bytes went out...
        if failure == "short_write":
            raise ControllerError("short write: 7/18")  # part of the frame went out
        if failure.startswith("link_lost_then"):
            # ...the reader exits and the telemetry loop declares the loss while the call is
            # still in flight, then the call fails.
            ctrl._stop.set()
            ctrl._thread.join(timeout=1.0)
            time.sleep(0.3)
        if failure == "link_lost_then_runtime_error":
            raise RuntimeError("not an I/O error")  # only the declared link loss says "maybe sent"
        raise OSError(5, "write failed: [Errno 5] I/O error")

    ctrl.enable_resistance = enable_resistance
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()  # startup sends its own confirmed disengage first
    if failure == "write_raises_eio_disengage_fails":
        ctrl.disable_resistance = disable_fails
    try:
        mark = len(log)
        with pytest.raises((OSError, RuntimeError)):
            await bridge.enable_resistance()
        writes = [what for _name, what in log[mark:]]
        if failure == "refused_before_write":
            assert bridge.weight_enabled is False
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert "disable_resistance" not in writes
        elif failure in ("write_raises_eio", "short_write"):
            # The reader is still alive, so the fail-safe disengage goes out right after the
            # failed enable, and its success counts the weight off. FAULT stays.
            assert writes[-2:] == ["enable_resistance", "disable_resistance"]
            assert bridge.weight_enabled is False
            assert bridge.state == "FAULT"
        else:
            assert bridge.weight_enabled is True  # possibly engaged until a disengage clears it
            assert bridge.state == "FAULT"  # never ACTIVE_WEIGHT_ON, and enable stays refused
        if failure == "write_raises_eio_disengage_fails":
            assert writes[-2:] == ["enable_resistance", "disable_resistance"]
        if failure.startswith("link_lost_then"):
            assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
            assert "disable_resistance" not in writes  # not on the dead link; the reconnect does it
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_failed_enable_and_failed_failsafe_disengage_leave_the_guard_retrying(monkeypatch):
    """A failed enable write that reached the board (latch on) is followed by a fail-safe disengage
    that fails too, on a link that stays up. weight_enabled True in FAULT only means "possibly
    on", so the uncommanded-engage guard still retries the disengage while the board reports its
    latch on, instead of taking it as commanded. FAULT stays."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    real_enable, real_disable = ctrl.enable_resistance, ctrl.disable_resistance

    def enable_eio_once():
        ctrl.enable_resistance = real_enable
        real_enable()  # reached the board: its latch reads on
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def disable_eio_once():  # the fail-safe disengage right after it fails too; the link stays up
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        ctrl.enable_resistance = enable_eio_once
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.enable_resistance()
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert ctrl.telemetry.device_enabled is True and bridge._link_lost is False
        bridge.update_heartbeat()  # a kiosk keeps the watchdog fed
        # Both the board's latch and the bridge's bookkeeping: the fake publishes the latch off
        # in the executor thread before _disable_resistance_unlocked() resumes.
        assert await _wait_for(
            lambda: ctrl.telemetry.device_enabled is False and bridge.weight_enabled is False,
            timeout=3.0,
        )
        writes = [what for _name, what in log if what != "bring_up"]
        assert writes[-3:] == ["enable_resistance", "disable_resistance", "disable_resistance"]
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        assert bridge.weight_enabled is False
        assert bridge.state == "FAULT"  # only a confirmed re-init clears FAULT
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.parametrize("board", ["confirms_off", "latch_stays_on"])
async def test_switch_to_custom_after_a_failed_enable_disengages_first(monkeypatch, board):
    """FAULT with weight_enabled True after a failed enable and a failed fail-safe disengage, on a
    link that stays up. Switch to Custom Mode re-inits that live link: it must disengage and see
    the board report off before IDLE_WEIGHT_OFF. If the board doesn't, FAULT and the "possibly
    on" flag stay, so the uncommanded-engage guard keeps retrying."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    real_enable, real_disable = ctrl.enable_resistance, ctrl.disable_resistance

    def enable_eio_once():
        ctrl.enable_resistance = real_enable
        real_enable()  # reached the board: its latch reads on
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def disable_eio_once():  # the fail-safe disengage right after it fails too; the link stays up
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    # Keep the guard out of the switch, so only the re-init can turn the weight off.
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)
    await bridge.initialize()
    try:
        ctrl.enable_resistance = enable_eio_once
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.enable_resistance()
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert ctrl.telemetry.device_enabled is True and bridge._link_lost is False
        if board == "latch_stays_on":
            ctrl.disable_takes_effect = False
        ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
        switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
        proc = MagicMock()
        proc.returncode = 0
        proc.communicate = AsyncMock(return_value=(b"", b""))
        mark = len(log)
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ):
            res = await switcher.switch_to_custom()
        writes = [what for _name, what in log[mark:] if what != "bring_up"]
        assert writes[:1] == ["disable_resistance"]  # the re-init disengages first
        if board == "confirms_off":
            assert res["status"] == "success"
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert bridge.weight_enabled is False
            assert ctrl.telemetry.device_enabled is False
            return
        assert res["status"] == "error" and "resistance off" in res["message"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # still possibly on
        # The guard keeps retrying the disengage while the board reports its latch on.
        monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 0.5)
        bridge.update_heartbeat()
        retries = len(log)
        assert await _wait_for(
            lambda: ("ctrl", "disable_resistance") in log[retries:], timeout=4.0
        ), "the uncommanded-engage guard stopped retrying"
        assert bridge.state == "FAULT"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.parametrize("board", ["latch_still_on", "no_new_sample"])
async def test_reconnect_waits_for_board_to_report_resistance_off(monkeypatch, board):
    """The outage only ends once a telemetry sample received after the reconnect disengage
    shows the board's own enable latch off; otherwise that link is closed and retried."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    bad = LinkFakeController("bad", log, latch_on=(board == "latch_still_on"))
    if board == "latch_still_on":
        bad.disable_takes_effect = False
    else:
        bad.sends_samples = False  # the last sample says off, but nothing new after the disengage
    good = LinkFakeController("good", log)
    replacements = [bad, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    events: list = []
    restored_on: list = []

    def on_event(ev):
        events.append(ev)
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append((bridge._controller.name, ev.get("disengaged")))

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == [("good", True)]  # never restored on the unconfirmed link
        assert bad.closed is True
        assert [what for name, what in log if name == "bad"][:2] == ["bring_up", "disable_resistance"]
        assert [what for name, what in log if name == "good"][:2] == ["bring_up", "disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_reconnect_ignores_an_off_sample_received_while_the_disengage_is_pending(monkeypatch):
    """A sample that arrives while the disengage write is still pending says nothing about that
    write. Only a sample received after the write completes may end the outage."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    pending = LinkFakeController("pending", log, latch_on=True)  # latch on when the link opens

    def disable_resistance():
        pending._write("disable_resistance")
        # An "off" frame arrives while the write is still pending, then nothing more.
        pending._new_sample(device_enabled=False, applied_resistance_lb=0.0)
        pending.sends_samples = False
        time.sleep(0.05)

    pending.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [pending, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # never restored on the unconfirmed link
        assert pending.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_reconnect_needs_the_latch_off_across_the_settle_window(monkeypatch):
    """Frames arrive in batches up to ~100 ms old, so an off sample right after the disengage
    write can predate the board applying it. A sample with the latch on inside the settle window
    means the disengage is not confirmed on that link."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    flaky = LinkFakeController("flaky", log, latch_on=True)

    def disable_resistance():
        flaky._write("disable_resistance")
        flaky._new_sample(device_enabled=False, applied_resistance_lb=0.0)
        # Off samples for ~60 ms after the write, then the latch reads on again and stays on.
        threading.Timer(0.06, lambda: flaky._new_sample(device_enabled=True)).start()

    flaky.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [flaky, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # never restored on the link whose latch came back on
        assert flaky.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task



async def test_reconnect_needs_fresh_samples_to_finish_the_settle_window(monkeypatch):
    """The window is only accepted on a fresh off sample. If the board sends a few off samples and
    then goes quiet, the latch has not been shown off for the whole window: no restore on that
    link (the deadline passes and the next link is tried)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    class GoesQuiet(LinkFakeController):
        """After the disengage: 8 off samples (~160 ms at 50 Hz, well inside the 0.25 s window,
        enough for the 3-sample minimum), then no telemetry at all."""

        after_disengage = None

        def _new_sample(self, **changes) -> None:
            if self.after_disengage is not None:
                if self.after_disengage >= 8:
                    return
                self.after_disengage += 1
            super()._new_sample(**changes)

    log: list = []
    first = LinkFakeController("old", log)
    quiet = GoesQuiet("quiet", log, latch_on=True)

    def disable_resistance():
        quiet._write("disable_resistance")
        quiet.after_disengage = 0
        quiet._new_sample(device_enabled=False, applied_resistance_lb=0.0)

    quiet.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [quiet, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # never restored on the link that went quiet
        assert quiet.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


def _scripted_latch_wait(monkeypatch, script):
    """Run _wait_for_board_resistance_off() against a frame tap on a fake clock.

    `script` maps each of the wait loop's sleeps (0, 1, 2, ...) to a list of steps run during
    that sleep: ("at", t) moves the clock to t, ("off",) / ("on",) delivers one motor telemetry
    frame with that latch at the current clock. ("stored", "off") only stores the frame in
    `telemetry`, and ("tap",) then calls the tap for it, like swolectl's _handle() does in two
    steps. A sleep with no entry advances the clock 20 ms. "baseline": "off" stores a frame in
    `telemetry` before the wait and passes it as the sample read right after the write.
    Returns the coroutine; the clock starts at 0.0.
    """
    clock = [0.0]
    monkeypatch.setattr(
        motor_bridge_mod, "time", SimpleNamespace(monotonic=lambda: clock[0], time=time.time)
    )
    ctrl = SimpleNamespace(telemetry=None)
    baseline = None
    if "baseline" in script:
        baseline = ctrl.telemetry = SimpleNamespace(device_enabled=(script["baseline"] == "on"))
    tap = motor_bridge_mod._LatchSampleTap(ctrl)
    tap.start()

    def run(steps):
        for step in steps:
            if step[0] == "at":
                clock[0] = step[1]
            elif step[0] == "stored":
                ctrl.telemetry = SimpleNamespace(device_enabled=(step[1] == "on"))
            elif step[0] == "tap":
                tap.on_frame(SimpleNamespace(message_type=motor_bridge_mod.MSG_MOTOR_TELEMETRY))
            else:
                ctrl.telemetry = SimpleNamespace(device_enabled=(step[0] == "on"))
                tap.on_frame(SimpleNamespace(message_type=motor_bridge_mod.MSG_MOTOR_TELEMETRY))

    real_sleep = asyncio.sleep
    sleeps = [0]

    async def fake_sleep(_delay):
        steps = script.get(sleeps[0])
        sleeps[0] += 1
        if steps is None:
            clock[0] += 0.02
            steps = script.get("every", [])
        run(steps)
        await real_sleep(0)

    run(script.get("before", []))
    monkeypatch.setattr(motor_bridge_mod.asyncio, "sleep", fake_sleep)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0))
    return bridge._wait_for_board_resistance_off(ctrl, baseline, tap), clock


async def test_settle_window_is_measured_from_frame_receipt_times(monkeypatch):
    """The settle window is how long the frames themselves span, not how long the event loop took
    to drain them. Three off frames received within 40 ms, drained late after an event-loop stall
    and followed by silence, do not confirm the latch off."""
    wait, _clock = _scripted_latch_wait(
        monkeypatch,
        {
            "before": [("at", 0.02), ("off",)],
            # The loop stalls: two more off frames arrive at 40 and 60 ms, then telemetry stops,
            # and the loop only drains them at 320 ms.
            0: [("at", 0.04), ("off",), ("at", 0.06), ("off",), ("at", 0.32)],
        },
    )
    with pytest.raises(RuntimeError, match="did not report resistance off"):
        await wait


async def test_settle_window_does_not_count_a_polled_frame_again_when_the_tap_takes_over(
    monkeypatch,
):
    """swolectl stores a frame in `telemetry` before it calls the tap, so polling can count a frame
    that the tap then delivers again. Two distinct off frames 0.3 s apart, the first one polled
    and then tapped, are not three samples: with telemetry stopping after them, no confirmation."""
    wait, _clock = _scripted_latch_wait(
        monkeypatch,
        {
            # Off frame 1 is stored, and the first pass polls it before the tap is called.
            "before": [("stored", "off")],
            # Then the tap gets frame 1, and off frame 2 arrives 0.3 s later. Telemetry stops.
            0: [("tap",), ("at", 0.3), ("off",)],
        },
    )
    with pytest.raises(RuntimeError, match="did not report resistance off"):
        await wait


async def test_settle_window_does_not_count_the_baseline_frame_when_its_callback_comes_late(
    monkeypatch,
):
    """The frame read from `telemetry` right after the write is the baseline: it says nothing
    about the write. swolectl stores a frame before it calls the tap, so the baseline's callback
    can arrive after the capture started. It must not count: two fresh off frames 0.26 s apart
    are not three samples, and with telemetry stopping after them there is no confirmation."""
    wait, _clock = _scripted_latch_wait(
        monkeypatch,
        {
            "baseline": "off",  # stored before the capture started, its callback still pending
            0: [("tap",), ("at", 0.1), ("off",), ("at", 0.36), ("off",)],
        },
    )
    with pytest.raises(RuntimeError, match="did not report resistance off"):
        await wait


async def test_settle_window_completes_on_continuous_off_frames(monkeypatch):
    """With an off frame every 20 ms the window completes once the frames span the settle time."""
    wait, clock = _scripted_latch_wait(
        monkeypatch, {"before": [("off",)], "every": [("off",)]}
    )
    await wait
    assert motor_bridge_mod.LINK_DISENGAGE_SETTLE_SEC <= clock[0] < 0.4


class BatchedLinkFake(LinkFakeController):
    """A link whose reader decodes frames in batches, like swolectl's read(512): `telemetry` only
    ever shows the last frame of a batch, while frame callbacks see every frame."""

    def __init__(self, name: str, log: list, latch_on: bool = False):
        # Re-entrant: a frame callback reads `telemetry` while _new_sample() holds the lock.
        self._batch_lock = threading.RLock()
        self._telemetry = None
        self._callbacks: list = []
        self.latch_on_inside_batches = False
        self._ticks = 0
        super().__init__(name, log, latch_on=latch_on)

    @property
    def telemetry(self):
        with self._batch_lock:
            return self._telemetry

    @telemetry.setter
    def telemetry(self, value):
        with self._batch_lock:
            self._telemetry = value

    def add_frame_callback(self, callback):
        self._callbacks.append(callback)

    def _emit(self, **changes) -> None:
        """One frame: store its sample, then call the callbacks (as swolectl's _handle() does).
        Caller holds _batch_lock."""
        self._telemetry = SimpleNamespace(**dict(vars(self._telemetry), **changes))
        frame = SimpleNamespace(message_type=0x1024, payload=b"")
        for callback in tuple(self._callbacks):
            callback(frame)

    def _new_sample(self, **changes) -> None:
        if not self.sends_samples:
            return
        with self._batch_lock:
            self._ticks += 1
            if self.latch_on_inside_batches and self._ticks % 3 == 0:
                # One read decodes [latch on, latch off]: polling only ever sees the off frame.
                self._emit(device_enabled=True)
                self._emit(device_enabled=False, applied_resistance_lb=0.0)
            else:
                self._emit(**changes)


async def test_reconnect_sees_every_frame_of_a_batch(monkeypatch):
    """swolectl keeps only the newest frame in `telemetry`, so a latch-on frame followed by an off
    frame in the same read is invisible to polling. The reconnect watches every frame through a
    frame callback: a link that keeps reporting the latch on inside its batches is not confirmed."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("old", log)
    batched = BatchedLinkFake("batched", log, latch_on=True)

    def disable_resistance():
        batched._write("disable_resistance")
        batched.latch_on_inside_batches = True
        batched._new_sample(device_enabled=False, applied_resistance_lb=0.0)

    batched.disable_resistance = disable_resistance
    good = LinkFakeController("good", log)
    replacements = [batched, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]  # the hidden latch-on frames kept that link unconfirmed
        assert batched.closed is True
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task



async def test_reconnect_polls_when_frame_callbacks_never_fire(monkeypatch):
    """A controller that offers add_frame_callback but never calls it (as some test doubles do)
    still gets its disengage confirmed from the polled telemetry."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)

    class SilentCallbacks(LinkFakeController):
        def add_frame_callback(self, _callback):
            pass

    log: list = []
    first = LinkFakeController("old", log)
    silent = SilentCallbacks("silent", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: silent,
    )
    restored_on: list = []

    def on_event(ev):
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["silent"]
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task

def test_latch_tap_is_registered_once_per_controller():
    """swolectl can't remove a frame callback, so the tap is added once per controller and reused
    by later confirmations on the same link (e.g. a re-init)."""
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0))
    added: list = []
    ctrl = SimpleNamespace(telemetry=None, add_frame_callback=added.append)
    tap = bridge._latch_tap_for(ctrl)
    assert bridge._latch_tap_for(ctrl) is tap
    assert len(added) == 1
    other = SimpleNamespace(telemetry=None, add_frame_callback=added.append)
    assert bridge._latch_tap_for(other) is not tap
    assert len(added) == 2
    assert bridge._latch_tap_for(SimpleNamespace(telemetry=None)) is None  # no callbacks: poll


async def test_reconnect_fails_if_new_reader_stops_during_bring_up(monkeypatch):
    """poll_arm_sensors() swallows write errors, so a replacement link whose reader thread dies
    during bring-up must be caught before the outage is declared over."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    dying = LinkFakeController("dying", log)
    good = LinkFakeController("good", log)

    def send_raw(*_args, **_kwargs):  # the arm-sensor queries at the end of bring_up()
        dying._write("send_raw")
        dying._stop.set()
        dying._thread.join(timeout=1.0)

    dying.send_raw = send_raw
    replacements = [dying, good]
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: replacements.pop(0),
    )
    events: list = []
    restored_on: list = []

    def on_event(ev):
        events.append(ev)
        if ev.get("type") == "motor_link" and ev.get("status") == "restored":
            restored_on.append(bridge._controller.name)

    bridge.register_telemetry_callback(on_event)
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: restored_on), "link was not restored"
        assert restored_on == ["good"]
        assert dying.closed is True
        assert sum(1 for e in events if e.get("reason") == "MOTOR_LINK_LOST") == 1
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def test_read_only_reconnect_does_not_claim_a_disengage(monkeypatch, caplog):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log)

    def refused():  # swolectl's SafetyPolicy refuses every motor command, disable included
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    first.disable_resistance = refused
    second.disable_resistance = refused
    second.sends_samples = False
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=first, controller_factory=lambda port: second)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: any(e.get("type") == "motor_link" for e in events))
        restored = [e for e in events if e.get("type") == "motor_link"]
        assert [(e["status"], e["disengaged"]) for e in restored] == [("restored", False)]
        assert not any("resistance off" in r.getMessage() for r in caplog.records)
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.asyncio
async def test_uncommanded_hardware_engage_is_disengaged():
    """The motor board latching resistance on without a daemon command must be turned off."""

    class LatchController:
        def __init__(self):
            self.telemetry = SimpleNamespace(device_enabled=True)
            self.disable_calls = 0

        def disable_resistance(self):
            self.disable_calls += 1
            self.telemetry.device_enabled = False

    ctrl = LatchController()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"
    events = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    assert bridge.weight_enabled is False

    # First sighting only starts the grace window
    assert await bridge._check_uncommanded_engage(True) is False
    assert ctrl.disable_calls == 0
    # Still latched after the grace window -> disengage + safety event
    bridge._uncommanded_latch_since -= bridge.UNCOMMANDED_LATCH_GRACE_SEC + 0.1
    assert await bridge._check_uncommanded_engage(True) is True
    assert ctrl.disable_calls == 1
    assert any(ev.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for ev in events)

    # Latch cleared -> guard resets
    assert await bridge._check_uncommanded_engage(False) is False
    assert bridge._uncommanded_latch_since is None


@pytest.mark.asyncio
async def test_uncommanded_engage_guard_ignores_commanded_and_mock():
    class Ctrl:
        def __init__(self):
            self.telemetry = SimpleNamespace(device_enabled=False)
            self.disable_calls = 0
            self.configured_profile = object()

        def enable_resistance(self):
            self.telemetry.device_enabled = True

        def disable_resistance(self):
            self.disable_calls += 1
            self.telemetry.device_enabled = False

    ctrl = Ctrl()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"

    # Commanded engage: daemon flag is True, so a hardware latch is expected
    await bridge.enable_resistance()
    bridge._uncommanded_latch_since = time.monotonic() - 5.0
    assert await bridge._check_uncommanded_engage(True) is False

    # Just after a disable the latch may lag a moment; within the settle window after an
    # enable command nothing fires either
    bridge.weight_enabled = False
    bridge._last_enable_cmd_ts = time.monotonic()
    bridge._uncommanded_latch_since = time.monotonic() - 5.0
    assert await bridge._check_uncommanded_engage(True) is False
    assert ctrl.disable_calls == 0

    # Mock mode never acts
    mock_bridge = MotorBridge(make_test_config(mock_mode=True))
    mock_bridge._uncommanded_latch_since = time.monotonic() - 5.0
    assert await mock_bridge._check_uncommanded_engage(True) is False



def test_target_weight_starts_at_configured_minimum():
    # A fixed 45 lb start target meant a handle press right after a daemon start engaged 45 lb
    # nobody chose (seen on a Tonal V1 once the cap was above 45).
    cfg = make_test_config(mock_mode=True)
    cfg["safety"]["minimum_resistance_lb"] = 7.0
    cfg["safety"]["maximum_resistance_lb"] = 60.0
    assert MotorBridge(cfg).target_weight_lb == 7.0

def test_health_reports_configured_resistance_range(monkeypatch):
    # The kiosk reads the range from /health so its dial and steppers match what set_weight
    # accepts, instead of a hardcoded 5-200 lb range.
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True
    cfg = make_test_config(mock_mode=True)
    cfg["safety"]["minimum_resistance_lb"] = 7.0
    cfg["safety"]["maximum_resistance_lb"] = 60.0
    monkeypatch.setattr(daemon_main, "load_config", lambda path=None: cfg)

    with TestClient(daemon_main.app) as client:
        body = client.get("/health").json()
    assert body["minimum_resistance_lb"] == 7.0
    assert body["maximum_resistance_lb"] == 60.0


def test_load_config_reads_yaml_and_logs_source(tmp_path, caplog):
    cfg_file = tmp_path / "config.yaml"
    cfg_file.write_text('daemon:\n  host: "127.0.0.1"\nsafety:\n  allow_motor_commands: false\n')
    with caplog.at_level("INFO", logger="tonal-daemon"):
        cfg = daemon_main.load_config(str(cfg_file))
    assert cfg["daemon"]["host"] == "127.0.0.1"
    assert cfg["safety"]["allow_motor_commands"] is False
    assert f"Loaded daemon config from {cfg_file}" in caplog.text


def test_load_config_without_pyyaml_reports_ignored_file(tmp_path, monkeypatch, caplog):
    cfg_file = tmp_path / "config.yaml"
    cfg_file.write_text('safety:\n  allow_motor_commands: false\n')
    monkeypatch.setattr(daemon_main, "yaml", None)
    with caplog.at_level("INFO", logger="tonal-daemon"):
        cfg = daemon_main.load_config(str(cfg_file))
    # Falls back to built-in defaults, but says so loudly instead of silently.
    assert cfg["safety"]["allow_motor_commands"] is True
    assert "PyYAML is not installed" in caplog.text
    assert "IGNORED" in caplog.text


def test_lan_exposure_warning(monkeypatch):
    monkeypatch.delenv("DAEMON_API_TOKEN", raising=False)
    lan_no_token = {"daemon": {"host": "0.0.0.0"}}
    assert "no api_token" in daemon_main._lan_exposure_warning(lan_no_token, mock_mode=False)
    assert daemon_main._lan_exposure_warning({}, mock_mode=False) is not None  # default host is 0.0.0.0
    assert daemon_main._lan_exposure_warning(lan_no_token, mock_mode=True) is None
    assert daemon_main._lan_exposure_warning({"daemon": {"host": "127.0.0.1"}}, mock_mode=False) is None
    assert daemon_main._lan_exposure_warning(
        {"daemon": {"host": "0.0.0.0", "api_token": "s3cret"}}, mock_mode=False
    ) is None
    monkeypatch.setenv("DAEMON_API_TOKEN", "s3cret")
    assert daemon_main._lan_exposure_warning(lan_no_token, mock_mode=False) is None


# --- Opt-in expected attachment: a button press can't engage while the app owes one ---


async def _press_button(monkeypatch, bridge: MotorBridge) -> list:
    """Run one Smart Handle / Bar toggle press through handle_ble_event; return the broadcasts."""
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    await daemon_main.handle_ble_event(
        {"type": "handle_event", "action": "toggle_weight", "source": "ble"}
    )
    return broadcasts


@pytest.mark.asyncio
async def test_button_engage_refused_while_expected_attachment_differs(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.active_accessory == "HANDLES"
    state = await bridge.set_expected_accessory("bar")  # a HANDLES -> BAR step, not yet sent
    assert state == {
        "expected_accessory": "BAR",
        "active_accessory": "HANDLES",
        "button_engage_held": True,
        "weight_enabled": False,
        "persisted": None,  # --mock with no file configured
        "superseded": False,
    }

    with pytest.raises(ButtonEngageRefused) as refused:
        await bridge.toggle_resistance(from_button=True)
    assert refused.value.code == "ACCESSORY_PENDING"
    assert bridge.weight_enabled is False

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert broadcasts[0]["type"] == "safety_event"
    assert broadcasts[0]["reason"] == "ACCESSORY_PENDING"
    assert broadcasts[0]["source"] == "button"
    assert broadcasts[0]["expected_accessory"] == "BAR"
    assert broadcasts[0]["active_accessory"] == "HANDLES"
    # The press itself is still broadcast, as before.
    assert broadcasts[1] == {"type": "handle_event", "action": "toggle_weight", "source": "ble"}


@pytest.mark.asyncio
async def test_button_engage_allowed_once_attachment_matches_and_bar_tilt_armed(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_expected_accessory("BAR")
    await bridge.set_accessory("BAR")  # the kiosk's set_accessory lands
    assert bridge.accessory_expectation_state()["button_engage_held"] is False

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]
    # Engaged on the BAR, so the bar-tilt cutout is armed for this lift.
    assert await bridge._check_bar_tilt_safety(0.0, 0.0) is False
    bridge._bar_tilt_start_time = time.monotonic() - 1.0
    assert await bridge._check_bar_tilt_safety(0.0, 80.0) is True
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_button_disengage_never_refused_by_expected_attachment(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge.set_accessory("BAR")
    await bridge.enable_resistance()
    await bridge.set_expected_accessory("HANDLES")  # next step declared mid-lift
    assert bridge.accessory_expectation_state()["weight_enabled"] is True

    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is False
    assert [b["type"] for b in broadcasts] == ["handle_event"]


@pytest.mark.asyncio
async def test_button_and_app_engage_unchanged_without_opt_in(monkeypatch):
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.expected_accessory is None
    broadcasts = await _press_button(monkeypatch, bridge)
    assert bridge.weight_enabled is True
    assert [b["type"] for b in broadcasts] == ["handle_event"]
    await bridge.disable_resistance()

    # A cleared declaration is the same as none.
    await bridge.set_expected_accessory("BAR")
    await bridge.set_expected_accessory(None)
    assert await bridge.toggle_resistance(from_button=True) is True
    await bridge.disable_resistance()

    # The guard is for button presses only: an app's own toggle / enable is unchanged.
    await bridge.set_expected_accessory("BAR")
    assert await bridge.toggle_resistance() is True
    await bridge.disable_resistance()
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True


@pytest.mark.asyncio
async def test_declaration_holds_a_button_press_already_waiting_for_the_lock():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    await bridge._cmd_lock.acquire()  # e.g. a reconnect or an earlier command in flight
    try:
        press = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await asyncio.sleep(0)  # the press passed its first check and waits for the lock
        assert not press.done()
        ack = asyncio.ensure_future(bridge.set_expected_accessory("BAR"))
        await asyncio.sleep(0)
        assert bridge.expected_accessory == "BAR"  # applied before the lock is free
        assert not ack.done()  # its reply waits for what was in flight
    finally:
        bridge._cmd_lock.release()
    with pytest.raises(ButtonEngageRefused):
        await press
    assert (await ack)["weight_enabled"] is False
    assert bridge.weight_enabled is False


@pytest.mark.asyncio
async def test_set_expected_accessory_rejects_unknown():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    with pytest.raises(ValueError):
        await bridge.set_expected_accessory("SKATEBOARD")
    assert bridge.expected_accessory is None


def test_websocket_expect_accessory_ack_error_and_health(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    def next_of(ws, msg_type: str) -> dict:
        for _ in range(30):
            msg = ws.receive_json()
            if msg.get("type") == msg_type:
                return msg
        raise AssertionError("no %s message" % msg_type)

    with TestClient(daemon_main.app) as client:
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "expect_accessory", "accessory": "BAR"})
            ack = next_of(ws, "accessory_expectation")
            assert ack["expected_accessory"] == "BAR"
            assert ack["active_accessory"] == "HANDLES"
            assert ack["button_engage_held"] is True
            assert ack["weight_enabled"] is False
            assert "code" not in ack  # a normal acknowledgement
            assert client.get("/health").json()["expected_accessory"] == "BAR"

            ws.send_json({"type": "expect_accessory", "accessory": "NOPE"})
            err = next_of(ws, "error")
            assert err["command"] == "expect_accessory"
            assert "Unsupported accessory" in err["message"]
            assert daemon_main.motor.expected_accessory == "BAR"

            ws.send_json({"type": "expect_accessory", "accessory": None})
            ack = next_of(ws, "accessory_expectation")
            assert ack["expected_accessory"] is None
            assert ack["button_engage_held"] is False
        assert client.get("/health").json()["expected_accessory"] is None


def _link_bridge_with_reconnect(monkeypatch, tmp_path, log: list):
    """A live-hardware bridge on LinkFakeController whose reconnect waits for gate["ok"]."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log)
    gate = {"ok": False}

    def factory(port: str):
        if not gate["ok"]:
            raise OSError(2, "No such file or directory: device still re-enumerating")
        return second

    config = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "expected-accessory.json")
    config["daemon"]["arm_cache_path"] = str(tmp_path / "arms.json")
    bridge = MotorBridge(config, controller=first, controller_factory=factory)
    return bridge, first, gate


def _bar_button_press(bridge: MotorBridge) -> list:
    """A Smart Bar / handle button press as the motor board relays it (0x2003 frame)."""
    relayed: list = []
    bridge._ble_button_callbacks = [relayed.append]
    bridge._last_mcb_button_ts = 0.0
    bridge._on_swolectl_frame(
        SimpleNamespace(
            message_type=0x2003,
            payload=bytes.fromhex("aabbcc002c01030001010000ffffffff65010000"),
            source=2,
        )
    )
    assert [ev["action"] for ev in relayed] == ["toggle_weight"]
    return relayed


def _capture_broadcasts(monkeypatch, bridge: MotorBridge) -> list:
    broadcasts: list = []

    async def fake_broadcast(payload: str) -> None:
        broadcasts.append(json.loads(payload))

    monkeypatch.setattr(daemon_main, "motor", bridge)
    monkeypatch.setattr(daemon_main, "_broadcast_payload", fake_broadcast)
    return broadcasts


HANDLE_TOGGLE = {"type": "handle_event", "action": "toggle_weight", "source": "ble"}


@pytest.mark.asyncio
async def test_long_outage_bar_step_press_before_resend_cannot_engage_old_attachment(
    monkeypatch, tmp_path
):
    """Issue #79: a long outage, an offline change to a BAR step, reconnect, then a press before
    the kiosk resends the attachment. The press must not engage on HANDLES. Once BAR is
    confirmed it engages with the bar-tilt cutout armed, and weight-off always works."""
    log: list = []
    bridge, first, gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    events: list = []
    bridge.register_telemetry_callback(events.append)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    try:
        assert bridge.active_accessory == "HANDLES"
        await bridge.enable_resistance()  # lifting on HANDLES when the board link drops
        first.break_link()
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))

        # During the outage the kiosk moves to a BAR step and declares it. Its set_accessory
        # can't land yet: the kiosk resends it on a weight-off frame after the reconnect.
        ack = await asyncio.wait_for(bridge.set_expected_accessory("BAR"), timeout=3.0)
        assert ack["expected_accessory"] == "BAR"
        assert ack["active_accessory"] == "HANDLES"
        assert ack["button_engage_held"] is True

        gate["ok"] = True
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        )
        assert bridge.weight_enabled is False  # the reconnect disengaged first
        writes_after_reconnect = len(log)

        # Handle press (BLE) before the resend: refused, nothing written to the board.
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        # Bar button relayed by the motor board: refused too.
        for relayed in _bar_button_press(bridge):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is False
        assert "enable_resistance" not in [what for _, what in log[writes_after_reconnect:]]
        refusals = [b for b in broadcasts if b.get("reason") == "ACCESSORY_PENDING"]
        assert len(refusals) == 2
        assert all(r["expected_accessory"] == "BAR" for r in refusals)
        assert all(r["active_accessory"] == "HANDLES" for r in refusals)

        # The kiosk's resend lands: now the Bar button engages, on BAR.
        await bridge.set_accessory("BAR")
        for relayed in _bar_button_press(bridge):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is True
        assert ("new", "enable_resistance") in log[writes_after_reconnect:]
        assert bridge.active_accessory == "BAR"
        bridge._bar_tilt_start_time = time.monotonic() - 1.0
        assert await bridge._check_bar_tilt_safety(0.0, 80.0) is True  # cutout armed
        assert bridge.weight_enabled is False

        # Weight-off by handle is never held.
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert bridge.weight_enabled is True
        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert bridge.weight_enabled is False
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.asyncio
async def test_weight_reported_on_when_declared_can_always_be_turned_off(monkeypatch, tmp_path):
    """The weight is already on (on the old attachment) when the declaration lands: the reply
    says so, the handle and emergency stop still turn it off, and only the next engage is held."""
    log: list = []
    bridge, first, gate = _link_bridge_with_reconnect(monkeypatch, tmp_path, log)
    broadcasts = _capture_broadcasts(monkeypatch, bridge)
    await bridge.initialize()
    try:
        await bridge.enable_resistance()  # e.g. a press won the race, on HANDLES
        ack = await bridge.set_expected_accessory("BAR")
        assert ack["weight_enabled"] is True
        assert ack["button_engage_held"] is True

        await daemon_main.handle_ble_event(dict(HANDLE_TOGGLE))
        assert bridge.weight_enabled is False  # weight-off by handle: allowed

        await bridge.enable_resistance()  # an app's own engage is not held
        await daemon_main.handle_ble_event(
            {"type": "handle_event", "action": "emergency_stop", "source": "ble"}
        )
        assert bridge.weight_enabled is False  # emergency stop: allowed

        for relayed in _bar_button_press(bridge):
            await daemon_main.handle_ble_event(relayed)
        assert bridge.weight_enabled is False  # the next button engage is held
        assert broadcasts[-2]["reason"] == "ACCESSORY_PENDING"
    finally:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


@pytest.mark.asyncio
async def test_expected_attachment_survives_daemon_restart(tmp_path):
    """After a restart active_accessory is a HANDLES guess. A kept BAR declaration holds button
    engages until the kiosk's set_accessory confirms BAR. Clearing removes the kept file."""
    path = tmp_path / "expected-accessory.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)

    before = MotorBridge(config)
    await before.set_expected_accessory("BAR")
    assert path.exists()

    after = MotorBridge(config)  # the daemon restarted
    assert after.active_accessory == "HANDLES"
    assert after.expected_accessory == "BAR"
    with pytest.raises(ButtonEngageRefused):
        await after.toggle_resistance(from_button=True)
    await after.set_accessory("BAR")
    assert await after.toggle_resistance(from_button=True) is True
    await after.disable_resistance()

    await after.set_expected_accessory(None)
    assert not path.exists()
    assert MotorBridge(config).expected_accessory is None


@pytest.mark.asyncio
async def test_unreadable_kept_declaration_holds_button_engages(tmp_path):
    path = tmp_path / "expected-accessory.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)
    for content in ("{not json", '{"expected_accessory": "SKATEBOARD"}'):
        path.write_text(content, encoding="utf-8")
        bridge = MotorBridge(config)
        assert bridge.expected_accessory == motor_bridge_mod.UNKNOWN_ACCESSORY
        with pytest.raises(ButtonEngageRefused):
            await bridge.toggle_resistance(from_button=True)
        await bridge.set_expected_accessory(None)  # the app declares again (here: clears)
        assert await bridge.toggle_resistance(from_button=True) is True
        await bridge.disable_resistance()


def test_mock_mode_keeps_no_declaration_on_disk_unless_configured():
    assert MotorBridge(make_test_config(mock_mode=True))._expected_accessory_path is None
    live = MotorBridge(make_test_config(mock_mode=False))
    assert live._expected_accessory_path is not None
    assert live._expected_accessory_path.name == "swonal-expected-accessory.json"


def test_kept_declaration_load_survives_unreachable_directory(tmp_path, monkeypatch):
    """A path whose directory the daemon can't enter (PermissionError) must not abort startup;
    it loads as UNKNOWN (held). A missing file is no declaration."""
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "missing" / "expected.json")
    assert MotorBridge(config).expected_accessory is None

    config["daemon"]["expected_accessory_path"] = str(tmp_path / "locked" / "expected.json")

    def denied(self, *args, **kwargs):
        raise PermissionError(13, "Permission denied", str(self))

    monkeypatch.setattr(motor_bridge_mod.Path, "exists", denied)
    monkeypatch.setattr(motor_bridge_mod.Path, "read_text", denied)
    assert MotorBridge(config).expected_accessory == motor_bridge_mod.UNKNOWN_ACCESSORY


@pytest.mark.asyncio
async def test_failed_save_still_holds_and_is_reported(tmp_path, monkeypatch):
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(tmp_path / "expected.json")
    bridge = MotorBridge(config)
    assert (await bridge.set_expected_accessory("BAR"))["persisted"] is True

    def read_only(self, *args, **kwargs):
        raise OSError(30, "Read-only file system", str(self))

    monkeypatch.setattr(motor_bridge_mod.Path, "write_text", read_only)
    monkeypatch.setattr(motor_bridge_mod.Path, "unlink", read_only)
    state = await bridge.set_expected_accessory("ROPE")
    assert state["persisted"] is False
    assert bridge.expected_accessory == "ROPE"  # still holds in memory
    with pytest.raises(ButtonEngageRefused):
        await bridge.toggle_resistance(from_button=True)
    assert (await bridge.set_expected_accessory(None))["persisted"] is False

    assert (await MotorBridge(make_test_config(mock_mode=True)).set_expected_accessory("BAR"))[
        "persisted"
    ] is None  # no file configured


def test_websocket_expect_accessory_flags_unsaved_declaration(monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    daemon_main._cli_mock_override = True

    with TestClient(daemon_main.app) as client:
        monkeypatch.setattr(daemon_main.motor, "_save_expected_accessory", lambda: False)
        with client.websocket_connect("/ws") as ws:
            ws.send_json({"type": "expect_accessory", "accessory": "BAR"})
            for _ in range(30):
                msg = ws.receive_json()
                if msg.get("type") == "accessory_expectation":
                    break
            assert msg["type"] == "accessory_expectation"
            assert msg["expected_accessory"] == "BAR"
            assert msg["persisted"] is False
            assert msg["code"] == "NOT_PERSISTED"
        daemon_main.motor.expected_accessory = None


# --- Re-init (POST /api/mode/custom while already in custom mode) on a live link (tonal-dsx.55) ---


def _motor_writes(log: list, name: str, since: int = 0) -> list:
    return [what for n, what in log[since:] if n == name and what != "bring_up"]


async def _stop_loop(bridge: MotorBridge) -> None:
    if bridge._loop_task is not None:
        bridge._loop_task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await bridge._loop_task


async def _bridge_with_weight_possibly_on(monkeypatch, cause: str):
    """A live, not link-lost bridge whose weight may be on: FAULT after a failed disengage or a
    failed enable write whose fail-safe disengage failed too (both leave weight_enabled True), or
    plain ACTIVE_WEIGHT_ON."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    real_enable, real_disable = ctrl.enable_resistance, ctrl.disable_resistance
    if cause == "disengage_failed":
        await bridge.enable_resistance()

        def disable_eio_once():
            ctrl.disable_resistance = real_disable
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")  # one-off; the link stays up

        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.disable_resistance()
    elif cause == "enable_write_failed":
        def enable_eio_once():
            ctrl.enable_resistance = real_enable
            real_enable()  # reached the board: its latch reads on
            raise OSError(5, "write failed: [Errno 5] I/O error")

        def disable_eio_once():  # the fail-safe disengage sent right after it fails too
            ctrl.disable_resistance = real_disable
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.enable_resistance = enable_eio_once
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await bridge.enable_resistance()
    else:
        assert cause == "weight_on"
        await bridge.enable_resistance()
    assert bridge.weight_enabled is True
    assert bridge.state == ("ACTIVE_WEIGHT_ON" if cause == "weight_on" else "FAULT")
    assert ctrl.telemetry.device_enabled is True
    assert bridge._link_lost is False
    return bridge, ctrl, log


@pytest.mark.parametrize("cause", ["disengage_failed", "enable_write_failed", "weight_on"])
async def test_reinit_with_weight_possibly_on_disengages_and_confirms_first(monkeypatch, cause):
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, cause)
    try:
        mark = len(log)
        await bridge.initialize()  # what switch_to_custom() runs
        assert _motor_writes(log, "ctrl", mark)[:1] == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.weight_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge._controller is ctrl and ctrl.closed is False  # same live link, not reopened

        # FAULT cleared the safe way: enables work again
        await bridge.enable_resistance()
        assert bridge.state == "ACTIVE_WEIGHT_ON"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["latch_stays_on", "disengage_write_fails", "no_new_sample"])
async def test_reinit_from_fault_stays_in_fault_unless_board_reports_off(monkeypatch, board):
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    try:
        if board == "latch_stays_on":
            ctrl.disable_takes_effect = False
        elif board == "disengage_write_fails":
            def disable_eio():
                ctrl._write("disable_resistance")
                raise OSError(5, "write failed: [Errno 5] I/O error")

            ctrl.disable_resistance = disable_eio
        else:
            ctrl.disable_takes_effect = False
            # The stream stops, and the last sample it left says off: a retained sample, not
            # the board's answer to the disengage. The re-init must not accept it.
            with ctrl._sample_lock:
                ctrl.sends_samples = False
                ctrl.telemetry = SimpleNamespace(
                    **dict(vars(ctrl.telemetry), device_enabled=False, applied_resistance_lb=0.0)
                )
        mark = len(log)
        with pytest.raises((OSError, RuntimeError)):
            await bridge.initialize()
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True  # still counted as possibly on
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)

        # Once the board does report off, a re-init clears FAULT.
        ctrl.disable_resistance = LinkFakeController.disable_resistance.__get__(ctrl)
        ctrl.disable_takes_effect = True
        ctrl.sends_samples = True
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


def _hung_subprocess(command_runs_on: bool = False, exits_after: float = 0.0) -> MagicMock:
    """A subprocess whose communicate() never returns (e.g. a hung su), until it is killed.
    Killed, it exits at once, or `exits_after` seconds later.

    Its stdout/stderr are real stream readers. They are at EOF unless `command_runs_on`: then
    the command su started still holds them after the su client is killed (as with Magisk) until
    the test calls feed_eof() on both."""
    proc = MagicMock()
    proc.returncode = None
    proc.stdout, proc.stderr = asyncio.StreamReader(), asyncio.StreamReader()

    def exited():
        proc.returncode = -9

    def kill():
        if exits_after:
            asyncio.get_running_loop().call_later(exits_after, exited)
        else:
            exited()

    proc.kill = MagicMock(side_effect=kill)
    if not command_runs_on:
        proc.stdout.feed_eof()
        proc.stderr.feed_eof()

    async def hang():
        await asyncio.sleep(3600)

    proc.communicate = AsyncMock(side_effect=hang)
    proc.wait = AsyncMock(return_value=-9)
    return proc


def _kiosk_launch_mock(launch: str) -> AsyncMock:
    """create_subprocess_exec for the kiosk relaunch: it works ("ok"), exits 1 ("exit_1"), can't
    be spawned at all ("raises"), or never finishes ("hangs"; patch SU_COMMAND_TIMEOUT_SEC)."""
    if launch == "raises":
        return AsyncMock(side_effect=FileNotFoundError(2, "No such file or directory", "su"))
    if launch == "hangs":
        return AsyncMock(return_value=_hung_subprocess())
    launch_proc = MagicMock()
    launch_proc.returncode = 0 if launch == "ok" else 1
    launch_proc.communicate = AsyncMock(return_value=(b"", b"Error: Activity not started"))
    return AsyncMock(return_value=launch_proc)


def _assert_relaunch_reported(message: str, launch: str) -> None:
    if launch == "ok":
        assert "relaunch" not in message
    else:
        # Stock is already stopped: say the kiosk didn't come back too, not only the motor.
        assert "kiosk relaunch failed" in message
        if launch == "exit_1":
            assert "Activity not started" in message
        elif launch == "hangs":
            assert "did not finish within" in message
        else:
            assert "No such file or directory" in message


@pytest.mark.parametrize("launch", ["ok", "exit_1", "raises", "hangs"])
async def test_switch_to_custom_from_fault_reports_the_failed_disengage(monkeypatch, launch):
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    ctrl.disable_takes_effect = False
    ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", _kiosk_launch_mock(launch)
        ) as launch_exec:
            # Bounded, so a hung relaunch fails the test instead of waiting an hour.
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=10.0)
        assert res["status"] == "error"  # route_mode_custom answers 500 with this message
        assert "resistance off" in res["message"]
        assert launch_exec.call_count == 1  # the kiosk is still put back on screen
        _assert_relaunch_reported(res["message"], launch)
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("launch", ["ok", "exit_1", "raises", "hangs"])
async def test_switch_to_custom_finishes_the_handoff_when_the_link_is_lost_during_bring_up(
    monkeypatch, launch
):
    """Stock is already stopped when initialize() runs. If the motor link is lost during that
    bring-up (FAULT, the telemetry loop reconnects with a disengage first), BLE still starts and
    the kiosk is still relaunched before the error is reported."""
    monkeypatch.setattr(mode_switcher_mod, "SU_COMMAND_TIMEOUT_SEC", 0.2)
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()

    def send_raw(*_args, **_kwargs):  # the arm-sensor queries: the reader stops meanwhile
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)

    ctrl.send_raw = send_raw
    ble = MagicMock()
    ble.start = AsyncMock()
    switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))
    try:
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", _kiosk_launch_mock(launch)
        ) as launch_exec:
            # Bounded, so a hung relaunch fails the test instead of waiting an hour.
            res = await asyncio.wait_for(switcher.switch_to_custom(), timeout=10.0)
        assert res["status"] == "error"
        assert "link lost during bring-up" in res["message"]
        assert ble.start.await_count == 1
        assert launch_exec.call_count == 1  # the kiosk is put back on screen
        _assert_relaunch_reported(res["message"], launch)
        assert bridge.state == "FAULT"
        assert bridge._link_lost is True  # left to the reconnect
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("link", ["writable", "read_only_latch_on", "read_only_no_sample"])
async def test_idle_reinit_checks_the_boards_latch_before_skipping_the_disengage(
    monkeypatch, link
):
    """IDLE_WEIGHT_OFF with weight_enabled False is the daemon's own record; the board can still
    report its latch on (e.g. a handle button the firmware handled). A re-init then disengages
    and confirms first on a writable link. A read-only link, which can't send one, stays in
    FAULT with DisengageNotConfirmedError when the latch reads on or there is no sample."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    if link != "writable":
        def refused():
            raise RuntimeError("motor commands are disabled by SafetyPolicy")

        ctrl.disable_resistance = refused
        cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the re-init acts
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        if link == "read_only_no_sample":
            with ctrl._sample_lock:
                ctrl.sends_samples = False
                ctrl.telemetry = None
        else:
            ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        mark = len(log)
        if link == "writable":
            await bridge.initialize()
            assert _motor_writes(log, "ctrl", mark)[:1] == ["disable_resistance"]
            assert ctrl.telemetry.device_enabled is False
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
            return
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
            await bridge.initialize()
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_reinit_with_weight_off_sends_no_motor_command(monkeypatch):
    """Normal re-init (IDLE, weight off) behaves as before: no disengage, no other motor write."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    try:
        mark = len(log)
        await bridge.initialize()
        assert log[mark:] == [("ctrl", "bring_up")]
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


async def test_reinit_waits_for_the_command_lock(monkeypatch):
    """Re-init must not interleave with an enable/disable that holds _cmd_lock."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    try:
        await bridge._cmd_lock.acquire()
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert not init.done()
        assert log[mark:] == []  # nothing sent while another command holds the lock
        bridge._cmd_lock.release()
        await init
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        if bridge._cmd_lock.locked():
            bridge._cmd_lock.release()
        await _stop_loop(bridge)


def _slow_handshake(ctrl, seconds: float) -> None:
    """swolectl's bring_up() can wait up to 3 s for a frame; make the fake's take `seconds`."""
    real_bring_up = ctrl.bring_up

    def bring_up():
        real_bring_up()
        time.sleep(seconds)

    ctrl.bring_up = bring_up


@pytest.mark.parametrize("start", ["weight_on", "fault"])
async def test_weight_off_does_not_wait_for_a_live_reinit(monkeypatch, start):
    """Re-init holds _cmd_lock for the whole bring-up, including swolectl's handshake, which can
    wait seconds for a frame. WEIGHT OFF (and the watchdog / bar-tilt / inactivity cutoffs, which
    use the same disable_resistance()) must not queue behind it while the link still works."""
    cause = "weight_on" if start == "weight_on" else "disengage_failed"
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, cause)
    _slow_handshake(ctrl, 1.0)
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)  # re-init holds the lock, inside the handshake
        assert bridge._cmd_lock.locked() and not init.done()
        started = time.monotonic()
        await asyncio.wait_for(bridge.disable_resistance(), timeout=0.5)
        assert time.monotonic() - started < 0.5
        assert not init.done()  # it went out while the handshake was still running
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert bridge.weight_enabled is False
        await init  # the re-init still sends and confirms its own disengage
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_enable_queued_behind_a_reinit_is_dropped_by_a_weight_off(monkeypatch):
    """A WEIGHT OFF that goes past the re-init's lock must not be undone by an enable that was
    already waiting for that lock: the enable is refused when it gets the lock. An enable asked
    for after the WEIGHT OFF still runs."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    _slow_handshake(ctrl, 0.5)
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        queued_enable = asyncio.ensure_future(bridge.enable_resistance())
        await asyncio.sleep(0.05)
        await asyncio.wait_for(bridge.disable_resistance(), timeout=0.3)
        later_enable = asyncio.ensure_future(bridge.enable_resistance())
        await init
        with pytest.raises(RuntimeError, match="turned off"):
            await queued_enable
        await later_enable
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance", "enable_resistance"]
        assert bridge.state == "ACTIVE_WEIGHT_ON"
    finally:
        await _stop_loop(bridge)


async def test_toggle_off_during_a_reinit_turns_off_and_a_queued_toggle_on_is_refused(monkeypatch):
    """A handle-button toggle pressed while the weight is on means WEIGHT OFF: it goes past the
    re-init's lock too. A toggle that would engage, queued behind a re-init that disengages,
    is refused: it must not engage what the re-init just turned off."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    _slow_handshake(ctrl, 0.5)
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), timeout=0.3) is False
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        queued_toggle = asyncio.ensure_future(bridge.toggle_resistance(from_button=True))
        await init
        with pytest.raises(RuntimeError, match="turned off"):
            await queued_toggle
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert await bridge.toggle_resistance(from_button=True) is True  # asked again: engages
    finally:
        await _stop_loop(bridge)


async def test_failed_weight_off_during_a_reinit_keeps_fault(monkeypatch):
    """A WEIGHT OFF sent past the re-init's lock whose write fails leaves the weight possibly on:
    the re-init then ends in FAULT, not IDLE_WEIGHT_OFF."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    _slow_handshake(ctrl, 0.5)
    real_disable = ctrl.disable_resistance

    def disable_eio_once():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    try:
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        ctrl.disable_resistance = disable_eio_once
        with pytest.raises(OSError):
            await asyncio.wait_for(bridge.disable_resistance(), timeout=0.3)
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
            await init
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_reinit_whose_confirmation_failed_stays_in_fault_while_a_weight_off_drains(
    monkeypatch,
):
    """When the re-init's own confirmation fails, the bridge is in FAULT from then on, also while
    the bring-up waits for a WEIGHT OFF that went past its lock: not IDLE_WEIGHT_OFF with the
    weight counted on, which /health would show as idle and the uncommanded-engage guard would
    take for a commanded engagement."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    ctrl.disable_takes_effect = False  # the re-init's confirmation fails
    real_disable = ctrl.disable_resistance
    calls = [0]
    slow_off_sent = threading.Event()
    release = threading.Event()

    def disable():
        calls[0] += 1
        if calls[0] == 2:  # the WEIGHT OFF sent during the re-init: still writing at the drain
            slow_off_sent.set()
            release.wait(3.0)
        real_disable()

    ctrl.disable_resistance = disable
    real_finish = bridge._bring_up_finish
    finished = asyncio.Event()

    async def finish_then_mark(*args, **kwargs):
        await real_finish(*args, **kwargs)
        finished.set()

    bridge._bring_up_finish = finish_then_mark
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(lambda: calls[0] == 1)  # its disengage is out; confirmation waits
        off = asyncio.ensure_future(bridge.disable_resistance())
        assert await _wait_for(slow_off_sent.is_set)
        await asyncio.wait_for(finished.wait(), timeout=3.0)
        await asyncio.sleep(0.05)  # the bring-up is now waiting for the WEIGHT OFF
        assert not init.done() and not off.done()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        release.set()
        await off
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
            await init
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_latch_on_during_an_idle_reinit_is_disengaged_by_the_guard(monkeypatch):
    """A re-init of an idle link whose latch reads off sends no disengage of its own. If the board
    latches on during its handshake (e.g. a handle button the firmware handles), the
    uncommanded-engage guard must not wait for the bring-up to end: it disengages within its
    grace time, as outside a bring-up."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    await bridge.initialize()
    real_bring_up = ctrl.bring_up

    def bring_up_while_the_latch_comes_on():
        real_bring_up()
        ctrl._new_sample(device_enabled=True)
        time.sleep(2.0)  # swolectl's handshake steps can wait up to 3 s each

    ctrl.bring_up = bring_up_while_the_latch_comes_on
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and ctrl.telemetry.device_enabled is False
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(
            lambda: "disable_resistance" in _motor_writes(log, "ctrl", mark), timeout=1.5
        ), "the guard waited for the bring-up"
        assert not init.done()  # still in the handshake
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_guard_is_back_on_after_a_possibly_on_bring_up_whose_handshake_failed(monkeypatch):
    """A bring-up that may find the weight on leaves the latch to its own disengage. If its
    handshake fails before that disengage is sent, the guard must not stay stood down: in FAULT
    it disengages the latch that still reads on."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard

    def handshake_fails():
        raise RuntimeError("bring-up handshake timed out")

    ctrl.bring_up = handshake_fails
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await bridge.initialize()
        assert bridge.state == "FAULT" and ctrl.telemetry.device_enabled is True
        bridge.update_heartbeat()
        assert await _wait_for(
            lambda: "disable_resistance" in _motor_writes(log, "ctrl", mark), timeout=3.0
        ), "the guard stayed stood down after the failed bring-up"
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
    finally:
        await _stop_loop(bridge)


async def test_guard_watches_the_arm_queries_after_a_confirmed_bring_up_disengage(monkeypatch):
    """Once a possibly-on bring-up has confirmed its disengage, the latch is the guard's again for
    the rest of the bring-up: a latch that comes on during the arm-sensor queries is disengaged
    before the bring-up ends."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0
    calls = [0]

    def slow_send_raw(*_args, **_kwargs):  # the first arm query: the board latches on meanwhile
        calls[0] += 1
        if calls[0] == 1:
            ctrl._new_sample(device_enabled=True)
            time.sleep(1.5)

    ctrl.send_raw = slow_send_raw
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(
            lambda: _motor_writes(log, "ctrl", mark).count("disable_resistance") >= 2, timeout=1.4
        ), "the guard waited for the bring-up to end"
        assert not init.done()  # still in the arm queries
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["confirms_off", "latch_stays_on"])
async def test_reinit_from_weight_on_raises_no_uncommanded_engage_alarm(monkeypatch, board):
    """A re-init that starts with the weight on reads FAULT while its handshake runs, with the
    board still reporting the latch on. That is the engagement the lifter had: no
    UNCOMMANDED_HARDWARE_ENGAGE (and no extra disengage) while the bring-up disengages and
    confirms it itself. If the latch is still on after a failed bring-up, the guard does fire."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard
    if board == "latch_stays_on":
        ctrl.disable_takes_effect = False
    _slow_handshake(ctrl, 1.0)  # longer than the guard's 0.5 s grace
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        if board == "confirms_off":
            await bridge.initialize()
        else:
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await bridge.initialize()
        assert not any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]  # only its own
        if board == "confirms_off":
            assert bridge.state == "IDLE_WEIGHT_OFF"
            return
        # After the bring-up, a latch that stays on in FAULT is the guard's again.
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        bridge.update_heartbeat()
        assert await _wait_for(
            lambda: any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events),
            timeout=3.0,
        ), "the guard did not fire after the failed bring-up"
        assert await _wait_for(lambda: _motor_writes(log, "ctrl", mark).count("disable_resistance") >= 2)
    finally:
        await _stop_loop(bridge)


def _held_handshake(ctrl, fails: bool = False):
    """Make the fake's bring_up() stay in its handshake until the test sets `release` (then
    raise, if `fails`). Returns the threading Events (entered, release)."""
    entered, release = threading.Event(), threading.Event()
    real_bring_up = ctrl.bring_up

    def bring_up():
        real_bring_up()
        entered.set()
        if not release.wait(10.0):
            raise RuntimeError("test never released the handshake")
        if fails:
            raise RuntimeError("bring-up handshake timed out")

    ctrl.bring_up = bring_up
    return entered, release


async def _settle(task) -> None:
    """Test cleanup: wait for `task` and retrieve its outcome, so nothing is logged as unhandled."""
    await asyncio.wait({task}, timeout=5.0)
    if task.done() and not task.cancelled():
        task.exception()


async def test_a_reinit_that_fails_after_a_failed_weight_off_counts_the_weight_on(monkeypatch):
    """A re-init of an idle link with the weight off (no disengage of its own) whose handshake
    fails after a WEIGHT OFF sent meanwhile failed (the board had latched on by itself) counts the
    weight on, even with no latch reading left: as the bring-up's success path does."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the test acts
    await bridge.initialize()
    assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    entered, release = _held_handshake(ctrl, fails=True)
    init = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(entered.is_set)
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself

        def disable_eio():
            ctrl._write("disable_resistance")
            raise OSError(5, "write failed: [Errno 5] I/O error")

        ctrl.disable_resistance = disable_eio
        with pytest.raises(OSError):
            await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # WEIGHT OFF, past the lock
        with ctrl._sample_lock:  # and the board gives no reading
            ctrl.sends_samples = False
            ctrl.telemetry = None
        release.set()
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        release.set()
        await _settle(init)
        await _stop_loop(bridge)


async def test_a_failed_bring_up_from_stock_with_no_latch_reading_keeps_the_weight_off(monkeypatch):
    """A Switch to Custom bring-up (from STOCK_MODE, weight recorded off) whose handshake fails
    with no latch reading leaves the weight recorded off, as before: only a bring-up that started
    with the weight counted on, or a WEIGHT OFF that failed, or a latch reading on, counts it on.
    Otherwise every failed bring-up from Stock would block Switch to Stock until a WEIGHT OFF
    write got through, also on a link whose writes fail."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    fresh = LinkFakeController("fresh", log)

    def handshake_fails():
        raise RuntimeError("bring-up handshake timed out")

    fresh.bring_up = handshake_fails
    with fresh._sample_lock:
        fresh.sends_samples = False
        fresh.telemetry = None
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=ctrl,
        controller_factory=lambda _port: fresh,
    )
    await bridge.initialize()
    try:
        await bridge.release_port()
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is False
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await bridge.initialize()
        assert bridge.state == "FAULT" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_a_reinit_that_fails_unconfirmed_counts_the_weight_on_after_a_weight_off(monkeypatch):
    """A re-init from weight on that fails before its own disengage is confirmed still counts the
    weight on (FAULT, weight_enabled True), even when a WEIGHT OFF sent during the handshake
    cleared weight_enabled as its write returned and the board then gives no reading: a
    returned write is no latch reading."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    entered, release = _held_handshake(ctrl, fails=True)
    init = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(entered.is_set)
        await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # WEIGHT OFF, past the lock
        assert bridge.weight_enabled is False  # its write returned
        with ctrl._sample_lock:  # and the board gives no reading
            ctrl.sends_samples = False
            ctrl.telemetry = None
        release.set()
        with pytest.raises(RuntimeError, match="handshake timed out"):
            await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        release.set()
        await _settle(init)
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["latch_stays_on", "latch_drops"])
async def test_a_weight_off_during_a_reinit_from_weight_on_hands_the_latch_back_to_the_guard(
    monkeypatch, board
):
    """A re-init from ACTIVE_WEIGHT_ON leaves the lifter's latch to its own disengage. A WEIGHT
    OFF during its handshake ends that engagement as a commanded one: if the latch still reads
    on after it, the guard retries the disengage within its grace time instead of waiting for
    the handshake to end. If the board drops the latch, nothing more happens (no false alarm).
    The handshake is held open until the test has checked the guard."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard
    if board == "latch_stays_on":
        ctrl.disable_takes_effect = False
    entered, release = _held_handshake(ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))

    def alarms():
        return [e for e in events if e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE"]

    mark = len(log)
    init = asyncio.ensure_future(bridge.initialize())
    try:
        assert await _wait_for(entered.is_set)
        await asyncio.sleep(0.7)  # past the guard's grace: it leaves the latch to the bring-up
        assert _motor_writes(log, "ctrl", mark) == [] and not alarms()
        await asyncio.wait_for(bridge.disable_resistance(), 1.0)  # WEIGHT OFF, past the lock
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        if board == "latch_stays_on":
            assert await _wait_for(
                lambda: _motor_writes(log, "ctrl", mark).count("disable_resistance") >= 2,
                timeout=3.0,
            ), "the guard stayed stood down after the WEIGHT OFF"
            assert not init.done()  # still in the handshake
            assert alarms()
            release.set()
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await init
            return
        await asyncio.sleep(1.0)  # well past the guard's grace
        assert not init.done()  # still in the handshake
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        release.set()
        await init
        assert not alarms()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        release.set()
        await _settle(init)
        await _stop_loop(bridge)


@pytest.mark.parametrize("start", ["recorded_off", "fault"])
async def test_guard_keeps_watching_an_uncommanded_latch_during_a_reinit_handshake(
    monkeypatch, start
):
    """Only an engagement the daemon commanded is left to a bring-up's own disengage. A latch
    that was already uncommanded when the re-init started (on while the daemon recorded the
    weight off, or still on in FAULT) stays the guard's during the handshake: it disengages it
    within its grace time instead of waiting for the bring-up's disengage after the handshake."""
    if start == "fault":
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
        bridge._last_enable_cmd_ts = 0.0  # the enable was long ago: no settle time hides the guard
    else:
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
        log = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
    _slow_handshake(ctrl, 2.5)  # much longer than the guard's 0.5 s grace
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(
            lambda: "disable_resistance" in _motor_writes(log, "ctrl", mark), timeout=2.0
        ), "the guard stood down for the handshake"
        assert not init.done()  # still in the handshake
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("press", ["attachment_declared", "no_declaration", "handshake_fails"])
async def test_reinit_that_finds_the_latch_on_counts_the_weight_on_from_its_start(
    monkeypatch, press
):
    """A re-init of a link the daemon recorded as off, whose board reads its latch on, counts the
    weight as on (weight_enabled True, FAULT) from before its first await until it has confirmed
    off. A handle-button press during its handshake is then a WEIGHT OFF, sent at once, even while
    an app's declared attachment would refuse an engage. A failed handshake leaves the weight
    counted as on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the press and re-init act
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        if press == "handshake_fails":
            def handshake_fails():
                raise RuntimeError("bring-up handshake timed out")

            ctrl.bring_up = handshake_fails
            with pytest.raises(RuntimeError, match="handshake timed out"):
                await bridge.initialize()
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
            return
        if press == "attachment_declared":
            bridge.expected_accessory = "BAR"  # an app's next step; the active one is HANDLES
        _slow_handshake(ctrl, 1.0)
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert not init.done()  # in the handshake
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
        assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
        assert not init.done()
        await init
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("case", ["second_press_in_bring_up", "handshake_fails_after_a_press", "fault"])
async def test_a_press_while_fault_and_the_latch_reads_on_is_a_weight_off(monkeypatch, case):
    """A WEIGHT OFF whose write returned clears weight_enabled, but the board may still read its
    latch on. In FAULT (where enables are refused anyway) a handle-button press is then still a
    WEIGHT OFF, sent at once during a bring-up, even with an app's declared attachment pending:
    not an engage request. A bring-up that fails with the latch still on counts the weight as on,
    even after such a write."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    if case == "fault":
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    else:
        log = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()
    monkeypatch.setattr(bridge, "UNCOMMANDED_LATCH_GRACE_SEC", 1e9)  # only the presses act
    ctrl.disable_takes_effect = False  # the board keeps reading its latch on
    bridge.expected_accessory = "BAR"  # an app's next step; the active one is HANDLES
    try:
        if case == "fault":
            await bridge.disable_resistance()  # its write returned: weight_enabled False
            assert bridge.state == "FAULT" and bridge.weight_enabled is False
            mark = len(log)
            assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
            assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"]
            return
        ctrl._new_sample(device_enabled=True)  # the board latched on by itself
        real_bring_up = ctrl.bring_up
        release = threading.Event()

        def blocking_bring_up():
            real_bring_up()
            release.wait(3.0)
            if case == "handshake_fails_after_a_press":
                raise RuntimeError("bring-up handshake timed out")

        ctrl.bring_up = blocking_bring_up
        mark = len(log)
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)
        assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
        assert bridge.weight_enabled is False  # its write returned; the latch still reads on
        if case == "second_press_in_bring_up":
            assert await asyncio.wait_for(bridge.toggle_resistance(from_button=True), 0.5) is False
            assert _motor_writes(log, "ctrl", mark) == ["disable_resistance"] * 2
            release.set()
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await init
        else:
            release.set()
            with pytest.raises(RuntimeError, match="handshake timed out"):
                await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        assert "enable_resistance" not in _motor_writes(log, "ctrl", mark)
    finally:
        await _stop_loop(bridge)


async def test_weight_off_during_a_reinit_from_weight_on_does_not_publish_idle(monkeypatch):
    """A WEIGHT OFF that goes past the lock of a re-init that started with the weight on returns
    as soon as its write did. The board may still report the latch on: until the re-init has
    confirmed off itself, the bridge must not read IDLE_WEIGHT_OFF."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    ctrl.disable_takes_effect = False  # the latch stays on
    real_bring_up = ctrl.bring_up
    in_handshake = threading.Event()
    release = threading.Event()

    def blocking_bring_up():
        real_bring_up()
        in_handshake.set()
        release.wait(3.0)

    ctrl.bring_up = blocking_bring_up
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_handshake.is_set)
        await asyncio.wait_for(bridge.disable_resistance(), timeout=0.5)  # returned at once
        assert not init.done()  # the handshake is still blocked
        assert ctrl.telemetry.device_enabled is True
        assert bridge.state == "FAULT"  # not IDLE_WEIGHT_OFF on a write that returned
        release.set()
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
            await init
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


@pytest.mark.parametrize("case", ["off_fails_during_finish", "off_pending_after_weight_on"])
async def test_reinit_publishes_idle_only_after_the_weight_offs_drain(monkeypatch, case):
    """IDLE_WEIGHT_OFF is published at the end of a bring-up, not while it still waits for the
    WEIGHT OFFs sent past its lock. A WEIGHT OFF that failed during the arm-sensor queries keeps
    FAULT, and a re-init that started with the weight possibly on reads FAULT until the drain
    and the checks after it are done."""
    if case == "off_fails_during_finish":
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        log: list = []
        ctrl = LinkFakeController("ctrl", log)
        bridge = MotorBridge(
            make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl
        )
        await bridge.initialize()  # idle, weight off
    else:
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    real_disable = ctrl.disable_resistance
    in_poll = threading.Event()
    go_on = threading.Event()
    release_off = threading.Event()

    def send_raw(*_args, **_kwargs):  # the arm-sensor queries in _bring_up_finish()
        if not in_poll.is_set():
            in_poll.set()
            go_on.wait(3.0)

    def disable_eio():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")

    def slow_disable():  # still writing when the bring-up reaches the drain
        ctrl.disable_resistance = real_disable
        release_off.wait(3.0)
        real_disable()

    ctrl.send_raw = send_raw
    states_at_drain: list = []
    real_drain = bridge._end_bring_up_offs

    async def record_then_drain():
        states_at_drain.append(bridge.state)
        return await real_drain()

    bridge._end_bring_up_offs = record_then_drain
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_poll.is_set)
        if case == "off_fails_during_finish":
            ctrl.disable_resistance = disable_eio
            with pytest.raises(OSError):
                await bridge.disable_resistance()
            assert bridge.state == "FAULT"
            go_on.set()
            with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
                await init
            assert states_at_drain == ["FAULT"]
            assert bridge.state == "FAULT" and bridge.weight_enabled is True
        else:
            ctrl.disable_resistance = slow_disable
            off = asyncio.ensure_future(bridge.disable_resistance())
            await asyncio.sleep(0.05)
            go_on.set()
            assert await _wait_for(lambda: states_at_drain)
            await asyncio.sleep(0.05)
            assert not init.done()  # waiting for the WEIGHT OFF
            assert states_at_drain == ["FAULT"] and bridge.state == "FAULT"
            release_off.set()
            await off
            await init
            assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
    finally:
        go_on.set()
        release_off.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_keeps_the_lock_until_the_handshake_thread_returns(monkeypatch):
    """swolectl's bring_up() runs in a worker thread that cancelling can't stop. A bring-up
    cancelled during its handshake keeps _cmd_lock until that thread has returned, so the next
    bring-up on the same controller can't interleave with it, and ends in FAULT."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    real_bring_up = ctrl.bring_up
    in_handshake = threading.Event()
    release = threading.Event()
    handshake_done = threading.Event()

    def blocking_bring_up():
        real_bring_up()
        in_handshake.set()
        release.wait(3.0)
        handshake_done.set()

    ctrl.bring_up = blocking_bring_up
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_handshake.is_set)
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the handshake thread
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert handshake_done.is_set()  # the lock was only released after the thread returned
        assert not bridge._cmd_lock.locked()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_keeps_the_lock_until_its_own_disengage_write_returns(
    monkeypatch,
):
    """The bring-up's own disengage runs in a worker thread too. Cancelled while that write is
    in flight, the bring-up keeps _cmd_lock until the write has returned, then ends in FAULT
    with the weight counted as possibly on."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    real_disable = ctrl.disable_resistance
    in_write = threading.Event()
    release = threading.Event()
    write_done = threading.Event()

    def blocking_disable():
        in_write.set()
        release.wait(3.0)
        real_disable()
        write_done.set()

    ctrl.disable_resistance = blocking_disable
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_write.is_set)
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the write
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert write_done.is_set()  # the lock was only released after the write returned
        assert not bridge._cmd_lock.locked()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_keeps_the_lock_until_its_arm_sensor_write_returns(monkeypatch):
    """The arm-sensor queries that finish a bring-up are worker-thread writes too. Cancelled
    while one is in flight, the bring-up keeps _cmd_lock until it returns, sends no further
    query, and ends in FAULT."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    calls = [0]
    in_write = threading.Event()
    release = threading.Event()
    write_done = threading.Event()

    def blocking_send_raw(*_args, **_kwargs):
        calls[0] += 1
        if calls[0] == 1:
            in_write.set()
            release.wait(3.0)
            write_done.set()

    ctrl.send_raw = blocking_send_raw
    try:
        init = asyncio.ensure_future(bridge.initialize())
        assert await _wait_for(in_write.is_set)
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the write
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert write_done.is_set()  # the lock was only released after the write returned
        assert not bridge._cmd_lock.locked()
        assert calls[0] == 1  # no further arm query after the cancellation
        assert bridge.state == "FAULT"
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_cancelled_bring_up_waits_for_its_weight_off_and_stays_in_fault(monkeypatch):
    """A bring-up cancelled while it waits for a WEIGHT OFF that went past its lock (e.g. daemon
    shutdown) keeps _cmd_lock until that write has finished and its result is recorded, then
    ends in FAULT with the weight counted as possibly on, not IDLE_WEIGHT_OFF."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "weight_on")
    _slow_handshake(ctrl, 0.3)
    real_disable = ctrl.disable_resistance
    calls = [0]
    release = threading.Event()
    write_done = threading.Event()

    def disable():
        calls[0] += 1
        if calls[0] == 1:  # the WEIGHT OFF sent during the handshake: still writing at the drain
            release.wait(3.0)
            real_disable()
            write_done.set()
        else:
            real_disable()

    ctrl.disable_resistance = disable
    real_finish = bridge._bring_up_finish
    finished = asyncio.Event()

    async def finish_then_mark(*args, **kwargs):
        await real_finish(*args, **kwargs)
        finished.set()

    bridge._bring_up_finish = finish_then_mark
    try:
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.1)  # inside the handshake
        off = asyncio.ensure_future(bridge.disable_resistance())
        assert await _wait_for(lambda: calls[0] == 1)
        await asyncio.wait_for(finished.wait(), timeout=3.0)  # now draining the WEIGHT OFF
        init.cancel()
        await asyncio.sleep(0.1)
        assert not init.done()  # still waiting for the write
        assert bridge._cmd_lock.locked()
        release.set()
        with pytest.raises(asyncio.CancelledError):
            await init
        assert write_done.is_set()  # the lock was only released after the write
        assert not bridge._cmd_lock.locked()
        await off  # the WEIGHT OFF itself completed normally
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        release.set()
        await _stop_loop(bridge)


async def test_reinit_that_finds_the_link_lost_after_the_lock_reconnects(monkeypatch):
    """Link loss declared while re-init waited for _cmd_lock: reconnect (new link, disengage
    first) instead of bringing up the dead handle."""
    bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
    fresh = LinkFakeController("fresh", log)
    bridge._controller_factory = lambda port: fresh
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        await bridge._cmd_lock.acquire()
        init = asyncio.ensure_future(bridge.initialize())
        await asyncio.sleep(0.05)
        ctrl.break_link()
        assert await _wait_for(lambda: any(e.get("reason") == "MOTOR_LINK_LOST" for e in events))
        bridge._cmd_lock.release()
        await init
        assert ctrl.closed is True
        assert bridge._controller is fresh
        assert [what for name, what in log if name == "fresh"][:2] == ["bring_up", "disable_resistance"]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        if bridge._cmd_lock.locked():
            bridge._cmd_lock.release()
        await _stop_loop(bridge)


async def test_read_only_reinit_from_fault_does_not_claim_a_disengage(monkeypatch, caplog):
    """A read-only daemon can't send a disengage (swolectl refuses it) nor enable. As on the
    reconnect path, re-init proceeds without one and says so; enables stay refused by swolectl."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    try:
        # e.g. the board latched on by itself and the guard's disengage was refused
        with pytest.raises(RuntimeError):
            await bridge.disable_resistance()
        assert bridge.state == "FAULT"
        mark = len(log)
        caplog.clear()
        with caplog.at_level("WARNING", logger="tonal-daemon"):
            await bridge.initialize()
        assert log[mark:] == [("ctrl", "bring_up")]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert any("read-only: no disengage sent" in r.getMessage() for r in caplog.records)
        assert not any("resistance off" in r.getMessage() for r in caplog.records)
    finally:
        await _stop_loop(bridge)


async def test_read_only_reinit_with_the_latch_on_does_not_report_off(monkeypatch):
    """A read-only daemon sends no disengage, so "not checked" must not read as "confirmed off":
    with the board's latch on, re-init keeps FAULT with the weight counted as possibly on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    await bridge.initialize()
    try:
        ctrl._new_sample(device_enabled=True)  # e.g. a handle button the firmware handles itself
        with pytest.raises(RuntimeError):
            await bridge.disable_resistance()
        assert bridge.state == "FAULT"
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
            await bridge.initialize()
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        # Once the board's own latch reads off, re-init reports off again.
        ctrl._new_sample(device_enabled=False)
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


async def test_read_only_reconnect_with_the_latch_on_does_not_report_off(monkeypatch):
    """Same on the reconnect path: the link is restored (no retry loop) but stays in FAULT with
    the weight counted as possibly on while the board's latch reads on."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log, latch_on=True)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    second.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=first, controller_factory=lambda port: second)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: any(e.get("type") == "motor_link" for e in events))
        restored = [e for e in events if e.get("type") == "motor_link"]
        assert [(e["status"], e["disengaged"]) for e in restored] == [("restored", False)]
        assert bridge._link_lost is False
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_read_only_initialize_during_an_outage_with_the_latch_on_reports_not_confirmed(
    monkeypatch,
):
    """initialize() during an outage (e.g. Switch to Custom Mode while reconnecting) reconnects
    itself. On a read-only daemon whose new link reports the latch on, that reconnect keeps the
    link but stays in FAULT: initialize() must not report success for it."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)  # loop won't retry
    log: list = []
    first = LinkFakeController("old", log)
    second = LinkFakeController("new", log, latch_on=True)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    second.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=first, controller_factory=lambda port: second)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        first.break_link()
        assert await _wait_for(lambda: bridge._link_lost), "link loss was not detected"
        with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
            await bridge.initialize()
        assert bridge._controller is second and second.closed is False  # link kept
        assert bridge._link_lost is False
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        mark = len(events)
        assert await _wait_for(
            lambda: any(
                e.get("type") == "telemetry" and not e.get("link_lost") for e in events[mark:]
            )
        ), "telemetry did not resume on the kept link"
    finally:
        await _stop_loop(bridge)


# --- Every fresh open disengages first: startup and Stock -> Custom (tonal-dsx.55 follow-up) --------


async def test_startup_with_the_latch_on_disengages_and_confirms_first(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)  # e.g. left on by a daemon that crashed
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    assert bridge.state == "DISCONNECTED"
    await bridge.initialize()
    try:
        assert _motor_writes(log, "ctrl")[:1] == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("board", ["confirms_off", "latch_stays_on"])
async def test_stock_to_custom_disengages_first_on_the_new_link(monkeypatch, board):
    """release_port() hands the board to the Stock app, which may leave resistance on (and
    release_port() marks the weight off even if its own disengage failed). The next open must
    disengage and confirm before reporting IDLE_WEIGHT_OFF."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    log: list = []
    first = LinkFakeController("first", log)
    after_stock = LinkFakeController("after_stock", log, latch_on=True)  # Stock left the weight on
    if board == "latch_stays_on":
        after_stock.disable_takes_effect = False
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: after_stock,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        await bridge.release_port()
        assert bridge.state == "STOCK_MODE" and bridge.weight_enabled is False
        ble = BLEHandleManager(make_test_config(mock_mode=False), lambda _: None, mock_mode=True)
        switcher = ModeSwitcher(bridge, ble, "http://192.168.1.50:3000")
        proc = MagicMock()
        proc.returncode = 0
        proc.communicate = AsyncMock(return_value=(b"", b""))
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ) as launch:
            res = await switcher.switch_to_custom()
        assert _motor_writes(log, "after_stock")[:1] == ["disable_resistance"]
        assert launch.call_count == 1  # the kiosk is put back on screen either way
        if board == "confirms_off":
            assert res["status"] == "success"
            assert bridge.state == "IDLE_WEIGHT_OFF"
            assert bridge.weight_enabled is False
            return
        assert res["status"] == "error" and "resistance off" in res["message"]
        assert bridge.state == "FAULT"
        assert bridge.weight_enabled is True
        with pytest.raises(RuntimeError, match="FAULT"):
            await bridge.enable_resistance()
        assert "enable_resistance" not in _motor_writes(log, "after_stock")
        # The link is up: telemetry flows and WEIGHT OFF still works
        mark = len(events)
        assert await _wait_for(lambda: any(e.get("type") == "telemetry" for e in events[mark:]))
        await bridge.disable_resistance()
        assert bridge.state == "FAULT"  # a plain disable doesn't clear FAULT; re-init does
        # Once the board does report off, re-init clears FAULT the safe way.
        after_stock.disable_takes_effect = True
        await bridge.initialize()
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert bridge.weight_enabled is False
    finally:
        await _stop_loop(bridge)


def test_startup_confirm_failure_keeps_the_daemon_up_in_fault(monkeypatch):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.setattr(motor_bridge_mod, "LINK_DISENGAGE_CONFIRM_SEC", 0.5)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    ctrl.disable_takes_effect = False  # the board never reports off
    made: list = []

    def make_bridge(config):
        cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
        bridge = MotorBridge(cfg, controller=ctrl)
        made.append(bridge)
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main, "BLEHandleManager", lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True)
    )
    monkeypatch.setattr(daemon_main, "LibrespotBridge", lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()))
    proc = MagicMock()
    proc.returncode = 0
    proc.communicate = AsyncMock(return_value=(b"", b""))

    with TestClient(daemon_main.app) as client:  # startup must not raise
        bridge = made[0]
        health = client.get("/health").json()
        assert health["state"] == "FAULT"
        assert health["weight_enabled"] is True
        assert bridge._loop_task is not None and not bridge._loop_task.done()
        assert _motor_writes(log, "ctrl") == ["disable_resistance"]

        # WEIGHT OFF still works (and doesn't clear FAULT)
        assert client.post("/api/motor/disable").status_code == 200
        assert client.get("/health").json()["state"] == "FAULT"

        # Diagnostics -> Switch to Custom Mode: still not confirmed -> 500, still FAULT
        with patch("asyncio.create_subprocess_shell", AsyncMock(return_value=proc)), patch(
            "asyncio.create_subprocess_exec", AsyncMock(return_value=proc)
        ):
            assert client.post("/api/mode/custom").status_code == 500
            assert client.get("/health").json()["state"] == "FAULT"
            ctrl.disable_takes_effect = True  # now the board reports off
            assert client.post("/api/mode/custom").status_code == 200
        health = client.get("/health").json()
        assert health["state"] == "IDLE_WEIGHT_OFF"
        assert health["weight_enabled"] is False


async def test_read_only_link_in_fault_keeps_publishing_frames_after_the_heartbeat_expires(
    monkeypatch,
):
    """A read-only link whose latch reads on stays in FAULT with the weight counted as possibly
    on. When the heartbeat then expires, the watchdog must not try a disengage swolectl refuses:
    that raised on every tick and stopped the telemetry frames."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    refused_calls = [0]

    def refused():
        refused_calls[0] += 1
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=0.2)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError, match="read-only"):
        await bridge.initialize()
    try:
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        await asyncio.sleep(0.4)  # no heartbeat: expired
        refused_before = refused_calls[0]
        mark = len(events)
        await asyncio.sleep(0.4)
        frames = [e for e in events[mark:] if e.get("type") == "telemetry"]
        assert len(frames) >= 5, "telemetry stopped after the heartbeat expired"
        # No refused disengage per tick. (The uncommanded-engage guard still tries at most once
        # every 2 s while the latch reads on; it handles the refusal itself.)
        assert refused_calls[0] - refused_before <= 1
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
    finally:
        await _stop_loop(bridge)


async def test_read_only_startup_starts_normally(monkeypatch, caplog):
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def refused():
        raise RuntimeError("motor commands are disabled by SafetyPolicy")

    ctrl.disable_resistance = refused
    cfg = make_test_config(mock_mode=False, watchdog_timeout_sec=60.0)
    cfg["safety"]["allow_motor_commands"] = False
    bridge = MotorBridge(cfg, controller=ctrl)
    with caplog.at_level("WARNING", logger="tonal-daemon"):
        await bridge.initialize()
    try:
        assert log == [("ctrl", "bring_up")]
        assert bridge.state == "IDLE_WEIGHT_OFF"
        assert any("read-only: no disengage sent" in r.getMessage() for r in caplog.records)
    finally:
        await _stop_loop(bridge)


async def test_link_lost_during_bring_up_keeps_fault(monkeypatch):
    """The telemetry loop declares link loss without _cmd_lock, so it can happen while
    initialize() is in the bring-up (here: during the arm-sensor queries)."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        def send_raw(*_args, **_kwargs):
            if not ctrl._stop.is_set():
                ctrl._stop.set()  # the reader exits; the loop notices while this call is in flight
                ctrl._thread.join(timeout=1.0)
                time.sleep(0.3)

        ctrl.send_raw = send_raw
        with pytest.raises(RuntimeError, match="link lost during bring-up"):
            await bridge.initialize()
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
        assert bridge.state == "FAULT"
    finally:
        await _stop_loop(bridge)


@pytest.mark.parametrize("reader_stops", ["after_confirm", "before_confirm"])
async def test_startup_whose_reader_stops_during_bring_up_goes_to_link_recovery(
    monkeypatch, reader_stops
):
    """At startup the telemetry loop isn't running yet, so nothing has set _link_lost when the
    reader thread dies during the bring-up. The bring-up checks the reader itself before it
    commits: no success after an earlier off confirmation, and no DisengageNotConfirmedError for
    a link that can't deliver telemetry. It hands the link to the reconnect instead."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    # before_confirm can only time out; after_confirm must really confirm, even on a slow runner.
    monkeypatch.setattr(
        motor_bridge_mod,
        "LINK_DISENGAGE_CONFIRM_SEC",
        0.3 if reader_stops == "before_confirm" else 2.0,
    )
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    confirmed: list = []  # results of the bring-up's disengage confirmation
    confirmed_before_stop: list = []

    def stop_reader():
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)

    if reader_stops == "after_confirm":
        def send_raw(*_args, **_kwargs):  # the arm-sensor queries, after the confirmed disengage
            ctrl._write("send_raw")
            if not confirmed_before_stop:
                confirmed_before_stop.append(confirmed == [True])
            stop_reader()

        ctrl.send_raw = send_raw
    else:
        real_disable = ctrl.disable_resistance

        def disable_then_reader_stops():
            stop_reader()
            real_disable()

        ctrl.disable_resistance = disable_then_reader_stops
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    real_confirm = bridge._send_disengage_after_reconnect

    async def confirm_and_record():
        result = await real_confirm()
        confirmed.append(result)
        return result

    bridge._send_disengage_after_reconnect = confirm_and_record
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    try:
        with pytest.raises(RuntimeError, match="link lost during bring-up") as raised:
            await bridge.initialize()
        assert not isinstance(raised.value, motor_bridge_mod.DisengageNotConfirmedError)
        if reader_stops == "after_confirm":
            # The confirmation succeeded before the reader stopped: link loss still wins.
            assert confirmed_before_stop == [True]
        assert bridge._link_lost is True  # the telemetry loop reconnects (disengage first)
        assert bridge.state == "FAULT"
        assert any(e.get("reason") == "MOTOR_LINK_LOST" for e in events)
    finally:
        await _stop_loop(bridge)


async def test_fault_with_the_latch_still_on_retries_the_disengage(monkeypatch):
    """FAULT never commands resistance, so weight_enabled True in FAULT only means "possibly on".
    If the startup disengage write fails once but the link stays usable and the board keeps
    reporting its latch on, the uncommanded-engage guard retries the disengage (at its bounded
    rate) instead of skipping because weight_enabled is True. FAULT stays."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)
    real_disable = ctrl.disable_resistance

    def disable_eio_once():
        ctrl.disable_resistance = real_disable
        ctrl._write("disable_resistance")
        raise OSError(5, "write failed: [Errno 5] I/O error")  # one-off; the link stays up

    ctrl.disable_resistance = disable_eio_once
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    with pytest.raises(motor_bridge_mod.DisengageNotConfirmedError):
        await bridge.initialize()
    try:
        assert bridge.state == "FAULT" and bridge.weight_enabled is True
        bridge.update_heartbeat()  # a kiosk keeps the watchdog fed
        # Both the board's latch and the bridge's bookkeeping: the fake publishes the latch off
        # in the executor thread before _disable_resistance_unlocked() resumes.
        assert await _wait_for(
            lambda: ctrl.telemetry.device_enabled is False and bridge.weight_enabled is False,
            timeout=3.0,
        )
        assert _motor_writes(log, "ctrl") == ["disable_resistance", "disable_resistance"]
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
        assert bridge.weight_enabled is False
        assert bridge.state == "FAULT"  # only a confirmed re-init clears FAULT
    finally:
        await _stop_loop(bridge)


async def test_latch_on_after_the_bring_up_confirmed_off_is_disengaged_by_the_guard(monkeypatch):
    """The bring-up's confirmation covers its settle window. If the board latches on later (here
    during the arm-sensor queries that finish the bring-up), that is an uncommanded engage: the
    bridge reports IDLE_WEIGHT_OFF with weight_enabled False, and the uncommanded-engage guard
    disengages it within its grace time."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    log: list = []
    ctrl = LinkFakeController("ctrl", log, latch_on=True)

    def send_raw(*_args, **_kwargs):
        if not any(what == "latched" for _n, what in log):
            log.append(("ctrl", "latched"))
            ctrl._new_sample(device_enabled=True)  # e.g. handle button 2, handled by firmware

    ctrl.send_raw = send_raw
    bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        assert bridge.state == "IDLE_WEIGHT_OFF" and bridge.weight_enabled is False
        assert ctrl.telemetry.device_enabled is True  # latched on after the confirmation
        assert await _wait_for(lambda: ctrl.telemetry.device_enabled is False, timeout=2.0)
        assert _motor_writes(log, "ctrl").count("disable_resistance") == 2
        assert any(e.get("reason") == "UNCOMMANDED_HARDWARE_ENGAGE" for e in events)
    finally:
        await _stop_loop(bridge)


def test_startup_link_loss_during_bring_up_keeps_the_daemon_up(monkeypatch):
    """The daemon stays up (FAULT, reconnecting) instead of exiting when the first bring-up loses
    its reader."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
    monkeypatch.delenv("MOCK_TONAL", raising=False)
    log: list = []
    ctrl = LinkFakeController("ctrl", log)

    def send_raw(*_args, **_kwargs):
        ctrl._stop.set()
        ctrl._thread.join(timeout=1.0)

    ctrl.send_raw = send_raw
    made: list = []

    def make_bridge(config):
        bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
        made.append(bridge)
        return bridge

    monkeypatch.setattr(daemon_main, "MotorBridge", make_bridge)
    monkeypatch.setattr(
        daemon_main, "BLEHandleManager", lambda cfg, cb, mock_mode=False: BLEHandleManager(cfg, cb, mock_mode=True)
    )
    monkeypatch.setattr(daemon_main, "LibrespotBridge", lambda mock_mode=False: MagicMock(start=AsyncMock(), stop=AsyncMock()))
    with TestClient(daemon_main.app) as client:  # startup must not raise
        assert client.get("/health").json()["state"] == "FAULT"
        assert made[0]._link_lost is True


@pytest.mark.parametrize("cause", ["disengage_retried_ok", "firmware_mismatch"])
async def test_reinit_from_fault_with_weight_off_still_disengages_first(monkeypatch, cause):
    """FAULT with weight_enabled False (the watchdog's retried disengage went through, or a
    firmware mismatch at bring-up) still gets a confirmed disengage before FAULT is cleared."""
    if cause == "disengage_retried_ok":
        bridge, ctrl, log = await _bridge_with_weight_possibly_on(monkeypatch, "disengage_failed")
        await bridge.disable_resistance()  # e.g. the watchdog's retry
    else:
        monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 1e9)
        log = []
        ctrl = LinkFakeController("ctrl", log)
        ctrl.last_announcement = SimpleNamespace(firmware_version="9.9.9.9")
        bridge = MotorBridge(make_test_config(mock_mode=False, watchdog_timeout_sec=60.0), controller=ctrl)
        with pytest.raises(RuntimeError, match="Firmware mismatch"):
            await bridge.initialize()
        ctrl.last_announcement = SimpleNamespace(firmware_version="5.2.18.0")
    assert bridge.state == "FAULT"
    assert bridge.weight_enabled is False
    try:
        ctrl._new_sample(device_enabled=True)  # don't take the daemon's word for it
        mark = len(log)
        await bridge.initialize()
        assert _motor_writes(log, "ctrl", mark)[:1] == ["disable_resistance"]
        assert ctrl.telemetry.device_enabled is False
        assert bridge.state == "IDLE_WEIGHT_OFF"
    finally:
        await _stop_loop(bridge)


def _frame_callbacks_by_kind(ctrl, bridge) -> dict:
    """Frame callbacks on a controller: the bridge's own handler, and the reconnect's latch tap."""
    kinds: dict = {}
    for cb in ctrl.callbacks:
        if cb == bridge._on_swolectl_frame:
            kind = "bridge"
        elif isinstance(getattr(cb, "__self__", None), motor_bridge_mod._LatchSampleTap):
            kind = "latch tap"
        else:
            kind = repr(cb)
        kinds[kind] = kinds.get(kind, 0) + 1
    return kinds


async def test_reinit_registers_the_frame_callback_once_per_controller(monkeypatch):
    """Re-init on the same live controller must not add _on_swolectl_frame (or the disengage's
    latch tap) again: each copy would run once more per frame. A new controller after a
    reconnect gets its own."""
    monkeypatch.setattr(motor_bridge_mod, "LINK_RECONNECT_INTERVAL_SEC", 0.05)

    class CallbackFake(LinkFakeController):
        def __init__(self, name, log):
            super().__init__(name, log)
            self.callbacks = []

        def add_frame_callback(self, cb):
            self.callbacks.append(cb)

    log: list = []
    first = CallbackFake("first", log)
    second = CallbackFake("second", log)
    bridge = MotorBridge(
        make_test_config(mock_mode=False, watchdog_timeout_sec=60.0),
        controller=first,
        controller_factory=lambda port: second,
    )
    events: list = []
    bridge.register_telemetry_callback(lambda ev: events.append(ev))
    await bridge.initialize()
    try:
        await bridge.initialize()
        await bridge.initialize()
        assert _frame_callbacks_by_kind(first, bridge) == {"bridge": 1, "latch tap": 1}

        first.break_link()
        assert await _wait_for(
            lambda: any(e.get("type") == "motor_link" and e.get("status") == "restored" for e in events)
        )
        assert bridge._controller is second
        await bridge.initialize()
        assert _frame_callbacks_by_kind(second, bridge) == {"bridge": 1, "latch tap": 1}
    finally:
        await _stop_loop(bridge)


@pytest.mark.asyncio
async def test_overlapping_declarations_reply_with_the_shown_declarations_save_result(
    tmp_path, monkeypatch
):
    """Two clients declare while a command holds the lock; the second save fails. Each reply's
    `persisted` must describe the declaration it shows, and the first is marked superseded."""
    path = tmp_path / "expected.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)
    bridge = MotorBridge(config)
    real_write = motor_bridge_mod.Path.write_text

    def read_only(self, *args, **kwargs):
        raise OSError(30, "Read-only file system", str(self))

    await bridge._cmd_lock.acquire()  # a command in flight
    try:
        first = asyncio.ensure_future(bridge.set_expected_accessory("HANDLES"))  # saved
        await asyncio.sleep(0)
        monkeypatch.setattr(motor_bridge_mod.Path, "write_text", read_only)
        second = asyncio.ensure_future(bridge.set_expected_accessory("BAR"))  # save fails
        await asyncio.sleep(0)
        monkeypatch.setattr(motor_bridge_mod.Path, "write_text", real_write)
    finally:
        bridge._cmd_lock.release()
    a, b = await first, await second

    assert json.loads(path.read_text(encoding="utf-8")) == {"expected_accessory": "HANDLES"}
    assert b["expected_accessory"] == "BAR"
    assert b["persisted"] is False
    assert b["superseded"] is False
    # Before the fix: {"expected_accessory": "BAR", "persisted": True}, though BAR isn't saved.
    assert a["expected_accessory"] == "BAR"
    assert a["persisted"] is False
    assert a["superseded"] is True
    assert bridge.accessory_expectation_state()["persisted"] is False


def test_persisted_state_after_restart_matches_the_kept_file(tmp_path):
    path = tmp_path / "expected.json"
    config = make_test_config(mock_mode=True)
    config["daemon"]["expected_accessory_path"] = str(path)
    assert MotorBridge(config).accessory_expectation_state()["persisted"] is True  # nothing kept
    path.write_text('{"expected_accessory": "BAR"}', encoding="utf-8")
    assert MotorBridge(config).accessory_expectation_state()["persisted"] is True
    path.write_text("{not json", encoding="utf-8")
    state = MotorBridge(config).accessory_expectation_state()
    assert state["expected_accessory"] == motor_bridge_mod.UNKNOWN_ACCESSORY
    assert state["persisted"] is False


def test_swolectl_experimental_rom_profiles_require_opt_in():
    from swolectl.messages import (
        EXPERIMENTAL_RESISTANCE_MODES,
        ResistanceMode,
        ResistanceProfile,
    )

    expected_flags = {
        ResistanceMode.BELL_ECCENTRIC: 0x0001,
        ResistanceMode.REVERSE_CHAINS_ECCENTRIC: 0x0002,
        ResistanceMode.CHAINS_ECCENTRIC: 0x0003,
        ResistanceMode.QUADRATIC_ECCENTRIC: 0x0005,
        ResistanceMode.PERTURBATION: 0x0006,
        ResistanceMode.REVERSE_CHAINS: 0x0007,
        ResistanceMode.ECCENTRIC_REDUCTION: 0x0008,
    }
    assert set(expected_flags.keys()) == set(EXPERIMENTAL_RESISTANCE_MODES)

    for mode, expected_flag in expected_flags.items():
        with pytest.raises(ValueError, match="experimental"):
            ResistanceProfile.for_mode(40.0, mode, intensity_percent=25.0)

        profile = ResistanceProfile.for_mode(
            40.0, mode, intensity_percent=25.0, allow_experimental=True
        )
        assert profile.base_tenths_lb == 400
        assert profile.modifier_04 == 100
        assert profile.flags == expected_flag
        assert profile.peak_tenths_lb == 500

        with pytest.raises(ValueError, match="between 0 and 60%"):
            ResistanceProfile.for_mode(
                40.0, mode, intensity_percent=65.0, allow_experimental=True
            )


@pytest.mark.asyncio
async def test_motor_bridge_experimental_modes_opt_in_and_revert():
    bridge = MotorBridge(make_test_config(mock_mode=True))
    assert bridge.experimental_modes_enabled is False

    # Refused before opt-in
    with pytest.raises(ValueError, match="Experimental resistance mode"):
        await bridge.set_target_weight(40.0, "perturbation", 25)

    # Allowed after opt-in
    res = await bridge.set_experimental_modes_enabled(True)
    assert res["experimental_modes_enabled"] is True

    await bridge.set_target_weight(40.0, "perturbation", 25)
    assert bridge.profile_mode == "perturbation"
    assert bridge.modifier_pct == 25

    # Clamps modifier_pct to 60% for experimental ROM modes and enforces max_weight
    await bridge.set_target_weight(40.0, "reverse_chains", 80)
    assert bridge.profile_mode == "reverse_chains"
    assert bridge.modifier_pct == 60

    with pytest.raises(ValueError, match="exceeds safety bounds"):
        await bridge.set_target_weight(150.0, "bell_eccentric", 50)

    # Disabling while disengaged reverts active experimental profile back to standard
    res_off = await bridge.set_experimental_modes_enabled(False)
    assert res_off["experimental_modes_enabled"] is False
    assert res_off["profile_mode"] == "standard"
    assert bridge.profile_mode == "standard"
    assert bridge.modifier_pct == 0


@pytest.mark.asyncio
async def test_motor_bridge_opt_out_while_engaged_reverts_before_reengage():
    from swolectl.messages import ResistanceMode, ResistanceProfile

    configured_profiles = []
    enabled_count = 0
    disabled_count = 0

    class FakeController:
        def __init__(self):
            self.configured_profile = None
            self.telemetry = type("T", (), {"device_enabled": False})()

        def configure_resistance(self, profile):
            self.configured_profile = profile
            configured_profiles.append(profile)

        def enable_resistance(self):
            nonlocal enabled_count
            enabled_count += 1
            self.telemetry.device_enabled = True

        def disable_resistance(self):
            nonlocal disabled_count
            disabled_count += 1
            # Simulate a fresh board telemetry frame confirming device_enabled == False
            self.telemetry = type("T", (), {"device_enabled": False})()

    ctrl = FakeController()
    bridge = MotorBridge(make_test_config(mock_mode=False), controller=ctrl)
    bridge.state = "IDLE_WEIGHT_OFF"

    await bridge.set_experimental_modes_enabled(True)
    await bridge.set_target_weight(40.0, "perturbation", 25)
    await bridge.enable_resistance()
    assert bridge.weight_enabled is True
    assert ctrl.configured_profile.flags == 0x0006

    # Opt out while weight is engaged: active lift is not mutated mid-set
    res_off = await bridge.set_experimental_modes_enabled(False)
    assert res_off["experimental_modes_enabled"] is False
    assert bridge.profile_mode == "perturbation"

    # Disengage weight
    await bridge.disable_resistance()
    assert bridge.weight_enabled is False

    # Re-engage: must revert to standard profile BEFORE enabling, even though configured_profile was cached
    await bridge.enable_resistance()
    assert bridge.profile_mode == "standard"
    assert bridge.modifier_pct == 0
    assert ctrl.configured_profile == ResistanceProfile.for_mode(40.0, ResistanceMode.BASIC)
    assert enabled_count == 2
    assert disabled_count == 1


def test_daemon_experimental_modes_endpoint_requires_enabled_field(monkeypatch):
    from fastapi.testclient import TestClient
    import src.main as daemon_main

    monkeypatch.setenv("MOCK_TONAL", "true")
    with TestClient(daemon_main.app) as client:
        resp = client.post("/api/motor/experimental-modes", json={})
        assert resp.status_code == 422
