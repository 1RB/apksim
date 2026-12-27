#!/usr/bin/env python3
"""Exercise shadow steps against stand-ins for the default and ART controls."""
import unittest
from unittest.mock import Mock

from shadow_steps import StepError, perform, snapshot

ART = ('[1,2,9,8] clickable text="One; two" tag="test" actions="click" ; '
       '[1,2,9,8] password-field clickable text="hidden" ; '
       '[1,2,9,8] offscreen text="Other" ; [1,2,9,8] desc="Next" ;')
DEFAULT = ('[0,0,48,32] desc="Next" role="Image" ; '
           '[0,40,48,72] clickable text="One;  two" role="Button" actions="click" ;')


class ShadowSteps(unittest.TestCase):
    def test_snapshot(self):
        for nodes in (ART, DEFAULT):
            control = {"activity": "app.Main", "nodes": nodes}.__getitem__
            self.assertEqual(snapshot(control), ("app.Main", ("Next", "One; two")))

    def test_indexed_target_and_async_expectations(self):
        replies = iter(['[0,0,3,4] offscreen desc="Next" ; ' + ART, ART, DEFAULT])
        calls = []

        def control(cmd):
            calls.append(cmd)
            if cmd == "nodes":
                return next(replies)
            if cmd == "config" or cmd.startswith("settle "):
                return "error: not supported by the art engine: " + cmd.split()[0]
            return "ok"

        perform(control, {"do": "tap", "target": {"desc": "Next", "index": 1}, "at": [9, 9],
                          "expect": ["One;  two", {"desc": "Next"}]}, 1)
        self.assertEqual([c for c in calls if c.startswith("tap ")], ["tap 5 5"])
        self.assertEqual(calls.count("nodes"), 3)

    def test_default(self):
        control = Mock(side_effect=[DEFAULT, "ok", "settled in 123 ms"])
        perform(control, {"do": "type", "text": "two words"}, 1)
        self.assertEqual([c.args[0] for c in control.call_args_list], ["nodes", "type two words", "settle 1000 100"])

    def test_unsafe_steps(self):
        control = Mock()
        for step in ({"do": "command", "command": ["quit"]}, {"do": "type", "text": "a\rquit"},
                     {"do": "type", "text": "x", "secret": "s1"}, {"do": "key", "key": "ENTER\nquit"},
                     {"do": "tap", "at": [1, "2\nquit"]}, {"do": "tap", "target": {"text": "a\nb"}},
                     {"do": "back", "expect": [{"view": "Unsupported"}]}, {"do": "swipe", "ms": True}):
            with self.assertRaisesRegex(StepError, "^unsupported$"):
                perform(control, step, 0)
        control.assert_not_called()
        control.return_value = ART
        with self.assertRaisesRegex(StepError, "^unsupported$"):
            perform(control, {"do": "type", "text": "private"}, 1)
        control.assert_called_once_with("nodes")

    def test_failures(self):
        with self.assertRaisesRegex(StepError, "^target-missing$"):
            perform(lambda _: ART, {"do": "tap", "target": {"text": "Other"}}, 0)
        with self.assertRaisesRegex(StepError, "^expectation-failed$"):
            perform(Mock(side_effect=["ok", "settled", ART]), {"do": "back", "expect": ["Other"]}, 0)
        for reply in ("error: private", "failed private"):
            with self.assertRaisesRegex(StepError, "^command-failed$"):
                perform(Mock(side_effect=[reply]), {"do": "key", "key": "TAB"}, 1)


if __name__ == "__main__":
    unittest.main()
