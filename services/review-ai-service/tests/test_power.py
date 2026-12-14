"""Aç/kapat bekçisi testleri: gerçek süreç ve RabbitMQ yok. Çalıştırma: python -m unittest"""
import json
import socket
import sys
import types
import unittest
from unittest import mock

sys.modules.setdefault("pika", types.SimpleNamespace(exceptions=types.SimpleNamespace(AMQPError=Exception)))

from app import power as p  # noqa: E402


class FakeProc:
    def __init__(self):
        self.returncode, self.calls = None, []

    def poll(self):
        return self.returncode

    def terminate(self):
        self.calls.append("term")

    def kill(self):
        self.calls.append("kill")
        self.returncode = -9

    def wait(self, timeout=None):
        return self.returncode


class WorkerTest(unittest.TestCase):
    def setUp(self):
        self.procs, self.ready, self.now = [], False, 1000

        def start():
            self.procs.append(FakeProc())
            return self.procs[-1]
        self.w = p.Worker(start, lambda: self.ready, lambda: self.now)

    def tick(self, wanted=None):
        if wanted is not None:
            self.w.wanted = wanted
        self.w.tick()
        return self.w.state

    def test_starts_asleep_and_opens_only_when_asked(self):
        self.assertEqual((self.tick(), self.procs), ("OFF", []))
        self.assertEqual(self.tick(True), "STARTING")
        self.assertEqual(self.tick(), "STARTING")
        self.ready = True
        self.assertEqual(self.tick(), "ON")
        self.assertEqual(len(self.procs), 1)

    def test_closing_waits_for_the_message_in_hand(self):
        self.ready = True
        self.tick(True), self.tick()
        self.assertEqual(self.tick(False), "STOPPING")
        self.assertEqual(self.tick(), "STOPPING")
        self.assertEqual(self.procs[0].calls, ["term"])
        self.procs[0].returncode = 0
        self.assertEqual(self.tick(), "OFF")

    def test_stuck_process_is_killed(self):
        self.tick(True), self.tick(False)
        self.now += p.STOP_TIMEOUT
        self.tick()
        self.assertEqual(self.procs[0].calls, ["term", "kill"])
        self.assertEqual(self.tick(), "OFF")

    def test_reopened_while_closing_starts_again_after_exit(self):
        self.tick(True), self.tick(False)
        self.assertEqual(self.tick(True), "STOPPING")
        self.assertEqual(len(self.procs), 1)
        self.procs[0].returncode = 0
        self.assertEqual(self.tick(), "STARTING")
        self.assertEqual(len(self.procs), 2)

    def test_crash_is_error_then_retried_and_off_clears_it(self):
        self.tick(True)
        self.procs[0].returncode = 1
        self.assertEqual((self.tick(), self.w.detail), ("ERROR", "worker_exited"))
        self.now += p.RETRY_AFTER - 1
        self.assertEqual(self.tick(), "ERROR")
        self.now += 1
        self.assertEqual(self.tick(), "STARTING")
        self.procs[1].returncode = 1
        self.assertEqual(self.tick(), "ERROR")
        self.assertEqual((self.tick(False), self.w.detail), ("OFF", None))
        self.assertEqual(self.tick(True), "STARTING")  # elle açınca bekleme yok


class CommandTest(unittest.TestCase):
    def test_only_the_known_command_is_read(self):
        def cmd(**over):
            return json.dumps({"type": p.COMMAND_TYPE, "version": 1, "data": {"on": True}, **over}).encode()
        self.assertIs(p.wanted_from(cmd()), True)
        self.assertIs(p.wanted_from(cmd(data={"on": False})), False)
        for bad in (cmd(type="X"), cmd(version=2), cmd(data={"on": "true"}), cmd(data=None), b"{", b"\xff", b"[]"):
            self.assertIsNone(p.wanted_from(bad), bad)

    def test_status_event_shape(self):
        e = p.status_event("ERROR", "worker_exited")
        self.assertEqual((e["type"], e["version"], e["data"]),
                         (p.STATUS_TYPE, 1, {"state": "ERROR", "detail": "worker_exited"}))


class SupervisorTest(unittest.TestCase):
    def test_unresolved_broker_name_does_not_stop_the_supervisor_or_the_worker(self):
        worker = mock.Mock(state="ON", detail=None)
        sup = p.Supervisor("amqp://x", worker)
        ticks = []

        def sleep(_):
            ticks.append(1)
            sup.stopping = len(ticks) >= 3
        with mock.patch.object(sup, "_connect", side_effect=socket.gaierror(-2, "x")), \
                mock.patch.object(p.time, "sleep", sleep):
            sup.run()
        self.assertEqual(worker.tick.call_count, 2)  # ilk tur bağlanamadı; sonraki turlar yapay zekâyı izledi
        worker.shutdown.assert_called_once()


if __name__ == "__main__":
    unittest.main()
