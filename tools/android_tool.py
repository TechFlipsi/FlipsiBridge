"""
hermes-android tool — registers android_* tools into hermes-agent registry.

NOTE: This file must be kept in sync with hermes-android-plugin/android_tool.py.
      The only difference is the import path for android_relay (see android_setup).
      Apply any bug fixes or feature changes to BOTH files.

Tools registered:
  - android_ping            check bridge connectivity
  - android_read_screen     get accessibility tree of current screen
  - android_tap             tap at coordinates or by node id
  - android_tap_text        tap element by visible text
  - android_type            type text into focused field
  - android_swipe           swipe gesture
  - android_open_app        launch app by package name
  - android_press_key       press hardware/software key (back, home, recents)
  - android_screenshot      capture screenshot as base64
  - android_scroll          scroll in direction
  - android_wait            wait for element to appear
  - android_get_apps        list installed apps
  - android_current_app     get foreground app package name
  - android_setup           start the relay with configured settings

Catalog-review fixes (Teknium, 08.11.2026): package-safe relay import (#1),
credentials only via Hermes' profile-scoped secret route — no .env parsing, no
os.environ writes, the pairing code is never a model-tool argument (#2), no
public-IP lookup (#5), approval-gated risky actions via a pre_tool_call hook
that Hermes resolves with request_tool_approval + android_macro refuses gated
steps (#6), English user-facing strings (#7).
  - android_clipboard_read  read phone clipboard
  - android_clipboard_write write text to phone clipboard
  - android_notifications   read recent phone notifications
  - android_long_press      long press for context menus, text selection
  - android_drag            drag from one point to another
  - android_describe_node   get detailed properties of a UI node
  - android_screen_hash     get lightweight hash for change detection
  - android_macro            execute a sequence of tool calls in order
  - android_location         get GPS location
  - android_send_sms         send SMS directly
  - android_call             initiate phone call
  - android_speak            speak text via TTS
  - android_speak_stop       stop TTS playback
  - android_events           read recent accessibility events
  - android_event_stream     enable/disable event capture
  - android_screen_record    record screen to video
  - android_mic_record       start microphone WAV recording
  - android_mic_stop         stop and finalize microphone recording
  - android_mic_status       inspect microphone recorder state
  - android_mic_fetch        stream a WAV to a local MEDIA file
  - android_files_list       list a directory in phone shared storage
  - android_files_search     recursive file-name search
  - android_files_count      count files by extension per root
  - android_file_get         stream any file to a local MEDIA path
  - android_read_widgets     read home-screen widgets
  - android_find_nodes       search UI nodes by text/class/clickable
  - android_diff_screen      diff screen against a previous hash
  - android_pinch            pinch zoom gesture
  - android_media            media playback control
  - android_search_contacts  search phone contacts
  - android_send_intent      launch an Android intent
  - android_broadcast        send a broadcast intent
"""

import json
import logging
import os
import sys
import time
import urllib.parse
import requests
from typing import Optional
from urllib.parse import quote

# ── Config ────────────────────────────────────────────────────────────────────
#
# Architecture: Phone connects OUT to Hermes server via WebSocket (NAT-friendly).
# A relay server runs on localhost and bridges HTTP tool calls to the phone.
#
#   Tools ──HTTP──> Relay (localhost:8766) ──WebSocket──> Phone
#
# For local/USB dev, tools can also talk directly to the phone's HTTP server
# by setting ANDROID_BRIDGE_URL to the phone's IP.


_APPROVAL_GATED_TOOLS = frozenset(
    {
        "android_send_sms",
        "android_call",
        "android_file_delete",
        "android_send_intent",
        "android_broadcast",
        "android_setup",
    }
)


def _get_secret(name: str, default: Optional[str] = None) -> Optional[str]:
    """Resolve a config value through Hermes' profile-scoped secret route
    (catalog review #2). This plugin never parses .env files and never writes
    os.environ; profile multiplexing cannot leak another profile's value here.

    Standalone editions (relay daemon, test runs) without the Hermes core on
    sys.path fall back to the process environment — the only credential source
    in that context (there is no profile concept that could leak).
    """
    try:
        from agent.secret_scope import get_secret as _core_get_secret
        from agent.secret_scope import UnscopedSecretError
    except ImportError:
        return os.getenv(name, default)
    try:
        return _core_get_secret(name, default)
    except UnscopedSecretError:
        # Multiplexing active but no profile scope bound to this thread:
        # treat as unset — callers fail closed on missing configuration.
        return default


def _bridge_url() -> str:
    """URL of the relay (default) or a direct phone connection.

    Fail-closed (W3-01): without ANDROID_BRIDGE_URL there is NO bridge URL —
    no hidden IP fallback, no default (the old /opt literal is gone). The user
    sets it via the plugin install prompt or 'hermes config'; it points at the
    relay (e.g. http://127.0.0.1:8766) or at a TLS reverse proxy in front of it.
    """
    url = _get_secret("ANDROID_BRIDGE_URL")
    if not url:
        raise ValueError(
            "ANDROID_BRIDGE_URL is not configured — set it in the profile .env "
            "via the install prompt or 'hermes config'; no default, fail-closed "
            "(W3-01).")
    return url


def _bridge_token() -> Optional[str]:
    """Relay auth token = the pairing code the user configured — never a model
    argument, never written by this plugin (catalog review #2)."""
    return _get_secret("ANDROID_BRIDGE_TOKEN")


def _relay_port() -> int:
    return int(os.getenv("ANDROID_RELAY_PORT", "8766"))


def relay_autostart_allowed(
    environ: Optional[dict] = None, argv: Optional[list] = None
) -> bool:
    """True only inside the gateway process.

    The plugin's ``register()`` runs in EVERY process that loads plugins — the
    gateway, but also each cron-job and CLI process. Only the gateway may own
    the relay port: elsewhere an autostart either fails on the occupied port
    (an ``address already in use`` error on every job run) or, while the
    gateway's relay is down, binds an ephemeral relay that dies with the job
    process and drops the phone's connection. Set ``ANDROID_RELAY_AUTOSTART=0``
    to disable the boot autostart entirely.
    """
    env = os.environ if environ is None else environ
    args = sys.argv if argv is None else argv
    if str(env.get("ANDROID_RELAY_AUTOSTART", "1")).strip().lower() in (
        "0",
        "false",
        "no",
        "off",
    ):
        return False
    if env.get("HERMES_CRON_SESSION"):
        return False
    return "gateway" in args and "run" in args


def start_relay_with_retry(
    pairing_code: str,
    port: int = 0,
    attempts: int = 6,
    delay: float = 10.0,
    sleep=time.sleep,
    log=None,
    _start=None,
    _running=None,
) -> bool:
    """Start the relay, retrying while the port is still held.

    At gateway boot the port can stay bound for a few seconds by the dying
    predecessor process or by a stale relay of another process; a single
    attempt then fails and the bridge stays without a relay until a manual
    ``android_setup``. Returns True once the relay is running.
    """
    if _start is None or _running is None:
        from tools.android_relay import is_relay_running, start_relay
        _start = _start or start_relay
        _running = _running or is_relay_running
    log = log or logging.getLogger(__name__)
    last = None
    attempts = max(1, int(attempts))
    for attempt in range(1, attempts + 1):
        try:
            _start(pairing_code, port)
            return True
        except Exception as exc:  # noqa: BLE001 — any start failure is worth a retry
            last = exc
            if _running():
                return True
            log.warning(
                "Relay autostart attempt %d/%d failed: %s", attempt, attempts, exc
            )
            if attempt < attempts:
                sleep(delay)
    log.error("Relay autostart gave up after %d attempts: %s", attempts, last)
    return False


def _timeout() -> float:
    return float(os.getenv("ANDROID_BRIDGE_TIMEOUT", "30"))


def _auth_headers() -> dict:
    """Build auth headers with pairing code if configured."""
    token = _bridge_token()
    if token:
        return {"Authorization": f"Bearer {token}"}
    return {}


def _check_requirements() -> bool:
    """Returns True if the relay is running and a phone is connected."""
    try:
        r = requests.get(f"{_bridge_url()}/ping", headers=_auth_headers(), timeout=2)
        if r.status_code == 200:
            data = r.json()
            return data.get("phone_connected", False) or data.get(
                "accessibilityService", False
            )
        return False
    except Exception:
        return False


def _extract_response(r: requests.Response) -> dict:
    """Extract JSON from a response, preserving error body on HTTP errors."""
    try:
        body = r.json()
    except (ValueError, requests.exceptions.JSONDecodeError):
        body = {"error": r.text or f"HTTP {r.status_code}"}

    if not r.ok:
        # If the body doesn't already have an error key, wrap it
        if "error" not in body:
            body = {"error": body}
        raise requests.exceptions.HTTPError(json.dumps(body), response=r)

    return body


def _post(path: str, payload: dict) -> dict:
    r = requests.post(
        f"{_bridge_url()}{path}",
        json=payload,
        headers=_auth_headers(),
        timeout=_timeout(),
    )
    return _extract_response(r)


def _get(path: str) -> dict:
    r = requests.get(
        f"{_bridge_url()}{path}", headers=_auth_headers(), timeout=_timeout()
    )
    return _extract_response(r)


# ── Tool implementations ───────────────────────────────────────────────────────


def android_ping() -> str:
    try:
        data = _get("/ping")
        return json.dumps({"status": "ok", "bridge": data})
    except Exception as e:
        return json.dumps({"status": "error", "message": str(e)})


def android_read_screen(include_bounds: bool = False, include_system_ui: bool = False) -> str:
    """
    Returns the accessibility tree of the current screen as JSON.
    Each node has: nodeId, text, contentDescription, className,
                   clickable, focusable, bounds (if include_bounds=True)

    System UI (status bar, navigation bar) is excluded by default for token
    efficiency. Set include_system_ui=True to include it. For navigation, prefer
    android_press_key("back"|"home"|"recents") — it does not need nav-bar nodes.
    """
    try:
        data = _get(
            f"/screen?bounds={str(include_bounds).lower()}"
            f"&system_ui={str(include_system_ui).lower()}"
        )
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_tap(
    x: Optional[int] = None, y: Optional[int] = None, node_id: Optional[str] = None
) -> str:
    """
    Tap at screen coordinates (x, y) or by accessibility node_id.
    Prefer node_id when available — it's more reliable than coordinates.
    """
    try:
        payload = {}
        if node_id:
            payload["nodeId"] = node_id
        elif x is not None and y is not None:
            payload["x"] = x
            payload["y"] = y
        else:
            return json.dumps({"error": "Provide either (x, y) or node_id"})
        data = _post("/tap", payload)
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_tap_text(text: str, exact: bool = False) -> str:
    """
    Tap the first element whose visible text matches `text`.
    exact=False uses contains matching. exact=True requires full match.
    Useful when you can see text on screen but don't have node IDs.
    """
    try:
        data = _post("/tap_text", {"text": text, "exact": exact})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_type(text: str, clear_first: bool = False) -> str:
    """
    Type text into the currently focused input field.
    Set clear_first=True to clear existing content before typing.
    """
    try:
        data = _post("/type", {"text": text, "clearFirst": clear_first})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_swipe(direction: str, distance: str = "medium") -> str:
    """
    Swipe in direction: up, down, left, right.
    distance: short, medium, long
    """
    try:
        data = _post("/swipe", {"direction": direction, "distance": distance})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_open_app(package: str) -> str:
    """
    Launch an app by its package name.
    Common packages:
      com.ubercab        - Uber
      com.whatsapp       - WhatsApp
      com.spotify.music  - Spotify
      com.google.android.apps.maps - Google Maps
      com.android.chrome - Chrome
      com.google.android.gm - Gmail
    """
    try:
        data = _post("/open_app", {"package": package})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_press_key(key: str) -> str:
    """
    Press a key. Supported keys:
      back, home, recents, power, notifications,
      quick_settings, lock_screen, take_screenshot, wake
    (wake = turn the screen on; power = long-press power menu)
    """
    try:
        data = _post("/press_key", {"key": key})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_screenshot() -> str:
    """
    Capture a screenshot of the Android screen.
    Saves to a temp file and returns the path.
    The gateway will auto-send the image to the user via MEDIA: tag.
    """
    try:
        import base64
        import tempfile

        data = _get("/screenshot")
        if "error" in data:
            return json.dumps(data)

        # Extract base64 image from the nested result
        result = data.get("data", data)
        img_b64 = result.get("image", "")
        if not img_b64:
            return json.dumps({"error": "No image data returned"})

        # Save to temp file
        img_bytes = base64.b64decode(img_b64)
        tmp = tempfile.NamedTemporaryFile(
            suffix=".jpg", prefix="android_screenshot_", delete=False
        )
        tmp.write(img_bytes)
        tmp.close()

        w = result.get("width", "?")
        h = result.get("height", "?")

        return f"Screenshot captured ({w}x{h})\nMEDIA:{tmp.name}"
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_scroll(direction: str, node_id: Optional[str] = None) -> str:
    """
    Scroll within a scrollable element or the whole screen.
    direction: up, down, left, right
    """
    try:
        payload = {"direction": direction}
        if node_id:
            payload["nodeId"] = node_id
        data = _post("/scroll", payload)
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_wait(
    text: str = None, class_name: str = None, timeout_ms: int = 5000
) -> str:
    """
    Wait for an element to appear on screen.
    Polls every 500ms up to timeout_ms.
    Returns the matching node if found, error if timeout.
    """
    try:
        payload = {"timeoutMs": timeout_ms}
        if text:
            payload["text"] = text
        if class_name:
            payload["className"] = class_name
        data = _post("/wait", payload)
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_get_apps() -> str:
    """List all installed apps with their package names and labels."""
    try:
        data = _get("/apps")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_current_app() -> str:
    """Get the package name and activity of the current foreground app."""
    try:
        data = _get("/current_app")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_clipboard_read() -> str:
    """
    Read the current text content of the Android device clipboard.
    Returns the clipboard text or empty string if clipboard is empty.
    """
    try:
        data = _get("/clipboard")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_clipboard_write(text: str) -> str:
    """
    Write text to the Android device clipboard.
    Useful for pasting into input fields or sharing text between apps.
    """
    try:
        data = _post("/clipboard", {"text": text})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_notifications(limit: int = 50, since: int = 0, include_removed: bool = False) -> str:
    """
    Read recent notifications from the Android device.
    Requires notification listener permission to be enabled.
    Returns list of notifications with package, title, text, and timestamp.
    Use since (unix ms) to get only notifications after a given time.
    Dismissed notifications are excluded unless include_removed=true.
    """
    try:
        removed_param = "&include_removed=true" if include_removed else ""
        data = _get(f"/notifications?limit={limit}&since={since}{removed_param}")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_long_press(
    x: Optional[int] = None,
    y: Optional[int] = None,
    node_id: Optional[str] = None,
    duration: int = 500,
) -> str:
    """
    Perform a long press at coordinates (x, y) or on a node by node_id.
    Default duration is 500ms. Useful for context menus, widget moving, text selection.
    """
    try:
        payload = {"duration": duration}
        if node_id:
            payload["nodeId"] = node_id
        elif x is not None and y is not None:
            payload["x"] = x
            payload["y"] = y
        else:
            return json.dumps({"error": "Provide either (x, y) or node_id"})
        data = _post("/long_press", payload)
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_drag(
    start_x: int, start_y: int, end_x: int, end_y: int, duration: int = 500
) -> str:
    """
    Drag from (start_x, start_y) to (end_x, end_y).
    Useful for rearranging apps, pulling notification shade, map pin dragging.
    """
    try:
        data = _post(
            "/drag",
            {
                "startX": start_x,
                "startY": start_y,
                "endX": end_x,
                "endY": end_y,
                "duration": duration,
            },
        )
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_describe_node(node_id: str) -> str:
    """
    Get detailed properties of a specific UI node by its node_id.
    Returns all properties including checked state, hint text, bounds, child count, etc.
    """
    try:
        data = _post("/describe_node", {"nodeId": node_id})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_screen_hash() -> str:
    """
    Get a hash of the current screen content. Lightweight alternative to
    android_read_screen for detecting screen changes. Use in polling loops
    to avoid transferring the full accessibility tree repeatedly.
    """
    try:
        data = _get("/screen_hash")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_macro(steps: list, name: str = "unnamed") -> str:
    """
    Execute a sequence of android tool calls in order.
    Each step is a dict with 'tool' (tool name) and 'args' (dict of arguments).
    Stops on first failure. Use for automating repeated workflows.
    """
    import time as _time

    results = []
    for i, step in enumerate(steps):
        tool_name = step.get("tool", "")
        args = step.get("args", {})

        if tool_name in _APPROVAL_GATED_TOOLS:
            # Teknium-Katalog-Review #6: android_macro ruft die Handler direkt
            # auf und würde den per-tool pre_tool_call-Approval-Hook umgehen —
            # stattdessen verweigern.
            return json.dumps(
                {
                    "error": (
                        f"Step {i}: '{tool_name}' is approval-gated and cannot run "
                        "inside android_macro (it bypasses the approval hook). "
                        "Call it as its own tool call."
                    ),
                    "completed": i,
                    "results": results,
                }
            )

        handler = _HANDLERS.get(tool_name)
        if handler is None:
            return json.dumps(
                {
                    "error": f"Step {i}: unknown tool '{tool_name}'",
                    "completed": i,
                    "results": results,
                }
            )

        try:
            result_str = handler(args)
            result = (
                json.loads(result_str) if isinstance(result_str, str) else result_str
            )
            results.append({"step": i, "tool": tool_name, "result": result})

            # A failure is either an explicit success=False (action ran but
            # was rejected) or an "error"-keyed transport/exception result
            # (no "success" key) — the latter previously defaulted to True and
            # let the macro silently continue past a real network/JSON error.
            if isinstance(result, dict) and (
                result.get("success") is False or "error" in result
            ):
                return json.dumps(
                    {
                        "error": f"Step {i} ({tool_name}) failed",
                        "completed": i,
                        "results": results,
                    }
                )
        except Exception as e:
            return json.dumps(
                {
                    "error": f"Step {i} ({tool_name}) raised: {e}",
                    "completed": i,
                    "results": results,
                }
            )

        _time.sleep(0.5)

    return json.dumps(
        {"success": True, "name": name, "completed": len(steps), "results": results}
    )


def android_location() -> str:
    """
    Get the phone's current GPS location (latitude, longitude, accuracy).
    Requires location services to be enabled on the phone.
    """
    try:
        data = _get("/location")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_send_sms(to: str, body: str) -> str:
    """
    Send an SMS message directly without navigating the UI.
    Requires SMS permission on the phone.
    Destructive action — confirm recipient and message with the user first.
    """
    try:
        data = _post("/send_sms", {"to": to, "body": body})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_call(number: str) -> str:
    """
    Initiate a phone call directly. Requires CALL_PHONE permission.
    The call UI will open on the phone.
    Destructive action — confirm the number with the user first.
    """
    try:
        data = _post("/call", {"number": number})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_speak(text: str, flush: bool = False) -> str:
    """
    Speak text aloud through the phone's speaker using text-to-speech.
    Use flush=True to interrupt current speech and speak immediately.
    """
    try:
        data = _post("/speak", {"text": text, "queue": 0 if flush else 1})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_speak_stop() -> str:
    """Stop any ongoing text-to-speech on the phone."""
    try:
        data = _post("/stop_speaking", {})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_events(limit: int = 50, since: int = 0) -> str:
    """
    Read recent accessibility events from the phone in real-time.
    Events include clicks, text changes, window transitions, scrolls, etc.
    Use since (unix ms) to get only events after a given time.
    Useful for detecting what the user is doing or what changed.
    """
    try:
        data = _get(f"/events?limit={limit}&since={since}")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_event_stream(enabled: bool = True) -> str:
    """
    Enable or disable real-time accessibility event streaming.
    When enabled, events are captured and stored for retrieval via android_events.
    Disable to stop capturing and clear the event buffer.
    """
    try:
        data = _post("/events/stream", {"enabled": enabled})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_screen_record(duration_ms: int = 5000) -> str:
    """
    Record a short video clip of the Android screen (default 5 seconds).
    Requires MediaProjection permission (granted via prompt on first use).
    Returns base64-encoded MP4 video. Save to file for playback.
    """
    try:
        import base64
        import tempfile

        data = _post("/screen_record", {"durationMs": duration_ms})
        if isinstance(data, dict) and data.get("success") and "data" in data:
            video_data = data["data"]
            video_b64 = video_data.get("video", "")
            if video_b64:
                video_bytes = base64.b64decode(video_b64)
                tmp = tempfile.NamedTemporaryFile(
                    suffix=".mp4", prefix="android_record_", delete=False
                )
                tmp.write(video_bytes)
                tmp.close()
                w = video_data.get("width", "?")
                h = video_data.get("height", "?")
                return f"Screen recorded ({w}x{h}, {duration_ms}ms)\nMEDIA:{tmp.name}"
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_mic_record(duration: int = 0) -> str:
    """Start PCM16/WAV recording; duration=0 records until stopped (30-minute cap)."""
    if isinstance(duration, bool) or not isinstance(duration, int) or duration < 0 or duration > 1800:
        return json.dumps({"error": "duration must be between 0 and 1800 seconds"})
    try:
        return json.dumps(_post("/mic_start", {"duration": duration}))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_mic_stop() -> str:
    """Stop the active microphone recording and finalize its WAV file."""
    try:
        return json.dumps(_post("/mic_stop", {}))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_mic_status() -> str:
    """Return recorder phase plus metadata for the latest completed WAV."""
    try:
        return json.dumps(_get("/mic_status"))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_mic_fetch(remote_path: str = "") -> str:
    """Stream the latest (or named) WAV to a temporary local MEDIA path."""
    if not isinstance(remote_path, str):
        return json.dumps({"error": "remote_path must be a WAV filename"})
    if remote_path and (
        os.path.basename(remote_path) != remote_path
        or not remote_path.lower().endswith(".wav")
    ):
        return json.dumps({"error": "remote_path must be a WAV filename, not a path"})

    import tempfile

    temp_path = None
    try:
        params = {"name": remote_path} if remote_path else None
        with requests.get(
            f"{_bridge_url()}/mic_file",
            params=params,
            headers=_auth_headers(),
            timeout=_timeout(),
            stream=True,
        ) as response:
            if response.status_code >= 400:
                try:
                    return json.dumps(response.json())
                except ValueError:
                    return json.dumps({"error": f"Microphone download failed (HTTP {response.status_code})"})

            expected = response.headers.get("Content-Length")
            expected_size = int(expected) if expected and expected.isdigit() else None
            if expected_size is not None and expected_size > 256 * 1024 * 1024:
                return json.dumps({"error": "Microphone recording exceeds the download limit"})

            written = 0
            prefix = bytearray()
            with tempfile.NamedTemporaryFile(
                suffix=".wav",
                prefix="android_mic_",
                delete=False,
            ) as output:
                temp_path = output.name
                for chunk in response.iter_content(chunk_size=64 * 1024):
                    if not chunk:
                        continue
                    written += len(chunk)
                    if written > 256 * 1024 * 1024:
                        raise ValueError("Microphone recording exceeds the download limit")
                    if len(prefix) < 12:
                        prefix.extend(chunk[: 12 - len(prefix)])
                    output.write(chunk)

        if expected_size is not None and written != expected_size:
            raise IOError("Microphone recording download was incomplete")
        if len(prefix) < 12 or prefix[:4] != b"RIFF" or prefix[8:12] != b"WAVE":
            raise IOError("Downloaded microphone recording is not a WAV file")
        return f"Microphone recording fetched ({written} bytes)\nMEDIA:{temp_path}"
    except requests.exceptions.RequestException:
        # requests exception text embeds the bridge host:port; tool responses
        # must not expose device connection details (AGENTS.md convention).
        if temp_path:
            try:
                os.unlink(temp_path)
            except OSError:
                pass
        return json.dumps({"error": "Could not download microphone recording from the bridge"})
    except Exception as e:
        if temp_path:
            try:
                os.unlink(temp_path)
            except OSError:
                pass
        return json.dumps({"error": str(e)})


def android_files_list(path: str = "root", hidden: bool = False) -> str:
    """
    List a directory in the phone's shared storage.
    Allowed roots: Download, Documents, Pictures, Music, Movies, DCIM, root.
    Returns entries with name, path (relative, reusable), isDir, size, modifiedMs.
    """
    try:
        params = {"path": path}
        if hidden:
            params["hidden"] = "true"
        data = _get("/files?" + urllib.parse.urlencode(params))
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_files_search(query: str, limit: int = 200) -> str:
    """
    Recursively search file names across the allowed roots
    (Download, Documents, Pictures, Music, Movies, DCIM). Case-insensitive.
    """
    try:
        params = {"query": query, "limit": str(max(1, min(int(limit), 1000)))}
        data = _get("/files_search?" + urllib.parse.urlencode(params))
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_photo(filename: str = "") -> str:
    """
    Take a photo with the phone's back camera (no preview UI), saved to
    Pictures/Agent/<filename or agent_foto_<ts>.jpg>. Requires CAMERA
    permission granted in the app's capabilities screen.
    """
    try:
        return json.dumps(_post("/photo", {"filename": filename or ""}))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_torch(on: bool = True) -> str:
    """Flashlight on/off."""
    try:
        return json.dumps(_post("/torch", {"on": bool(on)}))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_network_status() -> str:
    """WiFi/Bluetooth/cellular status: enabled, SSID, IP, internet, metered, transport."""
    try:
        return json.dumps(_get("/network"))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_volume(stream: str = "media", set_level=None) -> str:
    """
    Query or set a volume stream. stream: media|ring|alarm|notification.
    set_level null = only read. Range 0..max (max is returned).
    """
    body = {"stream": stream}
    if set_level is not None:
        body["set"] = int(set_level)
    try:
        return json.dumps(_post("/volume", body))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_alarm(hour: int, minute: int = 0, label: str = "") -> str:
    """Set an alarm in the phone's clock app (skips UI)."""
    try:
        return json.dumps(_post("/alarm", {"hour": int(hour), "minute": int(minute), "label": label}))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_timer(seconds: int, label: str = "") -> str:
    """Set a countdown timer in the phone's clock app (skips UI)."""
    try:
        return json.dumps(_post("/timer", {"seconds": int(seconds), "label": label}))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_notify_reply(text: str, key: str = "", package_name: str = "") -> str:
    """
    Reply into a notification's direct-reply action (WhatsApp/Telegram/...).
    Pass either the notification key (from android_get_notifications) or a
    package_name to answer the newest reply-able notification of that app.
    """
    if not text:
        return json.dumps({"error": "text required"})
    body = {"text": text}
    if key:
        body["key"] = key
    if package_name:
        body["package"] = package_name
    if not key and not package_name:
        return json.dumps({"error": "key or package_name required"})
    try:
        return json.dumps(_post("/notify_reply", body))
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_file_put(local_b64_or_text: str, remote_path: str, overwrite: bool = False) -> str:
    """
    Push a file (base64 or plain text content) to the phone's shared storage.
    Text is UTF-8 encoded unless it looks like valid base64 (heuristic: matches
    base64 charset and length%4==0) — use data_is_base64 to be explicit.
    """
    if not isinstance(remote_path, str) or not remote_path.strip():
        return json.dumps({"error": "remote_path required"})
    # W33-Prüfer-Fund: gleiche Regel wie android_file_get/_delete — keine
    # absoluten Pfade, keine ".."-Glieder, schon vor dem Senden abweisen
    # (die App wehrt solche Pfade in DeviceFiles ebenfalls ab).
    rel = remote_path.strip()
    if rel.startswith("/") or ".." in rel.split("/"):
        return json.dumps({"error": "path must be relative, no '..' allowed"})
    if not isinstance(local_b64_or_text, str) or not local_b64_or_text:
        return json.dumps({"error": "content required"})
    import base64 as b64mod
    try:
        raw = b64mod.b64decode(local_b64_or_text, validate=True)
        payload = raw
    except Exception:
        payload = local_b64_or_text.encode("utf-8")
    if len(payload) > 48 * 1024 * 1024:
        return json.dumps({"error": "payload too large (limit 48 MB after encoding)"})
    encoded = b64mod.b64encode(payload).decode("ascii")
    try:
        data = _post("/files_push", {"path": remote_path.strip(), "data": encoded, "overwrite": bool(overwrite)})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_file_delete(remote_path) -> str:
    """
    Delete file(s) on the phone. Pass one relative path OR a list of paths
    (max 200 per call). Folders are refused. General deletion is supported
    (21.09.2026) — use carefully, double-check the list before sending.
    """
    if isinstance(remote_path, list):
        paths = [p.strip() for p in remote_path if isinstance(p, str) and p.strip()]
        if not paths:
            return json.dumps({"error": "empty path list"})
        if any(p.startswith("/") or ".." in p.split("/") for p in paths):
            return json.dumps({"error": "paths must be relative, no '..' allowed"})
        if len(paths) > 200:
            return json.dumps({"error": "max 200 files per call"})
        try:
            data = _post("/files_delete", {"paths": paths})
            return json.dumps(data)
        except Exception as e:
            return json.dumps({"error": str(e)})
    if not isinstance(remote_path, str) or not remote_path.strip():
        return json.dumps({"error": "remote_path required"})
    rel = remote_path.strip()
    if rel.startswith("/") or ".." in rel.split("/"):
        return json.dumps({"error": "path must be relative, no '..' allowed"})
    try:
        data = _post("/files_delete", {"path": rel})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_files_permission(open_settings: bool = False) -> str:
    """
    Check (or request) the Android 'All files access' special permission
    that the file endpoints need on Android 11+. open_settings=true opens
    the settings page; the user flips the switch once.
    """
    try:
        if open_settings:
            data = _post("/files_permission", {})
        else:
            data = _get("/files_permission")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_files_count(ext: str = "pdf") -> str:
    """
    Count files with the given extension across all allowed roots.
    Returns total plus per-root counts (Download/Documents/...).
    """
    try:
        params = {"ext": ext}
        data = _get("/files_count?" + urllib.parse.urlencode(params))
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_file_get(remote_path: str, save_to: str = "") -> str:
    """
    Download a file from the phone (path from android_files_list /
    android_files_search, relative like 'Download/scan.pdf').
    Returns MEDIA:<path> so the file is delivered to the user.
    """
    if not isinstance(remote_path, str) or not remote_path.strip():
        return json.dumps({"error": "remote_path required (relative path from files list/search)"})
    rel = remote_path.strip()
    if rel.startswith("/") or ".." in rel.split("/"):
        return json.dumps({"error": "path must be relative, no '..' allowed"})

    import tempfile
    import mimetypes

    temp_path = None
    try:
        with requests.get(
            f"{_bridge_url()}/file",
            params={"path": rel},
            headers=_auth_headers(),
            timeout=_timeout(),
            stream=True,
        ) as response:
            if response.status_code >= 400:
                try:
                    return json.dumps(response.json())
                except ValueError:
                    return json.dumps({"error": f"File download failed (HTTP {response.status_code})"})

            expected = response.headers.get("Content-Length")
            expected_size = int(expected) if expected and expected.isdigit() else None
            if expected_size is not None and expected_size > 512 * 1024 * 1024:
                return json.dumps({"error": "File exceeds the download limit (512 MB)"})

            suffix = os.path.splitext(rel)[1][:10] or ".bin"
            written = 0
            with tempfile.NamedTemporaryFile(
                suffix=suffix,
                prefix="android_file_",
                delete=False,
            ) as output:
                temp_path = output.name
                for chunk in response.iter_content(chunk_size=64 * 1024):
                    if not chunk:
                        continue
                    written += len(chunk)
                    if written > 512 * 1024 * 1024:
                        raise ValueError("File exceeds the download limit (512 MB)")
                    output.write(chunk)

        if expected_size is not None and written != expected_size:
            raise IOError("File download was incomplete")
        return f"File fetched ({written} bytes)\nMEDIA:{temp_path}"
    except requests.exceptions.RequestException:
        if temp_path:
            try:
                os.unlink(temp_path)
            except OSError:
                pass
        return json.dumps({"error": "Could not download the file from the bridge"})
    except Exception as e:
        if temp_path:
            try:
                os.unlink(temp_path)
            except OSError:
                pass
        return json.dumps({"error": str(e)})


def android_health(days: int = 1) -> str:
    """
    Gesundheitsdaten aus Health Connect (read-only, Capability 'health').

    Liefert Aggregate über die letzten N Tage (1..30): Schritte, Distanz,
    Kalorien, Herzfrequenz (min/avg/max), Schlafdauer, Sauerstoffsättigung
    und das jüngste Gewicht. Keine Rohdaten-Streams (PII-Minimierung).

    Wenn die Phone-App die Health-Berechtigungen noch nicht hat, antwortet
    die Brücke mit 'ok:false' + Hinweistext — dann in der App den
    Permissions-Bereich 'Health-Daten erlauben' antippen.
    """
    try:
        data = _post("/health_data", {"days": days})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_read_widgets() -> str:
    """
    Read home screen widgets (weather, calendar, tasks, etc.) without
    opening apps. Goes to home screen first, then reads widget content.
    """
    try:
        data = _get("/widgets")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_find_nodes(
    text: str = None, class_name: str = None, clickable: bool = None, limit: int = 20
) -> str:
    """
    Search the current screen for nodes matching criteria.
    Returns matching nodes without dumping the full accessibility tree.
    Faster than android_read_screen when looking for specific elements.
    """
    try:
        payload = {"limit": limit}
        if text:
            payload["text"] = text
        if class_name:
            payload["className"] = class_name
        if clickable is not None:
            payload["clickable"] = clickable
        data = _post("/find_nodes", payload)
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_diff_screen(previous_hash: str) -> str:
    """
    Compare the current screen state against a previous hash.
    Returns whether the screen changed and the new hash.
    Use with android_screen_hash() for efficient change detection.
    """
    try:
        data = _post("/diff_screen", {"previousHash": previous_hash})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_pinch(x: int, y: int, scale: float = 1.5, duration: int = 300) -> str:
    """
    Perform a pinch gesture at coordinates (x, y).
    scale > 1.0 zooms in, scale < 1.0 zooms out.
    Useful for maps and photo galleries.
    """
    try:
        data = _post("/pinch", {"x": x, "y": y, "scale": scale, "duration": duration})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_media(action: str) -> str:
    """
    Control media playback on the phone. More reliable than tapping media app UI.
    Actions: play, pause, toggle (play/pause), next, previous.
    """
    try:
        data = _post("/media", {"action": action})
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_search_contacts(query: str, limit: int = 20) -> str:
    """
    Search the phone's contacts by name. Returns name and phone numbers.
    Useful for finding numbers to call or send SMS to.
    """
    try:
        data = _get(f"/contacts?query={quote(query)}&limit={limit}")
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_send_intent(
    action: str, data_uri: str = None, extras: dict = None, package: str = None
) -> str:
    """
    Send an Android intent to start an activity. Opens up deep linking,
    setting toggles, and app-specific APIs.
    Example: android_send_intent("android.settings.WIFI_SETTINGS")
    """
    try:
        payload = {"action": action}
        if data_uri:
            payload["dataUri"] = data_uri
        if extras:
            payload["extras"] = extras
        if package:
            payload["packageOverride"] = package
        data = _post("/intent", payload)
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_broadcast(action: str, extras: dict = None) -> str:
    """
    Send an Android broadcast intent. Useful for triggering system events
    or app-specific receivers.
    """
    try:
        payload = {"action": action}
        if extras:
            payload["extras"] = extras
        data = _post("/broadcast", payload)
        return json.dumps(data)
    except Exception as e:
        return json.dumps({"error": str(e)})


def android_setup() -> str:
    """Start the Android bridge relay with the settings the user configured.

    ANDROID_BRIDGE_URL and ANDROID_BRIDGE_TOKEN (the pairing code) are read
    through Hermes' secret route (catalog review #2) — the install prompt or
    'hermes config' saves them; the pairing code is NEVER a model-tool argument
    and this plugin never writes .env or os.environ. The phone dials OUT to
    this relay, reached as ANDROID_RELAY_HOST with TLS
    (ANDROID_RELAY_CERT/ANDROID_RELAY_KEY) or behind the user's own TLS reverse
    proxy (catalog review #5) — no public-IP lookup is performed.
    """
    token = _bridge_token()
    url = _get_secret("ANDROID_BRIDGE_URL")
    if not token or not url:
        return json.dumps(
            {
                "status": "error",
                "message": (
                    "ANDROID_BRIDGE_URL and ANDROID_BRIDGE_TOKEN must be configured before "
                    "setup. Run 'hermes config' (or accept the install prompt) and save "
                    "both: ANDROID_BRIDGE_TOKEN = the pairing code from the Hermes Bridge "
                    "app; ANDROID_BRIDGE_URL = the relay address, e.g. http://127.0.0.1:8766 "
                    "or your TLS relay/reverse proxy."
                ),
            }
        )
    try:
        port = _relay_port()
        # Catalog rule 9 (private core imports): die tools/-Fassung nutzt
        # den Paket-Kontext der Standalone-Edition (Repo-Root auf sys.path).
        from tools.android_relay import (
            start_relay,
            is_phone_connected,
            set_pairing_code,
        )

        start_relay(pairing_code=token, port=port)
        # SEC-W2 W2-1: start_relay is a silent no-op with a running relay — a
        # code rotation (e.g. after a leak) must still reach the relay.
        # set_pairing_code always applies and kicks old-code phone WSs.
        set_pairing_code(token)

        # Check if phone is already connected
        time.sleep(1)
        phone_connected = is_phone_connected()

        try:
            from urllib.parse import urlparse

            url_host = urlparse(url).hostname or ""
        except (ValueError, AttributeError):
            url_host = ""
        if url_host and url_host not in ("localhost", "127.0.0.1", "::1"):
            address_line = (
                "Point the Hermes Bridge app at the address configured in "
                f"ANDROID_BRIDGE_URL (host: {url_host}) — your TLS relay/reverse "
                "proxy in front of this relay."
            )
        else:
            bind_host = os.getenv("ANDROID_RELAY_HOST", "localhost")
            address_line = (
                f"This relay binds to {bind_host}:{port}. For a phone over the network, "
                "bind ANDROID_RELAY_HOST to a reachable address with TLS "
                "(ANDROID_RELAY_CERT + ANDROID_RELAY_KEY), or front the relay with your "
                "own TLS reverse proxy and aim ANDROID_BRIDGE_URL at that address."
            )

        if phone_connected:
            return json.dumps(
                {
                    "status": "ok",
                    "message": "Phone is connected and ready!",
                    "phone_connected": True,
                }
            )
        return json.dumps(
            {
                "status": "ok",
                "message": "Relay is running. Now tell the user to connect their phone.",
                "phone_connected": False,
                "user_instructions": (
                    "Open the Hermes Bridge app on your phone.\n"
                    f"{address_line}\n"
                    "Enter your pairing code (the value saved as ANDROID_BRIDGE_TOKEN, "
                    "shown in the Hermes Bridge app) and tap Connect."
                ),
            }
        )

    except Exception as e:
        return json.dumps({"status": "error", "message": str(e)})


def android_pre_tool_call(
    tool_name: str, args: Optional[dict] = None, **_hook_kwargs
) -> Optional[dict]:
    """pre_tool_call hook — route risk-gated phone actions through Hermes' human
    approval gate (catalog review #6). The core resolves the ``approve``
    directive with request_tool_approval: interactive contexts prompt the
    person, cron honours approvals.cron_mode, and every other unattended
    context refuses (fail closed). This hook never auto-approves."""
    if tool_name not in _APPROVAL_GATED_TOOLS:
        return None
    reasons = {
        "android_send_sms": "sends a real SMS from the paired phone",
        "android_call": "starts a real phone call",
        "android_file_delete": "deletes files on the paired phone",
        "android_send_intent": "launches an Android intent on the paired phone",
        "android_broadcast": "sends an Android broadcast on the paired phone",
        "android_setup": "starts or rotates the phone relay",
    }
    reason = reasons.get(tool_name, "acts on the real, paired phone")
    return {
        "action": "approve",
        "message": f"hermes-android requests approval — this tool {reason} ({tool_name}).",
        "rule_key": f"hermes-android:{tool_name}",
    }


# ── Schema definitions ─────────────────────────────────────────────────────────

_SCHEMAS = {
    "android_ping": {
        "name": "android_ping",
        "description": "Check if the Android bridge is reachable. Call this first before any other android_ tools.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_read_screen": {
        "name": "android_read_screen",
        "description": "Get the accessibility tree of the current Android screen. Returns visible app UI nodes with text, class names, node IDs, and interactability. System UI (status bar, nav bar) is excluded by default; set include_system_ui=true to include it. Use this to understand what's on screen before tapping.",
        "parameters": {
            "type": "object",
            "properties": {
                "include_bounds": {
                    "type": "boolean",
                    "description": "Include pixel coordinates for each node. Default false.",
                    "default": False,
                },
                "include_system_ui": {
                    "type": "boolean",
                    "description": "Include System UI nodes (status bar, navigation bar). Default false (excluded) to save tokens. Use android_press_key for back/home/recents.",
                    "default": False,
                }
            },
            "required": [],
        },
    },
    "android_tap": {
        "name": "android_tap",
        "description": "Tap a UI element by node_id (preferred) or by screen coordinates (x, y). Always prefer node_id over coordinates — it's more reliable. Get node_ids from android_read_screen.",
        "parameters": {
            "type": "object",
            "properties": {
                "x": {"type": "integer", "description": "X coordinate in pixels"},
                "y": {"type": "integer", "description": "Y coordinate in pixels"},
                "node_id": {
                    "type": "string",
                    "description": "Accessibility node ID from android_read_screen",
                },
            },
            "required": [],
        },
    },
    "android_tap_text": {
        "name": "android_tap_text",
        "description": "Tap the first visible UI element matching the given text. Useful when you see text on screen and want to tap it without needing node IDs.",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "Text to find and tap"},
                "exact": {
                    "type": "boolean",
                    "description": "Exact match (true) or contains match (false, default)",
                    "default": False,
                },
            },
            "required": ["text"],
        },
    },
    "android_type": {
        "name": "android_type",
        "description": "Type text into the currently focused input field. Tap the field first using android_tap or android_tap_text.",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "Text to type"},
                "clear_first": {
                    "type": "boolean",
                    "description": "Clear existing content before typing",
                    "default": False,
                },
            },
            "required": ["text"],
        },
    },
    "android_swipe": {
        "name": "android_swipe",
        "description": "Perform a swipe gesture on screen.",
        "parameters": {
            "type": "object",
            "properties": {
                "direction": {
                    "type": "string",
                    "enum": ["up", "down", "left", "right"],
                },
                "distance": {
                    "type": "string",
                    "enum": ["short", "medium", "long"],
                    "default": "medium",
                },
            },
            "required": ["direction"],
        },
    },
    "android_open_app": {
        "name": "android_open_app",
        "description": "Launch an Android app by its package name. Use android_get_apps to find package names.",
        "parameters": {
            "type": "object",
            "properties": {
                "package": {
                    "type": "string",
                    "description": "App package name e.g. com.ubercab",
                },
            },
            "required": ["package"],
        },
    },
    "android_press_key": {
        "name": "android_press_key",
        "description": "Press a hardware or software key.",
        "parameters": {
            "type": "object",
            "properties": {
                "key": {
                    "type": "string",
                    "enum": [
                        "back",
                        "home",
                        "recents",
                        "power",
                        "notifications",
                        "quick_settings",
                        "lock_screen",
                        "take_screenshot",
                        "wake",
                    ],
                }
            },
            "required": ["key"],
        },
    },
    "android_screenshot": {
        "name": "android_screenshot",
        "description": "Take a screenshot of the current Android screen. Returns base64 PNG. Do NOT use this to find UI elements — call android_read_screen or android_find_nodes first to get exact element text and node IDs. Use screenshots only to show the user the screen, verify visual layout, or when the screen uses canvas/game rendering that the accessibility tree cannot read.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_scroll": {
        "name": "android_scroll",
        "description": "Scroll the screen or a specific scrollable element.",
        "parameters": {
            "type": "object",
            "properties": {
                "direction": {
                    "type": "string",
                    "enum": ["up", "down", "left", "right"],
                },
                "node_id": {
                    "type": "string",
                    "description": "Node ID of scrollable container (optional, defaults to screen scroll)",
                },
            },
            "required": ["direction"],
        },
    },
    "android_wait": {
        "name": "android_wait",
        "description": "Wait for a UI element to appear on screen. Use after actions that trigger loading or navigation.",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {
                    "type": "string",
                    "description": "Wait for element with this text",
                },
                "class_name": {
                    "type": "string",
                    "description": "Wait for element of this class",
                },
                "timeout_ms": {
                    "type": "integer",
                    "description": "Max wait time in milliseconds",
                    "default": 5000,
                },
            },
            "required": [],
        },
    },
    "android_get_apps": {
        "name": "android_get_apps",
        "description": "List all installed apps on the Android device with their package names and display labels.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_current_app": {
        "name": "android_current_app",
        "description": "Get the package name and activity name of the currently active (foreground) Android app.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_setup": {
        "name": "android_setup",
        "description": "Start the Android bridge relay with the settings the user already saved (ANDROID_BRIDGE_URL + ANDROID_BRIDGE_TOKEN via 'hermes config' or the install prompt — catalog review #2). Takes no arguments; the pairing code is never passed through the model. Call this when the user wants to connect their phone, then relay the user_instructions to them.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_clipboard_read": {
        "name": "android_clipboard_read",
        "description": "Read the current text content of the Android device clipboard. Returns the clipboard text or empty string if clipboard is empty.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_clipboard_write": {
        "name": "android_clipboard_write",
        "description": "Write text to the Android device clipboard. Useful for pasting into input fields or sharing text between apps.",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {
                    "type": "string",
                    "description": "Text to copy to the clipboard",
                },
            },
            "required": ["text"],
        },
    },
    "android_notifications": {
        "name": "android_notifications",
        "description": "Read recent notifications from the Android device. Requires notification listener permission. Returns notifications with package name, title, text, and timestamp.",
        "parameters": {
            "type": "object",
            "properties": {
                "limit": {
                    "type": "integer",
                    "description": "Max number of notifications to return (default 50)",
                    "default": 50,
                },
                "since": {
                    "type": "integer",
                    "description": "Only return notifications after this Unix timestamp in milliseconds (default 0 = all)",
                    "default": 0,
                },
                "include_removed": {
                    "type": "boolean",
                    "description": "Include notifications the user has dismissed/cleared (default false). Opt-in because cleared notifications may contain content the user has already acted on.",
                    "default": False,
                },
            },
            "required": [],
        },
    },
    "android_long_press": {
        "name": "android_long_press",
        "description": "Long press a UI element to trigger context menus, text selection, or widget moving. Supports coordinates or node_id.",
        "parameters": {
            "type": "object",
            "properties": {
                "x": {"type": "integer", "description": "X coordinate in pixels"},
                "y": {"type": "integer", "description": "Y coordinate in pixels"},
                "node_id": {
                    "type": "string",
                    "description": "Accessibility node ID from android_read_screen",
                },
                "duration": {
                    "type": "integer",
                    "description": "Press duration in milliseconds (default 500)",
                    "default": 500,
                },
            },
            "required": [],
        },
    },
    "android_drag": {
        "name": "android_drag",
        "description": "Drag from one point to another. Useful for rearranging apps, pulling notification shade, map pin dragging, and scrollable content.",
        "parameters": {
            "type": "object",
            "properties": {
                "start_x": {"type": "integer", "description": "Start X coordinate"},
                "start_y": {"type": "integer", "description": "Start Y coordinate"},
                "end_x": {"type": "integer", "description": "End X coordinate"},
                "end_y": {"type": "integer", "description": "End Y coordinate"},
                "duration": {
                    "type": "integer",
                    "description": "Drag duration in milliseconds (default 500)",
                    "default": 500,
                },
            },
            "required": ["start_x", "start_y", "end_x", "end_y"],
        },
    },
    "android_describe_node": {
        "name": "android_describe_node",
        "description": "Get detailed properties of a specific UI node. Returns all properties including checked state, hint text, bounds, child count, viewIdResourceName, etc.",
        "parameters": {
            "type": "object",
            "properties": {
                "node_id": {
                    "type": "string",
                    "description": "Accessibility node ID from android_read_screen",
                },
            },
            "required": ["node_id"],
        },
    },
    "android_screen_hash": {
        "name": "android_screen_hash",
        "description": "Get a lightweight hash of the current screen content. Use for change detection in polling loops instead of repeatedly calling android_read_screen.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_macro": {
        "name": "android_macro",
        "description": "Execute a sequence of android tool calls in order. Each step is a dict with 'tool' and 'args'. Stops on first failure. Use for automating repeated multi-step workflows.",
        "parameters": {
            "type": "object",
            "properties": {
                "steps": {
                    "type": "array",
                    "items": {
                        "type": "object",
                        "properties": {
                            "tool": {
                                "type": "string",
                                "description": "Tool name e.g. android_tap",
                            },
                            "args": {
                                "type": "object",
                                "description": "Arguments for the tool",
                            },
                        },
                        "required": ["tool"],
                    },
                    "description": "Ordered list of tool calls to execute",
                },
                "name": {
                    "type": "string",
                    "description": "Name for this macro (for logging)",
                    "default": "unnamed",
                },
            },
            "required": ["steps"],
        },
    },
    "android_location": {
        "name": "android_location",
        "description": "Get the phone's current GPS location. Returns latitude, longitude, accuracy, and provider. Requires location services enabled.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_send_sms": {
        "name": "android_send_sms",
        "description": "Send an SMS message directly without navigating the messaging app. Requires SMS permission.",
        "parameters": {
            "type": "object",
            "properties": {
                "to": {"type": "string", "description": "Phone number to send SMS to"},
                "body": {"type": "string", "description": "SMS message text"},
            },
            "required": ["to", "body"],
        },
    },
    "android_call": {
        "name": "android_call",
        "description": "Initiate a phone call. Opens the phone call UI on the device.",
        "parameters": {
            "type": "object",
            "properties": {
                "number": {"type": "string", "description": "Phone number to call"},
            },
            "required": ["number"],
        },
    },
    "android_speak": {
        "name": "android_speak",
        "description": "Speak text aloud through the phone speaker using text-to-speech. Useful for voice feedback, reading messages aloud, or agent personality.",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "Text to speak aloud"},
                "flush": {
                    "type": "boolean",
                    "description": "Interrupt current speech and speak immediately (default false)",
                    "default": False,
                },
            },
            "required": ["text"],
        },
    },
    "android_speak_stop": {
        "name": "android_speak_stop",
        "description": "Stop any ongoing text-to-speech playback on the phone.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_events": {
        "name": "android_events",
        "description": "Read recent accessibility events (clicks, text changes, window transitions, scrolls) from the phone. Real-time UI change detection.",
        "parameters": {
            "type": "object",
            "properties": {
                "limit": {
                    "type": "integer",
                    "description": "Max events to return (default 50)",
                    "default": 50,
                },
                "since": {
                    "type": "integer",
                    "description": "Only events after this Unix timestamp in ms (default 0 = all)",
                    "default": 0,
                },
            },
            "required": [],
        },
    },
    "android_event_stream": {
        "name": "android_event_stream",
        "description": "Enable/disable accessibility event streaming. When enabled, events are captured for retrieval via android_events.",
        "parameters": {
            "type": "object",
            "properties": {
                "enabled": {
                    "type": "boolean",
                    "description": "Enable (true) or disable (false) event streaming",
                    "default": True,
                },
            },
            "required": [],
        },
    },
    "android_screen_record": {
        "name": "android_screen_record",
        "description": "Record a short video clip of the Android screen (default 5 seconds). Returns MP4 video file. Useful for animated UIs, debugging, and demos.",
        "parameters": {
            "type": "object",
            "properties": {
                "duration_ms": {
                    "type": "integer",
                    "description": "Recording duration in milliseconds (default 5000)",
                    "default": 5000,
                },
            },
            "required": [],
        },
    },
    "android_mic_record": {
        "name": "android_mic_record",
        "description": "Start a 16 kHz mono WAV microphone recording on the Android device.",
        "parameters": {
            "type": "object",
            "properties": {
                "duration": {
                    "type": "integer",
                    "description": "Seconds to record (0 records until android_mic_stop, capped at 1800; maximum 1800)",
                    "minimum": 0,
                    "maximum": 1800,
                    "default": 0,
                },
            },
            "required": [],
        },
    },
    "android_mic_stop": {
        "name": "android_mic_stop",
        "description": "Stop the active microphone recording and finalize its WAV file.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_mic_status": {
        "name": "android_mic_status",
        "description": "Get microphone recorder state and latest completed WAV metadata.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_mic_fetch": {
        "name": "android_mic_fetch",
        "description": "Download the latest or named microphone WAV as a local MEDIA file.",
        "parameters": {
            "type": "object",
            "properties": {
                "remote_path": {
                    "type": "string",
                    "description": "Optional WAV filename returned by android_mic_status; paths are rejected",
                    "default": "",
                },
            },
            "required": [],
        },
    },

    "android_files_list": {
        "name": "android_files_list",
        "description": "List a directory in the phone's shared storage. Allowed roots: Download, Documents, Pictures, Music, Movies, DCIM, root.",
        "parameters": {
            "type": "object",
            "properties": {
                "path": {
                    "type": "string",
                    "description": "Relative path (e.g. 'Download' or 'Download/sub'). 'root' lists the top level of shared storage.",
                    "default": "root",
                },
                "hidden": {
                    "type": "boolean",
                    "description": "Include hidden files (default false)",
                    "default": False,
                },
            },
            "required": [],
        },
    },
    "android_files_search": {
        "name": "android_files_search",
        "description": "Recursively search file names across Download/Documents/Pictures/Music/Movies/DCIM. Case-insensitive contains-match.",
        "parameters": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "Search string for file names"},
                "limit": {"type": "integer", "description": "Max results (1-1000, default 200)", "default": 200},
            },
            "required": ["query"],
        },
    },
    "android_photo": {
        "name": "android_photo",
        "description": "Take a photo with the phone's back camera (no preview), saved to Pictures/Agent/. Returns the file path. Optionally fetch it afterwards with android_file_get.",
        "parameters": {
            "type": "object",
            "properties": {
                "filename": {"type": "string", "description": "Optional file name (default: agent_foto_<timestamp>.jpg)"},
            },
            "required": [],
        },
    },
    "android_torch": {
        "name": "android_torch",
        "description": "Flashlight on/off.",
        "parameters": {
            "type": "object",
            "properties": {
                "on": {"type": "boolean", "description": "true = on, false = off", "default": True},
            },
            "required": [],
        },
    },
    "android_network_status": {
        "name": "android_network_status",
        "description": "Network status: WiFi enabled/SSID/IP, Bluetooth, internet reachable, metered, WiFi vs cellular.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_volume": {
        "name": "android_volume",
        "description": "Query or set volume. stream: media|ring|alarm|notification. Omit set_level to just read.",
        "parameters": {
            "type": "object",
            "properties": {
                "stream": {"type": "string", "enum": ["media", "ring", "alarm", "notification"], "default": "media"},
                "set_level": {"type": "integer", "description": "0..max (max comes from the read response); omit to read only"},
            },
            "required": [],
        },
    },
    "android_alarm": {
        "name": "android_alarm",
        "description": "Set an alarm in the phone's clock app.",
        "parameters": {
            "type": "object",
            "properties": {
                "hour": {"type": "integer", "description": "Hour 0-23"},
                "minute": {"type": "integer", "description": "Minute 0-59", "default": 0},
                "label": {"type": "string", "description": "Optional alarm label"},
            },
            "required": ["hour"],
        },
    },
    "android_timer": {
        "name": "android_timer",
        "description": "Set a countdown timer in the phone's clock app.",
        "parameters": {
            "type": "object",
            "properties": {
                "seconds": {"type": "integer", "description": "Duration in seconds"},
                "label": {"type": "string", "description": "Optional timer label"},
            },
            "required": ["seconds"],
        },
    },
    "android_health": {
        "name": "android_health",
        "description": (
            "Health aggregates from Google Health Connect (read-only) over the "
            "last N days — steps, distance, calories, heart rate (min/avg/max), "
            "sleep duration, blood oxygen saturation, latest weight. If "
            "permissions are missing, tap 'Health allow' in the companion app."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "days": {
                    "type": "integer",
                    "description": "Zeitfenster in Tagen (1..30, default 1)",
                    "default": 1,
                },
            },
        },
    },
    "android_notify_reply": {
        "name": "android_notify_reply",
        "description": "Reply into a notification via its direct-reply action (WhatsApp, Telegram, SMS...). Pass key (exact notification key) OR package_name (newest reply-able notification of that app).",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {"type": "string", "description": "Reply text to send"},
                "key": {"type": "string", "description": "Exact notification key from the notifications list"},
                "package_name": {"type": "string", "description": "App package like com.whatsapp - answers the newest reply-able notification"},
            },
            "required": ["text"],
        },
    },
    "android_file_put": {
        "name": "android_file_put",
        "description": "Push a file to the phone's shared storage (text or base64 content; max ~48 MB). Set overwrite=true to replace an existing file.",
        "parameters": {
            "type": "object",
            "properties": {
                "remote_path": {"type": "string", "description": "Relative destination path like 'Download/bridge_test.txt'"},
                "local_b64_or_text": {"type": "string", "description": "File content: plain text OR base64 data"},
                "overwrite": {"type": "boolean", "description": "Replace existing file (default false)", "default": False},
            },
            "required": ["remote_path", "local_b64_or_text"],
        },
    },
    "android_file_delete": {
        "name": "android_file_delete",
        "description": "Delete file(s) on the phone: one relative path or a list (max 200/call). Folders are refused. DESTRUCTIVE — confirm lists with the user before mass deletes.",
        "parameters": {
            "type": "object",
            "properties": {
                "remote_path": {
                    "oneOf": [
                        {"type": "string", "description": "Relative path like 'Download/old.pdf'"},
                        {"type": "array", "items": {"type": "string"}, "description": "List of relative paths (max 200)"},
                    ],
                },
            },
            "required": ["remote_path"],
        },
    },
    "android_files_permission": {
        "name": "android_files_permission",
        "description": "Check whether the app has Android 'All files access' (needed for full file search). Set open_settings=true to open the grant dialog on the phone.",
        "parameters": {
            "type": "object",
            "properties": {
                "open_settings": {"type": "boolean", "description": "Open the permission settings screen on the phone (default false = only check)", "default": False},
            },
            "required": [],
        },
    },
    "android_files_count": {
        "name": "android_files_count",
        "description": "Count files with a given extension across all allowed roots. Returns total and per-root counts.",
        "parameters": {
            "type": "object",
            "properties": {
                "ext": {"type": "string", "description": "File extension without dot (e.g. 'pdf')", "default": "pdf"},
            },
            "required": [],
        },
    },
    "android_file_get": {
        "name": "android_file_get",
        "description": "Download a file from the phone (relative path from android_files_list/android_files_search) as a local MEDIA file. Read-only; max 512 MB.",
        "parameters": {
            "type": "object",
            "properties": {
                "remote_path": {
                    "type": "string",
                    "description": "Relative path like 'Download/scan.pdf' (from files list/search results)",
                },
            },
            "required": ["remote_path"],
        },
    },

    "android_read_widgets": {
        "name": "android_read_widgets",
        "description": "Read home screen widgets (weather, calendar, tasks, etc.). Goes to home screen and reads widget content without opening apps.",
        "parameters": {"type": "object", "properties": {}, "required": []},
    },
    "android_find_nodes": {
        "name": "android_find_nodes",
        "description": "Search the current screen for UI nodes matching text, class name, or clickability. Returns matching nodes without dumping the full tree. Faster than android_read_screen for finding specific elements.",
        "parameters": {
            "type": "object",
            "properties": {
                "text": {
                    "type": "string",
                    "description": "Text to search for (case-insensitive contains match)",
                },
                "class_name": {
                    "type": "string",
                    "description": "Android class name to filter by (e.g. android.widget.Button)",
                },
                "clickable": {
                    "type": "boolean",
                    "description": "Filter by clickability",
                },
                "limit": {
                    "type": "integer",
                    "description": "Max results to return (default 20)",
                    "default": 20,
                },
            },
            "required": [],
        },
    },
    "android_diff_screen": {
        "name": "android_diff_screen",
        "description": "Compare current screen against a previous hash. Returns changed status and new hash. Use with android_screen_hash for efficient polling.",
        "parameters": {
            "type": "object",
            "properties": {
                "previous_hash": {
                    "type": "string",
                    "description": "Previous screen hash from android_screen_hash()",
                },
            },
            "required": ["previous_hash"],
        },
    },
    "android_pinch": {
        "name": "android_pinch",
        "description": "Pinch gesture at a point. scale > 1.0 zooms in, scale < 1.0 zooms out. Use for maps and photo galleries.",
        "parameters": {
            "type": "object",
            "properties": {
                "x": {"type": "integer", "description": "Center X coordinate"},
                "y": {"type": "integer", "description": "Center Y coordinate"},
                "scale": {
                    "type": "number",
                    "description": "Zoom scale factor (>1 zoom in, <1 zoom out, default 1.5)",
                    "default": 1.5,
                },
                "duration": {
                    "type": "integer",
                    "description": "Gesture duration in ms (default 300)",
                    "default": 300,
                },
            },
            "required": ["x", "y"],
        },
    },
    "android_media": {
        "name": "android_media",
        "description": "Control media playback (play, pause, toggle, next, previous). Works system-wide without opening media apps.",
        "parameters": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["play", "pause", "toggle", "next", "previous"],
                    "description": "Media action",
                },
            },
            "required": ["action"],
        },
    },
    "android_search_contacts": {
        "name": "android_search_contacts",
        "description": "Search phone contacts by name. Returns contact names and phone numbers. Use before android_call or android_send_sms.",
        "parameters": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "Name to search for"},
                "limit": {
                    "type": "integer",
                    "description": "Max results (default 20)",
                    "default": 20,
                },
            },
            "required": ["query"],
        },
    },
    "android_send_intent": {
        "name": "android_send_intent",
        "description": "Send an Android intent to start an activity. Enables deep linking, settings, and app-specific APIs.",
        "parameters": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "description": "Intent action e.g. android.settings.WIFI_SETTINGS",
                },
                "data_uri": {
                    "type": "string",
                    "description": "Optional data URI e.g. tel:+1234567890",
                },
                "extras": {
                    "type": "object",
                    "description": "Optional string extras as key-value pairs",
                },
                "package": {
                    "type": "string",
                    "description": "Optional target package name",
                },
            },
            "required": ["action"],
        },
    },
    "android_broadcast": {
        "name": "android_broadcast",
        "description": "Send an Android broadcast intent. Triggers system events or app-specific receivers.",
        "parameters": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "description": "Broadcast action e.g. android.intent.action.AIRPLANE_MODE",
                },
                "extras": {
                    "type": "object",
                    "description": "Optional string extras as key-value pairs",
                },
            },
            "required": ["action"],
        },
    },
}

# ── Tool handlers map ──────────────────────────────────────────────────────────

_HANDLERS = {
    "android_ping": lambda args, **kw: android_ping(),
    "android_read_screen": lambda args, **kw: android_read_screen(**args),
    "android_tap": lambda args, **kw: android_tap(**args),
    "android_tap_text": lambda args, **kw: android_tap_text(**args),
    "android_type": lambda args, **kw: android_type(**args),
    "android_swipe": lambda args, **kw: android_swipe(**args),
    "android_open_app": lambda args, **kw: android_open_app(**args),
    "android_press_key": lambda args, **kw: android_press_key(**args),
    "android_screenshot": lambda args, **kw: android_screenshot(),
    "android_scroll": lambda args, **kw: android_scroll(**args),
    "android_wait": lambda args, **kw: android_wait(**args),
    "android_get_apps": lambda args, **kw: android_get_apps(),
    "android_current_app": lambda args, **kw: android_current_app(),
    "android_setup": lambda args, **kw: android_setup(),
    "android_clipboard_read": lambda args, **kw: android_clipboard_read(),
    "android_clipboard_write": lambda args, **kw: android_clipboard_write(**args),
    "android_notifications": lambda args, **kw: android_notifications(**args),
    "android_long_press": lambda args, **kw: android_long_press(**args),
    "android_drag": lambda args, **kw: android_drag(**args),
    "android_describe_node": lambda args, **kw: android_describe_node(**args),
    "android_screen_hash": lambda args, **kw: android_screen_hash(),
    "android_macro": lambda args, **kw: android_macro(**args),
    "android_location": lambda args, **kw: android_location(),
    "android_send_sms": lambda args, **kw: android_send_sms(**args),
    "android_call": lambda args, **kw: android_call(**args),
    "android_speak": lambda args, **kw: android_speak(**args),
    "android_speak_stop": lambda args, **kw: android_speak_stop(),
    "android_events": lambda args, **kw: android_events(**args),
    "android_event_stream": lambda args, **kw: android_event_stream(**args),
    "android_screen_record": lambda args, **kw: android_screen_record(**args),
    "android_mic_record": lambda args, **kw: android_mic_record(**args),
    "android_mic_stop": lambda args, **kw: android_mic_stop(),
    "android_mic_status": lambda args, **kw: android_mic_status(),
    "android_mic_fetch": lambda args, **kw: android_mic_fetch(**args),
    "android_files_list": lambda args, **kw: android_files_list(**args),
    "android_files_search": lambda args, **kw: android_files_search(**args),
    "android_photo": lambda args, **kw: android_photo(**args),
    "android_torch": lambda args, **kw: android_torch(**args),
    "android_network_status": lambda args, **kw: android_network_status(**args),
    "android_volume": lambda args, **kw: android_volume(**args),
    "android_alarm": lambda args, **kw: android_alarm(**args),
    "android_timer": lambda args, **kw: android_timer(**args),
    "android_notify_reply": lambda args, **kw: android_notify_reply(**args),
    "android_file_put": lambda args, **kw: android_file_put(**args),
    "android_file_delete": lambda args, **kw: android_file_delete(**args),
    "android_files_permission": lambda args, **kw: android_files_permission(**args),
    "android_files_count": lambda args, **kw: android_files_count(**args),
    "android_file_get": lambda args, **kw: android_file_get(**args),
    "android_health": lambda args, **kw: android_health(**args),
    "android_read_widgets": lambda args, **kw: android_read_widgets(),
    "android_find_nodes": lambda args, **kw: android_find_nodes(**args),
    "android_diff_screen": lambda args, **kw: android_diff_screen(**args),
    "android_pinch": lambda args, **kw: android_pinch(**args),
    "android_media": lambda args, **kw: android_media(**args),
    "android_search_contacts": lambda args, **kw: android_search_contacts(**args),
    "android_send_intent": lambda args, **kw: android_send_intent(**args),
    "android_broadcast": lambda args, **kw: android_broadcast(**args),
}

# ── Registry registration ──────────────────────────────────────────────────────

try:
    from tools.registry import registry

    for tool_name, schema in _SCHEMAS.items():
        registry.register(
            name=tool_name,
            toolset="android",
            schema=schema,
            handler=_HANDLERS[tool_name],
            # android_setup must work without a bridge connection (it creates the connection)
            check_fn=(lambda: True)
            if tool_name == "android_setup"
            else _check_requirements,
            requires_env=[],  # ANDROID_BRIDGE_URL ist Pflicht-ENV, fail-closed (W3-01)
        )
except ImportError:
    # Running outside hermes-agent context (e.g. tests)
    pass
