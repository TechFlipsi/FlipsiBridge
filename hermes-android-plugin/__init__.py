"""
hermes-android plugin — registers 57 android_* tools through the hermes-agent
plugin system.

Install via the plugin catalog, or drop this folder into
~/.hermes/plugins/hermes-android and restart hermes. Configuration lives in
the user's profile (install prompt / `hermes config`): ANDROID_BRIDGE_URL and
ANDROID_BRIDGE_TOKEN — this plugin never reads or writes .env files itself.
"""

from pathlib import Path

from .android_tool import (
    _SCHEMAS,
    _HANDLERS,
    _check_requirements,
    android_pre_tool_call,
)


def register(ctx):
    """Called by hermes-agent plugin loader. Registers all android_* tools."""
    for tool_name, schema in _SCHEMAS.items():
        ctx.register_tool(
            name=tool_name,
            toolset="android",
            schema=schema,
            handler=_HANDLERS[tool_name],
            check_fn=(lambda: True) if tool_name == "android_setup" else _check_requirements,
        )

    # Risk-gated actions (SMS, calls, file deletion, intents/broadcasts, relay setup) route through Hermes' human-approval gate
    # (Teknium catalog review #6): interactive contexts prompt the person,
    # cron honours approvals.cron_mode, other unattended contexts refuse
    # (fail closed). The plugin never auto-approves.
    ctx.register_hook("pre_tool_call", android_pre_tool_call)

    # Register the usage skill so the agent learns to prefer the accessibility
    # tree (android_read_screen / android_find_nodes / android_tap_text) over
    # screenshot-based visual reading. Without this the agent defaults to
    # android_screenshot + vision for every screen inspection.
    try:
        ctx.register_skill(
            name="android",
            path=Path(__file__).resolve().parent / "skill.md",
            description=(
                "Control an Android phone remotely — navigate apps, tap, type, swipe. "
                "Load this before any android_* interaction: it explains how to read "
                "screens via the accessibility tree instead of screenshots."
            ),
        )
    except (AttributeError, TypeError):
        # hermes-agent older than the register_skill API — tools still work,
        # the skill just won't be discoverable.
        pass

    # Start the relay at gateway boot instead of waiting for the first
    # android_setup tool call. Lazy-only start meant every gateway restart left
    # the phone's bridge app with nothing to connect to until a tool happened to
    # run (observed: ~17 h outage after one restart). Fail-soft: any problem here
    # leaves the lazy android_setup path exactly as it was.
    def _autostart_relay():
        import logging

        from .android_relay import set_pairing_code
        from .android_tool import _bridge_token, _relay_port, start_relay_with_retry

        log = logging.getLogger("hermes_plugins.android_autostart")
        try:
            token = _bridge_token()
            if not token:
                log.warning("relay autostart skipped: no ANDROID_BRIDGE_TOKEN configured")
                return
            port = _relay_port()
            if start_relay_with_retry(token, port, log=log):
                set_pairing_code(token)
                log.info("relay autostart ok on port %d", port)
        except Exception as exc:  # noqa: BLE001
            log.warning("relay autostart error: %s", exc)

    # Gateway process only: register() also runs in every cron/CLI process that
    # loads plugins, and those must never own the relay port (see
    # relay_autostart_allowed).
    try:
        from .android_tool import relay_autostart_allowed

        if relay_autostart_allowed():
            import threading

            threading.Thread(
                target=_autostart_relay, name="android-relay-autostart", daemon=True
            ).start()
    except Exception:
        pass
