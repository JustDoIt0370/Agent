import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "scripts"))
import record_cases


class RecordCasesTest(unittest.TestCase):
    def test_layout_keeps_the_content_and_puts_outer_items_on_their_own_lines(self):
        value = {"id": "a", "signals": {"signals": [{"id": "up", "value": 1}, {"id": "cpu", "value": None}]}, "trends": {"up": [1, None]}, "empty": []}
        text = record_cases.layout(value)
        self.assertEqual(value, json.loads(text))
        self.assertIn('\n{"id": "cpu", "value": null}\n', text)

    def test_the_instance_used_for_recording_does_not_show(self):
        content = {"id": "x", "service": "order-3", "logs": "GET http://127.0.0.1:8093/stock/1"}
        with tempfile.TemporaryDirectory() as folder, mock.patch.object(record_cases, "OUTPUT", Path(folder)):
            record_cases.save(content, record_cases.Target("order-3", "http://127.0.0.1:8093"))
            saved = json.loads((Path(folder) / "x.json").read_text(encoding="utf-8"))
        self.assertEqual({"id": "x", "service": "order-service", "logs": "GET http://127.0.0.1:8090/stock/1"}, saved)

    def test_recorded_answers_match_the_script(self):
        """改了脚本里的答案，却没有同步到录好的考题。"""
        saved = {path.stem: json.loads(path.read_text(encoding="utf-8")) for path in record_cases.OUTPUT.glob("*.json")}
        self.assertEqual({case.id for case in record_cases.CASES}, set(saved))
        for case in record_cases.CASES:
            self.assertEqual((case.title, case.expected, case.mentions), tuple(saved[case.id][key] for key in ("title", "expected", "mentions")))

    def test_recordings_do_not_tell_which_fault_was_injected(self):
        for path in record_cases.OUTPUT.glob("*.json"):
            evidence = json.loads(path.read_text(encoding="utf-8"))
            text = json.dumps([evidence["signals"], evidence["logs"], evidence["trends"]]).lower()
            self.assertNotIn("fault", text, path.name)
            for field in ("queryms", "stockms", "stockstatus", "databasedown", "leakedconnections", "busythreads", "retainedmb"):
                self.assertNotIn(field, text, path.name)


if __name__ == "__main__":
    unittest.main()
