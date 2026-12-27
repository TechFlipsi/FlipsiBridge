"""Relay boot autostart: gateway-only guard + bounded retry.

Covers the two defects that made a naive "start the relay inside register()"
autostart unusable in practice: register() also runs in every cron/CLI process
that loads plugins (which then fought over the relay port), and a single start
attempt failed for good when the port was still held at gateway boot.
"""
import importlib.util
import logging
import pathlib
import sys
import threading

import tools
from tools.android_tool import relay_autostart_allowed, start_relay_with_retry

GATEWAY_ARGV = ["/usr/local/bin/hermes", "gateway", "run"]
PLUGIN_DIR = pathlib.Path(tools.__file__).resolve().parent.parent / "hermes-android-plugin"


def test_gateway_process_is_allowed():
    assert relay_autostart_allowed(environ={}, argv=GATEWAY_ARGV)


def test_cron_session_is_denied_even_with_gateway_argv():
    assert not relay_autostart_allowed(
        environ={"HERMES_CRON_SESSION": "cron-123"}, argv=GATEWAY_ARGV
    )


def test_non_gateway_processes_are_denied():
    for argv in (
        ["hermes", "cron", "run"],
        ["hermes", "chat"],
        ["hermes", "gateway", "status"],
        ["pytest"],
        [],
    ):
        assert not relay_autostart_allowed(environ={}, argv=argv)


def test_env_opt_out():
    for value in ("0", "false", "off", "No"):
        assert not relay_autostart_allowed(
            environ={"ANDROID_RELAY_AUTOSTART": value}, argv=GATEWAY_ARGV
        )


class _FlakyStart:
    def __init__(self, failures):
        self.failures = failures
        self.calls = 0

    def __call__(self, pairing_code, port=0):
        self.calls += 1
        if self.calls <= self.failures:
            raise RuntimeError("Relay failed to start")


def _never_running():
    return False


def test_retry_succeeds_first_attempt():
    start = _FlakyStart(failures=0)
    sleeps = []
    assert start_relay_with_retry(
        "code", 8766, sleep=sleeps.append, _start=start, _running=_never_running
    )
    assert start.calls == 1
    assert sleeps == []


def test_retry_outlives_a_port_still_held_at_boot():
    start = _FlakyStart(failures=2)
    sleeps = []
    assert start_relay_with_retry(
        "code", 8766, attempts=6, delay=10, sleep=sleeps.append,
        _start=start, _running=_never_running,
    )
    assert start.calls == 3
    assert sleeps == [10, 10]


def test_retry_gives_up_after_attempts_and_logs_error(caplog):
    start = _FlakyStart(failures=99)
    sleeps = []
    with caplog.at_level(logging.ERROR):
        assert not start_relay_with_retry(
            "code", 8766, attempts=4, sleep=sleeps.append,
            _start=start, _running=_never_running,
        )
    assert start.calls == 4
    assert sleeps == [10, 10, 10]
    assert any("gave up after 4 attempts" in r.getMessage() for r in caplog.records)


def test_relay_thread_alive_after_a_failed_start_counts_as_running():
    # start_relay raises after its 10 s readiness timeout while the relay thread
    # may still be alive and about to listen — that is success, not a retry case.
    start = _FlakyStart(failures=99)
    assert start_relay_with_retry("code", 8766, _start=start, _running=lambda: True)
    assert start.calls == 1


class _Ctx:
    def __init__(self):
        self.tools = 0

    def register_tool(self, **kwargs):
        self.tools += 1

    def register_hook(self, name, fn):
        pass

    def register_skill(self, **kwargs):
        pass


def test_register_spawns_no_autostart_thread_outside_the_gateway(monkeypatch):
    spec = importlib.util.spec_from_file_location(
        "hermes_android_plugin_under_test",
        PLUGIN_DIR / "__init__.py",
        submodule_search_locations=[str(PLUGIN_DIR)],
    )
    module = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, spec.name, module)
    monkeypatch.setenv("HERMES_CRON_SESSION", "cron-123")
    monkeypatch.setattr(sys, "argv", ["hermes", "gateway", "run"])  # cron wins over argv
    try:
        spec.loader.exec_module(module)
        ctx = _Ctx()
        module.register(ctx)
    finally:
        sys.modules.pop(spec.name, None)
    assert ctx.tools > 0
    assert not [t for t in threading.enumerate() if t.name == "android-relay-autostart"]
