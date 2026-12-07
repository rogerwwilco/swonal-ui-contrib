"""FastAPI entry point and WebSocket telemetry/command hub (:8765) for tonal-daemon."""
from __future__ import annotations

import argparse
import asyncio
from contextlib import asynccontextmanager
import hmac
import json
import logging
import math
import os
from pathlib import Path
import time
from typing import Optional

from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from pydantic import BaseModel

try:
    import yaml
except ImportError:
    yaml = None

from src.ble_handles import BLEHandleManager
from src.librespot_bridge import LibrespotBridge
from src.mode_switcher import ModeSwitcher
from src.motor_bridge import (
    ButtonEngageRefused,
    DisengageNotConfirmedError,
    LinkLostDuringBringUpError,
    MotorBridge,
    MotorLoadRefused,
)

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
logger = logging.getLogger("tonal-daemon")

BASE_DIR = Path(__file__).resolve().parent.parent

active_websockets: list[WebSocket] = []
motor: Optional[MotorBridge] = None
ble: Optional[BLEHandleManager] = None
switcher: Optional[ModeSwitcher] = None
librespot: Optional[LibrespotBridge] = None
_cli_mock_override: Optional[bool] = None


class SpotifyAuthRequest(BaseModel):
    access_token: Optional[str] = None
    reset: bool = False


class MaintenanceLockRequest(BaseModel):
    locked: bool


class ExperimentalModesRequest(BaseModel):
    enabled: bool


class MockBleEventRequest(BaseModel):
    action: str = "toggle_weight"


class MockBarTiltRequest(BaseModel):
    delta: float = 45.0
    duration_sec: float = 0.6
    auto_enable: bool = False


class MockArmPositionsRequest(BaseModel):
    accessory: Optional[str] = None
    height_left: int = 4
    height_right: int = 4
    rot_left: int = 2
    rot_right: int = 2
    angle_left: int = 1
    angle_right: int = 1


class DaemonConfigError(RuntimeError):
    """Startup cannot safely proceed with the requested configuration."""


def _mock_config() -> dict:
    """Fresh defaults used only after the operator explicitly selects simulation."""
    return {
        "daemon": {
            "host": "127.0.0.1", "port": 8765, "mock_mode": True,
            "watchdog_timeout_sec": 5.0,
        },
        "serial": {
            "port": "/dev/ttyACM0", "baudrate": 115200,
            "expected_board": "501-0100_rev004", "expected_firmware": "5.2.18.0",
        },
        "safety": {
            "allow_motor_commands": False,
            "minimum_resistance_lb": 5.0, "maximum_resistance_lb": 200.0,
            "bar_tilt_cutoff_enabled": True,
            "bar_tilt_threshold_delta": 35.0, "bar_tilt_dwell_ms": 250,
        },
        "bluetooth": {},
    }


def _validate_config(cfg: dict) -> None:
    """Reject missing or coerced safety settings before MotorBridge is constructed."""
    for section in ("daemon", "serial", "safety"):
        if not isinstance(cfg.get(section), dict):
            raise DaemonConfigError(f"Configuration requires a {section} mapping")
    if not isinstance(cfg.get("bluetooth", {}), dict):
        raise DaemonConfigError("Configuration bluetooth must be a mapping")

    def required(section: str, field: str, kind: type, allow_zero: bool = False):
        value = cfg[section].get(field)
        valid = type(value) is kind
        if kind is float:
            valid = (
                type(value) in (int, float)
                and math.isfinite(value)
                and (value >= 0 if allow_zero else value > 0)
            )
        elif kind is str:
            valid = isinstance(value, str) and bool(value.strip())
        if not valid:
            raise DaemonConfigError(f"Invalid or missing {section}.{field}")
        return value

    mock_mode = required("daemon", "mock_mode", bool)
    host = required("daemon", "host", str)
    if not mock_mode and host not in {"127.0.0.1", "::1", "localhost"}:
        raise DaemonConfigError("Real hardware requires daemon.host to be loopback (127.0.0.1)")
    port = required("daemon", "port", int)
    if not 1 <= port <= 65535:
        raise DaemonConfigError("daemon.port must be between 1 and 65535")
    required("daemon", "watchdog_timeout_sec", float)
    if "api_token" in cfg["daemon"] and not isinstance(cfg["daemon"]["api_token"], str):
        raise DaemonConfigError("daemon.api_token must be a string")
    for field in ("port", "expected_board", "expected_firmware"):
        required("serial", field, str)
    if required("serial", "baudrate", int) <= 0:
        raise DaemonConfigError("serial.baudrate must be positive")
    required("safety", "allow_motor_commands", bool)
    minimum = required("safety", "minimum_resistance_lb", float)
    maximum = required("safety", "maximum_resistance_lb", float)
    if minimum < 5.0:
        raise DaemonConfigError("safety.minimum_resistance_lb must be at least 5.0")
    if not minimum <= maximum <= 200.0:
        raise DaemonConfigError("safety.maximum_resistance_lb must be between the minimum and 200.0")
    required("safety", "bar_tilt_cutoff_enabled", bool)
    required("safety", "bar_tilt_threshold_delta", float, allow_zero=True)
    required("safety", "bar_tilt_dwell_ms", float, allow_zero=True)
    if "experimental_modes_enabled" in cfg["safety"]:
        required("safety", "experimental_modes_enabled", bool)
    if "inactivity_cutoff_sec" in cfg["safety"]:
        # Preserve the existing explicit zero-disable option; NaN/Inf must not disable it.
        required("safety", "inactivity_cutoff_sec", float, allow_zero=True)


def load_config(path: Optional[str] = None) -> dict:
    """Load exactly the requested file; only explicit simulation may omit config.yaml."""
    mock_requested = _cli_mock_override is True or os.getenv("MOCK_TONAL", "").strip().lower() in {
        "1", "true", "yes",
    }
    candidate = Path(path) if path is not None else BASE_DIR / "config.yaml"
    using_mock_defaults = False
    try:
        with open(candidate, "r", encoding="utf-8") as handle:
            document = handle.read()
    except FileNotFoundError:
        if path is not None or not mock_requested:
            raise DaemonConfigError(f"Required daemon config is missing: {candidate}") from None
        cfg = _mock_config()
        using_mock_defaults = True
    except (OSError, UnicodeError):
        raise DaemonConfigError(f"Cannot read daemon config: {candidate}") from None
    else:
        if yaml is None:
            raise DaemonConfigError("PyYAML is required to load daemon config; install pyyaml")
        try:
            cfg = yaml.safe_load(document)
        except yaml.YAMLError:
            # Parser errors can contain the source line, including a token. Never echo it.
            raise DaemonConfigError(f"Cannot parse daemon config: {candidate}") from None
        if not isinstance(cfg, dict):
            raise DaemonConfigError("Daemon config must contain a mapping")
        for section in ("daemon", "serial", "safety", "bluetooth"):
            if section in cfg and not isinstance(cfg[section], dict):
                raise DaemonConfigError(f"Configuration {section} must be a mapping")
        configured_mock = cfg.get("daemon", {}).get("mock_mode")
        if "mock_mode" in cfg.get("daemon", {}) and type(configured_mock) is not bool:
            raise DaemonConfigError("daemon.mock_mode must be a boolean")
        if mock_requested or configured_mock is True:
            # Partial mock configs are useful locally. A real config receives no defaults.
            defaults = _mock_config()
            for section in ("daemon", "serial", "safety", "bluetooth"):
                cfg[section] = dict(defaults[section], **cfg.get(section, {}))
            cfg["daemon"]["mock_mode"] = True

    if "MOCK_DAEMON_HOST" in os.environ:
        if cfg.get("daemon", {}).get("mock_mode") is not True:
            raise DaemonConfigError("MOCK_DAEMON_HOST requires explicit mock mode")
        cfg["daemon"]["host"] = os.environ["MOCK_DAEMON_HOST"]
    if "DAEMON_PORT" in os.environ:
        try:
            cfg["daemon"]["port"] = int(os.environ["DAEMON_PORT"])
        except (ValueError, KeyError):
            raise DaemonConfigError("DAEMON_PORT requires a valid daemon.port") from None
    _validate_config(cfg)
    if cfg["daemon"]["mock_mode"]:
        cfg["safety"]["allow_motor_commands"] = False
    if using_mock_defaults:
        logger.info("Using explicit mock configuration defaults")
    else:
        logger.info("Loaded daemon config from %s", candidate)
    return cfg


def _lan_exposure_warning(config: dict, mock_mode: bool) -> Optional[str]:
    """Return a warning when real motor hardware is reachable from the LAN without a token."""
    if mock_mode:
        return None
    daemon_cfg = config.get("daemon", {}) or {}
    host = str(daemon_cfg.get("host", "0.0.0.0")).strip()
    if host in LOOPBACK_HOSTS:
        return None
    token = os.getenv("DAEMON_API_TOKEN", "").strip() or str(daemon_cfg.get("api_token", "") or "").strip()
    if token:
        return None
    return (
        f"Motor daemon listens on {host} with no api_token: any device on the network can "
        "command resistance. Set daemon.api_token (or DAEMON_API_TOKEN), or set "
        "daemon.host to 127.0.0.1 if only the on-device kiosk needs it."
    )


async def _broadcast_payload(payload: str) -> None:
    stale: list[WebSocket] = []
    for ws in list(active_websockets):
        try:
            await ws.send_text(payload)
        except Exception:
            stale.append(ws)
    for ws in stale:
        if ws in active_websockets:
            active_websockets.remove(ws)


async def handle_ble_event(event: dict) -> None:
    """Smart Handle / Bar button (or MCB BLE relay) event: act on the motor, then broadcast it."""
    if motor is not None:
        action = event.get("action")
        try:
            if action == "toggle_weight":
                await motor.toggle_resistance(from_button=True)
            elif action == "emergency_stop":
                await motor.disable_resistance()
        except ButtonEngageRefused as exc:
            # An app declared (expect_accessory) the attachment of the step it shows and its
            # set_accessory hasn't landed: engaging now would use the old one (on a HANDLES -> BAR
            # step, with the bar-tilt cutout disarmed). Tell every client why nothing happened.
            logger.warning("Button engage refused: %s", exc)
            await _broadcast_payload(
                json.dumps(
                    {
                        "type": "safety_event",
                        "reason": exc.code,
                        "source": "button",
                        "expected_accessory": exc.expected_accessory,
                        "active_accessory": exc.active_accessory,
                        "message": str(exc),
                        "timestamp": time.time(),
                    }
                )
            )
        except Exception as exc:  # e.g. motor board link lost: refused, weight_enabled unchanged
            # Still broadcast below so the kiosk sees the button press. While the link is down the
            # board drops resistance when it stops hearing the host, and the reconnect sends a
            # disengage before anything else.
            logger.critical("BLE %s could not be applied to the motor: %s", action, exc)
    await _broadcast_payload(json.dumps(event))


async def _disengage_after_ws_loss(client_host: str) -> None:
    """Kiosk / last WebSocket client went away while weight was engaged: disengage."""
    try:
        await motor.disable_resistance()
    except Exception as exc:
        # Nothing to report to: the client is gone. A failed disengage leaves weight_enabled True
        # and the state FAULT, so nothing believes the weight is off. If the board link is down,
        # the board drops resistance when it stops hearing the host, and the reconnect disengages
        # before anything else.
        logger.critical(
            "Safety disengage after WebSocket client (%s) loss FAILED: %s", client_host, exc
        )


@asynccontextmanager
async def lifespan(_: FastAPI):
    """Initialize and cleanly tear down MotorBridge, BLEHandleManager, ModeSwitcher, and LibrespotBridge."""
    global motor, ble, switcher, librespot
    config = load_config()
    motor = MotorBridge(config)
    exposure_warning = _lan_exposure_warning(config, motor.mock_mode)
    if exposure_warning:
        logger.warning(exposure_warning)

    ble = BLEHandleManager(config, handle_ble_event, mock_mode=motor.mock_mode)
    server_url = config.get("daemon", {}).get(
        "server_url", config.get("server_url", "http://192.168.1.100:3000")
    )
    switcher = ModeSwitcher(motor, ble, server_url)

    def broadcast_telemetry(data: dict) -> None:
        if not active_websockets:
            return
        payload = json.dumps(data)
        try:
            loop = asyncio.get_running_loop()
            loop.create_task(_broadcast_payload(payload))
        except RuntimeError:
            pass

    main_loop = asyncio.get_running_loop()

    def on_mcb_ble_button(event: dict) -> None:
        main_loop.call_soon_threadsafe(
            lambda: main_loop.create_task(handle_ble_event(event))
        )

    motor.register_telemetry_callback(broadcast_telemetry)
    motor.register_ble_button_callback(on_mcb_ble_button)
    try:
        await motor.initialize()
    except DisengageNotConfirmedError as exc:
        # Link is up but the board didn't confirm resistance off: keep the daemon running in FAULT
        # (enables refused; /health, telemetry, the watchdog and WEIGHT OFF work) so it can be
        # cleared the safe way with Switch to Custom Mode, instead of exiting with the weight unknown.
        logger.critical("Daemon starting with the motor in FAULT: %s", exc)
    except LinkLostDuringBringUpError as exc:
        # The link dropped during the first bring-up: the telemetry loop is already reconnecting
        # (disengage first), as after any link loss. Stay up in FAULT rather than exit.
        logger.critical("Daemon starting with the motor link lost: %s", exc)
    await ble.start()
    librespot = LibrespotBridge(mock_mode=motor.mock_mode)
    await librespot.start()

    try:
        yield
    finally:
        if librespot is not None:
            await librespot.stop()
        if ble is not None:
            await ble.disconnect_all()
        if motor is not None:
            await motor.release_port()


app = FastAPI(title="Swonal Tonal Hardware Daemon", lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=[
        "http://127.0.0.1:3000",
        "http://localhost:3000",
        "http://127.0.0.1:8765",
        "http://localhost:8765",
    ],
    allow_credentials=False,
    allow_methods=["GET", "POST", "OPTIONS"],
    allow_headers=["Authorization", "Content-Type"],
)

LOOPBACK_HOSTS = {"127.0.0.1", "::1", "localhost", "testclient"}


def _configured_daemon_token() -> str:
    env_tok = os.getenv("DAEMON_API_TOKEN", "").strip()
    if env_tok:
        return env_tok
    if motor is not None:
        return str(motor.config.get("daemon", {}).get("api_token", "")).strip()
    return ""


def _is_authorized_request(client_host: str, auth_header: Optional[str], query_token: Optional[str] = None) -> bool:
    if client_host in LOOPBACK_HOSTS:
        return True
    expected = _configured_daemon_token()
    if not expected:
        # Only the deliberately initialized simulator permits tokenless remote clients.
        # A missing config/token must never grant access to real or uninitialized hardware.
        return motor is not None and motor.mock_mode is True
    provided = ""
    if auth_header and auth_header.lower().startswith("bearer "):
        provided = auth_header[7:].strip()
    elif query_token:
        provided = query_token.strip()
    return bool(provided) and hmac.compare_digest(provided, expected)


@app.middleware("http")
async def daemon_auth_middleware(request: Request, call_next):
    if request.url.path == "/health":
        return await call_next(request)
    client_host = getattr(request.client, "host", "") if request.client else ""
    if not _is_authorized_request(
        client_host,
        request.headers.get("authorization"),
        request.query_params.get("token"),
    ):
        return JSONResponse(status_code=401, content={"detail": "Unauthorized daemon request"})
    return await call_next(request)


@app.get("/health")
async def get_health():
    if motor is None:
        raise HTTPException(status_code=503, detail="Daemon not initialized")
    return {
        "status": "ok",
        "state": motor.state,
        "mode": "STOCK" if motor.state == "STOCK_MODE" else "CUSTOM",
        "weight_enabled": motor.weight_enabled,
        "target_weight_lb": motor.target_weight_lb,
        "profile_mode": motor.profile_mode,
        "modifier_pct": motor.modifier_pct,
        "accessory": motor.active_accessory,
        "expected_accessory": motor.expected_accessory,
        "rep_count": motor.rep_count,
        "mock_mode": motor.mock_mode,
        # Read-only copy of the configured safety range (safety.minimum/maximum_resistance_lb) so
        # clients can show and clamp the same range the daemon enforces on set_weight.
        "minimum_resistance_lb": motor.min_weight,
        "maximum_resistance_lb": motor.max_weight,
        "experimental_modes_enabled": motor.experimental_modes_enabled,
    }


def _requires_disengaged(data: dict) -> bool:
    """Opt-in flag on set_weight / set_accessory: refuse unless the weight is off (app-initiated loads).

    Only a JSON ``true`` counts, so older clients (no flag) keep today's behavior.
    """
    return data.get("require_disengaged") is True


def _load_refused_reply(command: str, exc: MotorLoadRefused) -> str:
    return json.dumps(
        {"type": "error", "code": exc.code, "command": command, "message": str(exc)}
    )


@app.websocket("/ws")
async def websocket_endpoint(websocket: WebSocket):
    client_host = getattr(getattr(websocket, "client", None), "host", "")
    if not _is_authorized_request(
        client_host,
        websocket.headers.get("authorization"),
        websocket.query_params.get("token"),
    ):
        await websocket.close(code=4401)
        return
    await websocket.accept()
    active_websockets.append(websocket)
    try:
        while True:
            msg = await websocket.receive_text()
            data = json.loads(msg)
            msg_type = data.get("type")

            if msg_type == "ping":
                if motor is not None:
                    motor.update_heartbeat()
                await websocket.send_text(json.dumps({"type": "pong"}))
            elif msg_type == "set_weight":
                try:
                    await motor.set_target_weight(
                        weight_lb=float(data["weight_lb"]),
                        profile=data.get("profile", "standard"),
                        modifier_pct=int(data.get("modifier_pct", 0)),
                        require_disengaged=_requires_disengaged(data),
                    )
                except MotorLoadRefused as exc:
                    await websocket.send_text(_load_refused_reply(msg_type, exc))
                except (ValueError, KeyError) as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
            elif msg_type == "toggle_weight":
                try:
                    await motor.toggle_resistance()
                except RuntimeError as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
            elif msg_type == "enable_weight":
                try:
                    await motor.enable_resistance()
                except RuntimeError as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
            elif msg_type == "disable_weight":
                try:
                    await motor.disable_resistance()
                except RuntimeError as exc:  # e.g. motor board link lost
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
            elif msg_type == "set_accessory":
                try:
                    await motor.set_accessory(
                        str(data["accessory"]),
                        require_disengaged=_requires_disengaged(data),
                    )
                except MotorLoadRefused as exc:
                    await websocket.send_text(_load_refused_reply(msg_type, exc))
                except (ValueError, KeyError) as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": str(exc)})
                    )
            elif msg_type == "expect_accessory":
                # Opt-in: the attachment of the step this app shows (null clears it). While it
                # differs from the active one, handle / bar button presses can't engage.
                try:
                    raw = data["accessory"]
                    state = await motor.set_expected_accessory(None if raw is None else str(raw))
                except (ValueError, KeyError) as exc:
                    await websocket.send_text(
                        json.dumps({"type": "error", "command": msg_type, "message": str(exc)})
                    )
                else:
                    reply = dict(state, type="accessory_expectation")
                    if state.get("persisted") is False:
                        # Holds now, but a daemon restart would not keep it: flag it, so the
                        # kiosk doesn't count on it surviving one (it re-declares on reconnect).
                        reply["code"] = "NOT_PERSISTED"
                        reply["message"] = (
                            "Declared, but not saved: a daemon restart will not keep it"
                        )
                    await websocket.send_text(json.dumps(reply))
            elif msg_type == "set_arm_positions":
                if not motor.mock_mode:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": "Simulated arm overrides are disabled on live hardware"})
                    )
                else:
                    motor.set_arm_positions(
                        height_left=int(data.get("height_left", 4)),
                        height_right=int(data.get("height_right", 4)),
                        rot_left=int(data.get("rot_left", 2)),
                        rot_right=int(data.get("rot_right", 2)),
                        angle_left=int(data.get("angle_left", 1)),
                        angle_right=int(data.get("angle_right", 1)),
                    )
            elif msg_type == "reset_reps":
                motor.reset_reps()
            elif msg_type == "simulate_ble":
                if not motor.mock_mode:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": "Mock BLE simulation is disabled on live hardware"})
                    )
                else:
                    try:
                        await ble.simulate_action(str(data["action"]))
                    except (ValueError, KeyError) as exc:
                        await websocket.send_text(
                            json.dumps({"type": "error", "message": str(exc)})
                        )
            elif msg_type == "simulate_bar_tilt":
                if not motor.mock_mode:
                    await websocket.send_text(
                        json.dumps({"type": "error", "message": "Mock bar tilt simulation is disabled on live hardware"})
                    )
                else:
                    motor.trigger_bar_tilt(
                        delta=float(data.get("delta", 45.0)),
                        duration_sec=float(data.get("duration_sec", 0.6)),
                    )
    except WebSocketDisconnect:
        if websocket in active_websockets:
            active_websockets.remove(websocket)
        client_host = getattr(getattr(websocket, "client", None), "host", "")
        if motor is not None and motor.weight_enabled and (
            client_host in ("127.0.0.1", "::1", "localhost") or not active_websockets
        ):
            logger.warning(
                "Safety disengage: kiosk/last WebSocket client (%s) disconnected while weight was engaged.",
                client_host,
            )
            await _disengage_after_ws_loss(client_host)
    except Exception as exc:
        logger.error("WebSocket processing error: %s", exc)
        if websocket in active_websockets:
            active_websockets.remove(websocket)
        client_host = getattr(getattr(websocket, "client", None), "host", "")
        if motor is not None and motor.weight_enabled and (
            client_host in ("127.0.0.1", "::1", "localhost") or not active_websockets
        ):
            await _disengage_after_ws_loss(client_host)


@app.post("/api/mode/stock")
async def route_mode_stock():
    res = await switcher.switch_to_stock()
    if res["status"] == "error":
        raise HTTPException(status_code=500, detail=res["message"])
    return res


@app.post("/api/mode/custom")
async def route_mode_custom():
    res = await switcher.switch_to_custom()
    if res["status"] == "error":
        raise HTTPException(status_code=500, detail=res["message"])
    return res


def _require_mock_mode() -> None:
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    if not motor.mock_mode:
        raise HTTPException(
            status_code=403,
            detail="Mock simulation endpoints are disabled on live hardware",
        )


@app.post("/api/motor/disable")
async def route_motor_disable():
    """Dedicated safety-critical disengage endpoint (works in both live hardware and mock mode)."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        await motor.disable_resistance()
    except RuntimeError as exc:  # e.g. motor board link lost (reconnect disengages first)
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    return {
        "status": "ok",
        "weight_enabled": motor.weight_enabled,
        "state": motor.state,
    }


@app.post("/api/mock/ble-event")
async def route_mock_ble_event(req: MockBleEventRequest):
    _require_mock_mode()
    if ble is None:
        raise HTTPException(status_code=503, detail="BLE manager unavailable")
    try:
        event = await ble.simulate_action(req.action)
        return {"status": "ok", "event": event}
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc


@app.post("/api/mock/bar-tilt")
async def route_mock_bar_tilt(req: MockBarTiltRequest):
    _require_mock_mode()
    if req.auto_enable:
        await motor.set_accessory("BAR")
        if not motor.weight_enabled:
            await motor.enable_resistance()
    motor.trigger_bar_tilt(delta=req.delta, duration_sec=req.duration_sec)
    return {
        "status": "ok",
        "delta": req.delta,
        "duration_sec": req.duration_sec,
        "accessory": motor.active_accessory,
        "weight_enabled": motor.weight_enabled,
    }


@app.post("/api/mock/arm-positions")
async def route_mock_arm_positions(req: MockArmPositionsRequest):
    _require_mock_mode()
    if req.accessory:
        try:
            await motor.set_accessory(req.accessory)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
    motor.set_arm_positions(
        height_left=req.height_left,
        height_right=req.height_right,
        rot_left=req.rot_left,
        rot_right=req.rot_right,
        angle_left=req.angle_left,
        angle_right=req.angle_right,
    )
    return {"status": "ok", "accessory": motor.active_accessory}


@app.get("/api/calibration")
async def route_get_calibration():
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    return motor.get_calibration_status()


@app.post("/api/calibration/zero")
async def route_zero_calibration():
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    try:
        return {"status": "calibrated", **motor.zero_cable_offsets()}
    except RuntimeError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc


@app.get("/api/spotify/status")
async def route_spotify_status():
    if librespot is None:
        raise HTTPException(status_code=503, detail="Librespot bridge unavailable")
    return await librespot.get_status_async()


@app.post("/api/spotify/auth")
async def route_spotify_auth(req: SpotifyAuthRequest):
    if librespot is None:
        raise HTTPException(status_code=503, detail="Librespot bridge unavailable")
    return await librespot.restart_process(
        access_token=req.access_token, clear_credentials=req.reset
    )


@app.post("/api/spotify/wake")
async def route_spotify_wake():
    if librespot is None:
        raise HTTPException(status_code=503, detail="Librespot bridge unavailable")
    st = await librespot.get_status_async()
    if not st["running"]:
        return await librespot.restart_process()
    return st


@app.post("/api/motor/maintenance")
async def route_motor_maintenance(req: MaintenanceLockRequest):
    """Acquire/release motor maintenance lock (e.g., during kiosk APK updates)."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    return await motor.set_maintenance_lock(req.locked)


@app.post("/api/motor/experimental-modes")
async def route_motor_experimental_modes(req: ExperimentalModesRequest):
    """Enable/disable experimental unverified Tonal V1 firmware ROM curve modes."""
    if motor is None:
        raise HTTPException(status_code=503, detail="Motor bridge unavailable")
    return await motor.set_experimental_modes_enabled(req.enabled)


@app.post("/api/adb/reset")
async def route_adb_reset(request: Request):
    """Restart on-device adbd over TCP :5555 if a stale half-open socket wedges Wi-Fi ADB."""
    client_host = getattr(request.client, "host", "") if request.client else ""
    if client_host not in LOOPBACK_HOSTS and not _configured_daemon_token():
        logger.warning("ADB reset requested from %s (set DAEMON_API_TOKEN to enforce auth)", client_host)
    if motor is not None and motor.mock_mode:
        return {"status": "ok", "mock_mode": True}
    proc = await asyncio.create_subprocess_exec(
        "sh",
        "-c",
        "setprop service.adb.tcp.port 5555 && stop adbd && start adbd",
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    await asyncio.wait_for(proc.communicate(), timeout=5.0)
    return {"status": "ok", "restarted": True}


def entry_point() -> None:
    global _cli_mock_override
    parser = argparse.ArgumentParser(description="swonal-ui Hardware Daemon")
    parser.add_argument(
        "--mock", action="store_true", help="Enable mock hardware loop"
    )
    parser.add_argument(
        "--check-config", metavar="PATH",
        help="Validate a configuration file without starting hardware or a listener",
    )
    args = parser.parse_args()
    if args.mock:
        _cli_mock_override = True

    if args.check_config is not None:
        load_config(args.check_config)
        return

    config = load_config()
    host = config["daemon"]["host"]
    port = config["daemon"]["port"]

    import uvicorn

    uvicorn.run(app, host=host, port=port, log_level="info")


if __name__ == "__main__":
    entry_point()
