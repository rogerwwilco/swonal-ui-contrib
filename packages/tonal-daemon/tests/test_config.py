"""Startup boundary tests: never open a listener or construct real hardware."""

from __future__ import annotations

import builtins
import json
import os
import subprocess
from pathlib import Path
from types import SimpleNamespace

import pytest

import src.main as daemon_main
from src.main import load_config


@pytest.fixture(autouse=True)
def isolated_startup(tmp_path, monkeypatch):
    monkeypatch.setattr(daemon_main, "BASE_DIR", tmp_path)
    monkeypatch.setattr(daemon_main, "_cli_mock_override", None)
    monkeypatch.setattr(daemon_main, "motor", None)
    for name in ("MOCK_TONAL", "MOCK_DAEMON_HOST", "DAEMON_PORT", "DAEMON_API_TOKEN"):
        monkeypatch.delenv(name, raising=False)


@pytest.fixture
def config_file(tmp_path):
    # A restrictive existing installation: neither its cap nor read-only intent may widen.
    config = {
        "daemon": {
            "host": "127.0.0.1", "port": 8765, "mock_mode": False,
            "watchdog_timeout_sec": 5.0, "api_token": "fixture-secret",
        },
        "serial": {
            "port": "/dev/fixture-only", "baudrate": 115200,
            "expected_board": "501-0100_rev004", "expected_firmware": "5.2.18.0",
        },
        "safety": {
            "allow_motor_commands": False,
            "minimum_resistance_lb": 7.0, "maximum_resistance_lb": 60.0,
            "bar_tilt_cutoff_enabled": True,
            "bar_tilt_threshold_delta": 35.0, "bar_tilt_dwell_ms": 250,
        },
        "bluetooth": {},
    }
    path = tmp_path / "config.yaml"
    # JSON is valid YAML and keeps these fixture writes independent of the YAML loader.
    path.write_text(json.dumps(config), encoding="utf-8")
    return path, config


def test_valid_config_preserves_existing_restrictions(config_file):
    path, expected = config_file
    assert load_config(str(path)) == expected


@pytest.mark.parametrize("enabled", [True, False])
def test_explicit_experimental_mode_boolean_is_preserved(config_file, enabled):
    path, config = config_file
    config["safety"]["experimental_modes_enabled"] = enabled
    path.write_text(json.dumps(config))
    assert load_config(str(path))["safety"]["experimental_modes_enabled"] is enabled


@pytest.mark.parametrize("value", ["false", "true", 0, 1, None, [], {}])
def test_nonboolean_experimental_mode_cannot_opt_in(config_file, value):
    path, config = config_file
    config["safety"]["experimental_modes_enabled"] = value
    path.write_text(json.dumps(config))
    with pytest.raises(RuntimeError, match="experimental_modes_enabled"):
        load_config(str(path))


def test_zero_tilt_threshold_and_dwell_preserve_stricter_existing_cutoff(config_file):
    path, config = config_file
    config["safety"]["bar_tilt_threshold_delta"] = 0
    config["safety"]["bar_tilt_dwell_ms"] = 0
    path.write_text(json.dumps(config))
    assert load_config(str(path)) == config


@pytest.mark.parametrize("seconds", [0, 15.0])
def test_optional_inactivity_timeout_preserves_explicit_setting(config_file, seconds):
    path, config = config_file
    config["safety"]["inactivity_cutoff_sec"] = seconds
    path.write_text(json.dumps(config))
    assert load_config(str(path)) == config


@pytest.mark.parametrize("value", [".nan", ".inf", "false", '"false"', "-1"])
def test_invalid_inactivity_timeout_cannot_disable_cutoff(config_file, value):
    path, config = config_file
    # Use YAML literals so NaN/Inf actually parse as floats rather than JSON strings.
    config["safety"]["inactivity_cutoff_sec"] = "REPLACE_ME"
    document = json.dumps(config).replace('"REPLACE_ME"', value)
    path.write_text(document)
    with pytest.raises(RuntimeError, match="inactivity_cutoff_sec"):
        load_config(str(path))


def test_real_startup_requires_config_and_never_uses_example(tmp_path):
    (tmp_path / "config.example.yaml").write_text("daemon: {mock_mode: false}\n")
    with pytest.raises(RuntimeError, match="config.yaml"):
        load_config()


def test_explicit_missing_path_does_not_fall_back_to_default(config_file):
    path, _ = config_file
    with pytest.raises(RuntimeError, match="missing.yaml"):
        load_config(str(path.parent / "missing.yaml"))


@pytest.mark.parametrize("mock", [False, True])
def test_malformed_config_stops_startup(config_file, monkeypatch, mock):
    path, _ = config_file
    path.write_text("daemon: [unterminated\napi_token: fixture-secret\n")
    if mock:
        monkeypatch.setenv("MOCK_TONAL", "true")
    with pytest.raises(RuntimeError, match="parse") as error:
        load_config(str(path))
    assert "fixture-secret" not in str(error.value)


def test_unreadable_config_stops_startup(config_file, monkeypatch):
    path, _ = config_file
    real_open = builtins.open

    def denied_open(candidate, *args, **kwargs):
        if str(candidate) == str(path):
            raise PermissionError("fixture-secret must not be logged")
        return real_open(candidate, *args, **kwargs)

    monkeypatch.setattr(builtins, "open", denied_open)
    with pytest.raises(RuntimeError, match="read") as error:
        load_config(str(path))
    assert "fixture-secret" not in str(error.value)


def test_missing_yaml_loader_does_not_enable_motor_writes(config_file, monkeypatch):
    path, _ = config_file
    monkeypatch.setattr(daemon_main, "yaml", None)
    with pytest.raises(RuntimeError, match="PyYAML"):
        load_config(str(path))


@pytest.mark.parametrize("document", ["", "null", "[]", "true", "daemon: []", "daemon: null"])
def test_invalid_config_shape_is_rejected(tmp_path, document):
    path = tmp_path / "config.yaml"
    path.write_text(document)
    with pytest.raises(RuntimeError):
        load_config(str(path))


@pytest.mark.parametrize("section, field, value", [
    ("daemon", "host", "0.0.0.0"),
    ("daemon", "host", "192.0.2.1"),
    ("daemon", "mock_mode", "false"),
    ("daemon", "port", True),
    ("daemon", "port", 65536),
    ("daemon", "watchdog_timeout_sec", 0),
    ("daemon", "watchdog_timeout_sec", float("inf")),
    ("daemon", "api_token", False),
    ("serial", "port", ""),
    ("serial", "baudrate", -1),
    ("safety", "allow_motor_commands", "false"),
    ("safety", "minimum_resistance_lb", 0),
    ("safety", "maximum_resistance_lb", 201),
    ("safety", "maximum_resistance_lb", float("nan")),
    ("safety", "maximum_resistance_lb", 6),
    ("safety", "bar_tilt_cutoff_enabled", "false"),
    ("safety", "bar_tilt_threshold_delta", -1),
    ("safety", "bar_tilt_dwell_ms", -1),
])
def test_invalid_safety_setting_is_rejected(config_file, section, field, value):
    path, config = config_file
    config[section][field] = value
    path.write_text(json.dumps(config))
    with pytest.raises(RuntimeError, match=field):
        load_config(str(path))


@pytest.mark.parametrize("section, field", [
    ("daemon", "mock_mode"), ("daemon", "host"),
    ("daemon", "watchdog_timeout_sec"), ("serial", "port"),
    ("safety", "allow_motor_commands"), ("safety", "maximum_resistance_lb"),
])
def test_real_config_requires_explicit_safety_settings(config_file, section, field):
    path, config = config_file
    del config[section][field]
    path.write_text(json.dumps(config))
    with pytest.raises(RuntimeError, match=field):
        load_config(str(path))


@pytest.mark.parametrize("switch", ["cli", "env"])
def test_explicit_mock_works_without_config_or_yaml_loader(monkeypatch, switch):
    monkeypatch.setattr(daemon_main, "yaml", None)
    if switch == "cli":
        monkeypatch.setattr(daemon_main, "_cli_mock_override", True)
    else:
        monkeypatch.setenv("MOCK_TONAL", "true")
    config = load_config()
    assert config["daemon"]["mock_mode"] is True
    assert config["daemon"]["host"] == "127.0.0.1"
    assert config["safety"]["allow_motor_commands"] is False


def test_mock_does_not_ignore_an_explicit_missing_file(tmp_path, monkeypatch):
    monkeypatch.setenv("MOCK_TONAL", "true")
    with pytest.raises(RuntimeError):
        load_config(str(tmp_path / "missing.yaml"))


def test_mock_config_and_explicit_container_bind_remain_supported(tmp_path, monkeypatch):
    path = tmp_path / "config.yaml"
    path.write_text("daemon: {mock_mode: true}\n")
    monkeypatch.setenv("MOCK_DAEMON_HOST", "0.0.0.0")
    config = load_config(str(path))
    assert config["daemon"]["mock_mode"] is True
    assert config["daemon"]["host"] == "0.0.0.0"
    assert config["safety"]["allow_motor_commands"] is False


def test_mock_host_override_cannot_widen_real_config(config_file, monkeypatch):
    path, _ = config_file
    monkeypatch.setenv("MOCK_DAEMON_HOST", "0.0.0.0")
    with pytest.raises(RuntimeError, match="mock"):
        load_config(str(path))


@pytest.mark.parametrize("value", ["not-a-port", "0", "65536"])
def test_invalid_port_override_is_rejected(config_file, monkeypatch, value):
    path, _ = config_file
    monkeypatch.setenv("DAEMON_PORT", value)
    with pytest.raises(RuntimeError, match="port|PORT"):
        load_config(str(path))


def test_forced_mock_does_not_ignore_invalid_boolean(config_file, monkeypatch):
    path, config = config_file
    config["daemon"]["mock_mode"] = None
    path.write_text(json.dumps(config))
    monkeypatch.setenv("MOCK_TONAL", "true")
    with pytest.raises(RuntimeError, match="mock_mode"):
        load_config(str(path))


@pytest.mark.asyncio
async def test_invalid_config_prevents_hardware_construction(monkeypatch):
    constructed = []
    monkeypatch.setattr(daemon_main, "load_config", load_config)
    monkeypatch.setattr(daemon_main, "MotorBridge", lambda config: constructed.append(config))
    with pytest.raises(RuntimeError):
        async with daemon_main.lifespan(daemon_main.app):
            pytest.fail("invalid configuration reached startup")
    assert constructed == []


def test_entry_point_failure_prevents_listener_start(monkeypatch):
    import uvicorn

    calls = []
    monkeypatch.setattr(daemon_main, "load_config", load_config)
    monkeypatch.setattr("sys.argv", ["tonal-daemon"])
    monkeypatch.setattr(uvicorn, "run", lambda *args, **kwargs: calls.append(kwargs))
    with pytest.raises(RuntimeError):
        daemon_main.entry_point()
    assert calls == []


@pytest.mark.parametrize("host", ["127.0.0.1", "0.0.0.0"])
def test_mock_entry_point_uses_validated_bind_and_port(monkeypatch, host):
    import uvicorn

    calls = []
    monkeypatch.setattr(daemon_main, "load_config", load_config)
    monkeypatch.setattr("sys.argv", ["tonal-daemon", "--mock"])
    monkeypatch.setenv("DAEMON_PORT", "8877")
    if host != "127.0.0.1":
        monkeypatch.setenv("MOCK_DAEMON_HOST", host)
    monkeypatch.setattr(uvicorn, "run", lambda *args, **kwargs: calls.append(kwargs))
    daemon_main.entry_point()
    assert calls == [{"host": host, "port": 8877, "log_level": "info"}]


@pytest.mark.parametrize("valid", [True, False])
def test_config_only_cli_never_constructs_hardware_or_listener(config_file, monkeypatch, valid):
    import uvicorn

    path, _ = config_file
    if not valid:
        path.write_text("daemon: [unterminated\n")

    def unexpected_start(*args, **kwargs):
        pytest.fail("configuration preflight attempted to start hardware or a listener")

    monkeypatch.setattr(daemon_main, "load_config", load_config)
    monkeypatch.setattr(daemon_main, "MotorBridge", unexpected_start)
    monkeypatch.setattr(uvicorn, "run", unexpected_start)
    monkeypatch.setattr("sys.argv", ["tonal-daemon", "--check-config", str(path)])
    if valid:
        daemon_main.entry_point()
    else:
        with pytest.raises(RuntimeError, match="parse"):
            daemon_main.entry_point()


@pytest.mark.parametrize("adb_status, output, allowed", [
    (0, "DaemonConfigError: Real hardware requires daemon.host to be loopback", False),
    (1, "adb connection failed", False),
    (0, "SWONAL_DAEMON_CONFIG_OK\r\n", True),
])
def test_installer_preflight_stops_before_copy_on_missing_success_sentinel(adb_status, output, allowed):
    script = (Path(__file__).resolve().parents[3] / "scripts" / "install-device.sh").read_text()
    # Execute only the real preflight block, with adb replaced by an inert shell function.
    # Everything after this block (including the daemon copy and restart) is unreachable on failure.
    begin = script.index("  # Validate the NEW loader")
    end = script.index("  DAEMON_SYNC_OUT=", begin)
    block = script[begin:end]
    program = """set -euo pipefail
fake_adb() { printf '%s\\n' "$FAKE_ADB_OUTPUT"; return "$FAKE_ADB_STATUS"; }
ADB=(fake_adb)
""" + block + '\nprintf "INSTALLATION_CAN_CONTINUE\\n"\n'
    result = subprocess.run(
        ["bash", "-c", program], capture_output=True, text=True, check=False,
        env={"PATH": os.environ["PATH"], "FAKE_ADB_STATUS": str(adb_status), "FAKE_ADB_OUTPUT": output},
    )
    assert (result.returncode == 0) is allowed
    assert ("INSTALLATION_CAN_CONTINUE" in result.stdout) is allowed
    if not allowed:
        assert "/data/swonal/packages/tonal-daemon/config.yaml" in result.stderr
        assert "not replaced or restarted" in result.stderr


@pytest.mark.parametrize("mode", [None, False])
def test_missing_auth_token_denies_nonlocal_real_or_uninitialized_daemon(monkeypatch, mode):
    bridge = None if mode is None else SimpleNamespace(mock_mode=mode, config={})
    monkeypatch.setattr(daemon_main, "motor", bridge)
    assert not daemon_main._is_authorized_request("192.0.2.10", None)
    assert daemon_main._is_authorized_request("127.0.0.1", None)


def test_explicit_mock_and_authenticated_remote_clients_remain_supported(monkeypatch):
    monkeypatch.setattr(daemon_main, "motor", SimpleNamespace(mock_mode=True, config={}))
    assert daemon_main._is_authorized_request("192.0.2.10", None)
    monkeypatch.setenv("DAEMON_API_TOKEN", "fixture-secret")
    assert not daemon_main._is_authorized_request("192.0.2.10", None)
    assert not daemon_main._is_authorized_request("192.0.2.10", "Bearer wrong")
    assert daemon_main._is_authorized_request("192.0.2.10", "Bearer fixture-secret")
