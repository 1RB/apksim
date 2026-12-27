"""The subset of apksim-journey/1 shared by the default and ART controls."""
import time

import journey


class StepError(Exception):
    """A reportable reason. Keep commands, replies, and app data out of errors."""


KEYS = ("BACK", "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "DPAD_CENTER", "TAB", "ENTER", "DEL")


def _require(ok):
    if not ok:
        raise StepError("unsupported")


def _label(value):
    return isinstance(value, str) and 0 < len(value) <= 1024 and value.isprintable() and value.strip()


def _point(value):
    return isinstance(value, list) and len(value) == 2 and all(type(n) is int and 0 <= n <= 65535 for n in value)


def validate(step):
    """Check the entire step before sending input, including expectations and any extra fields."""
    _require(isinstance(step, dict))
    action = step.get("do")
    fields = {"n", "do", "expect"}
    _require("n" not in step or type(step["n"]) is int)
    expected = step.get("expect", [])
    _require(isinstance(expected, list) and all(_label(e) or isinstance(e, dict) and set(e) == {"desc"}
                                                and _label(e["desc"]) for e in expected))
    if action == "tap":
        fields.update(("target", "at"))
        _require("at" in step or "target" in step)
        if "at" in step:
            _require(_point(step["at"]))
        if "target" in step:
            target = step["target"]
            _require(isinstance(target, dict))
            keys = set(target) - {"index"}
            _require(len(keys) == 1 and keys <= {"text", "desc", "id"} and _label(target[next(iter(keys))]))
            index = target.get("index", 0)
            _require(type(index) is int and index >= 0)
    elif action == "swipe":
        fields.update(("from", "to", "ms", "fling"))
        _require(_point(step.get("from")) and _point(step.get("to")))
        _require(type(step.get("ms")) is int and 1 <= step["ms"] <= 10000)
        _require(isinstance(step.get("fling", False), bool))
    elif action == "type":
        fields.add("text")
        text = step.get("text")
        # The default control splits on whitespace. ART takes the rest of the line verbatim.
        _require(_label(text) and text == " ".join(text.split()))
    elif action == "key":
        fields.add("key")
        _require(step.get("key") in KEYS)
    else:
        _require(action == "back")
    _require(set(step) <= fields)


def _ask(control, command):
    reply = control(command)
    if reply.startswith("error: not supported by the art engine: ") and command.split()[0] in ("config", "settle"):
        return ""
    if reply.startswith(("error:", "unknown ", "usage:", "failed ")):
        raise StepError("command-failed")
    return reply


def _visible(control):
    for node in journey.nodes(lambda cmd: _ask(control, cmd)):
        left, top, right, bottom = node["bounds"]
        if left < right and top < bottom and not node["flags"] & {"offscreen", "password-field"}:
            yield node


def snapshot(control):
    """Compare visible labels locally. Neither ordering nor pixel bounds need match."""
    activity = _ask(control, "activity")
    labels = [" ".join(node[key].split()) for node in _visible(control)
              for key in ("text", "desc", "hint") if node.get(key, "").strip()]
    return activity, tuple(sorted(labels))


def perform(control, step, timeout):
    """Run one action and wait for its expected labels, with timeout in seconds."""
    validate(step)
    action = step["do"]
    if action == "tap":
        at = step.get("at")
        if "target" in step:
            target = step["target"]
            # Android can uppercase a button label while ART keeps the original casing.
            # Prefer exact text. Fold case only when it resolves to a single spelling.
            if "text" in target:
                text = target["text"]
                spellings = {n["text"] for n in _visible(control)
                             if n.get("text", "").casefold() == text.casefold()}
                if len(spellings) == 1:
                    target = dict(target, text=spellings.pop())
            at = journey.find(lambda cmd: _ask(control, cmd), target, timeout)
            if at is None:
                raise StepError("target-missing")
        command = f"tap {at[0]} {at[1]}"
    elif action == "swipe":
        how = "swipe" if step.get("fling", step["ms"] < 250) else "drag"
        command = "{} {} {} {} {} {}".format(how, *step["from"], *step["to"], step["ms"])
    elif action == "type":
        # Neither engine reports focus in 'nodes'. Refuse any screen with a password field.
        if any("password-field" in node["flags"] for node in journey.nodes(lambda cmd: _ask(control, cmd))):
            raise StepError("unsupported")
        command = "type " + step["text"]
    elif action == "key":
        command = "key " + step["key"]
    else:
        command = "back"
    if _ask(control, command) != "ok":
        raise StepError("command-failed")

    # The default control acknowledges queued input. ART handles the action inline.
    end = time.monotonic() + timeout
    _ask(control, f"settle {max(1, int(timeout * 1000))} 100")
    expected = {("text", e) if isinstance(e, str) else ("desc", e["desc"]) for e in step.get("expect", [])}
    while expected:
        shown = {(key, n[key]) for n in _visible(control) for key in ("text", "desc") if key in n}
        if expected <= shown:
            break
        left = end - time.monotonic()
        if left <= 0:
            raise StepError("expectation-failed")
        time.sleep(min(0.1, left))
