"""What the page gets of a moment without a serving cell (Export.moment): no service, a modem that names no SIM.

Runs the built jar (build.sh) on logs written by its own LogWriter, no phones or network. A JDK 17+ from JAVA_HOME or
the PATH:
    python3 -I test_moments.py
"""

import gzip
import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

JAR = Path(__file__).resolve().parent / "build" / "efira-mlog.jar"
JAVA = str(Path(os.environ["JAVA_HOME"], "bin", "java")) if os.environ.get("JAVA_HOME") else "java"
START = 1_700_000_000_000

# A log a line: its name, then a reading a second. «Q12»: the modem's own with SIM 1 and SIM 2 on a cell; «Q1-»: SIM 2
# without one; «A--»: Android's, both without; «no-sim», «no-permission»: no reading.
LOGS = {
    "restart": "Q12 Q1- no-sim no-sim no-sim A-- no-sim Q12",
    "service": "Q12 Q-- Q-- Q12",
    "never": "no-sim no-sim no-sim",
    "permission": "Q12 no-permission Q12",
}

MAKER = """
import com.efira.app.modem.*;
import com.efira.app.modem.log.*;
import java.nio.file.*;
import java.util.*;

public final class Maker {
    static SimRadio sim(int slot, boolean served) {
        var cell = new RadioCell(Rat.LTE, CellRole.PRIMARY, "001", "01", 10, 1234L + slot, 51, 1500, 3, 20000, -90.0, -10.5,
            null, 12.3, 11, 7, null, null, null, null, null, true, null);
        return new SimRadio(slot + 1, slot, "Test " + (slot + 1), served ? NetworkMode.LTE : NetworkMode.NONE,
            served ? List.of(cell) : List.of(), null, false, null, null, null);
    }

    public static void main(String[] args) throws Exception {
        for (int i = 1; i < args.length; i += 2) {
            var meta = new LogMeta(%dL, "test", "Synthetic", 34, "UTC", null, null, null, null, null, Map.of(), false);
            try (var writer = new LogWriter(Path.of(args[0], args[i] + ".mlog").toFile(), meta)) {
                var block = new ChunkBuilder();
                long at = %dL;
                for (String reading : args[i + 1].split(" ")) {
                    if (reading.startsWith("no-")) {
                        block.add(new StoppedRecord(at, reading.equals("no-sim") ? Blocked.NO_SIM : Blocked.PERMISSION));
                    } else {
                        var sims = List.of(sim(0, reading.charAt(1) != '-'), sim(1, reading.charAt(2) != '-'));
                        var source = reading.charAt(0) == 'Q' ? SourceKind.QUALCOMM : SourceKind.ANDROID;
                        block.add(new CellsRecord(new RadioSnapshot(source, at, sims), Map.of()));
                    }
                    at += 1000;
                }
                writer.seal(block.seal().pack(1, 0, 6));
            }
        }
    }
}
""" % (START, START)


class Log:
    """A log open in the worker, asked as the service asks it."""

    def __init__(self, path):
        self.worker = subprocess.Popen([JAVA, "-Xss4m", "-cp", str(JAR), "efira.mlog.Worker", str(path)],
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        self.answer()

    def answer(self):
        said, _, rest = self.worker.stdout.readline().decode().partition(" ")
        if said != "OK":
            raise AssertionError("the worker said " + said + " " + rest)
        return json.loads(gzip.decompress(self.worker.stdout.read(int(rest))))

    def ask(self, question):
        self.worker.stdin.write((question + "\n").encode())
        self.worker.stdin.flush()
        return self.answer()

    def moment(self, second, slot=None):
        """Half a second after the reading of [second]."""
        return self.ask(f"a {at(second) + 500}" + ("" if slot is None else f" {slot}"))

    def close(self):
        self.worker.stdin.close()
        self.worker.stdout.close()
        self.worker.wait(20)


def at(second):
    return START + second * 1000


class Moments(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.folder = tempfile.mkdtemp(prefix="efira-moments-")
        cls.addClassCleanup(shutil.rmtree, cls.folder, True)
        maker = Path(cls.folder, "Maker.java")
        maker.write_text(MAKER)
        subprocess.run([JAVA, "-cp", str(JAR), str(maker), cls.folder, *(word for log in LOGS.items() for word in log)], check=True)

    def open(self, name):
        log = Log(Path(self.folder, name + ".mlog"))
        self.addCleanup(log.close)
        return log

    def test_a_restarting_modem_leaves_its_last_reading(self):
        log = self.open("restart")
        for second in (2, 3, 4):
            with self.subTest(second=second):
                moment = log.moment(second, 0)
                self.assertEqual((moment["stopped"], moment["source"], moment["readingAt"]), ("NO_SIM", "QUALCOMM", at(second)))
                # Each SIM as it last was on a cell: SIM 2 lost its own a reading before the stop.
                self.assertEqual([(s["slot"], s["carrier"], s["mode"], len(s["cells"]), s["staleAt"]) for s in moment["sims"]],
                                 [(0, "Test 1", "LTE", 1, at(1)), (1, "Test 2", "LTE", 1, at(0))])
                self.assertEqual([("pages" in s) for s in moment["sims"]], [True, False])

    def test_the_pages_stay_the_modems_after_androids_readings(self):
        log = self.open("restart")
        moment = log.moment(6)
        self.assertEqual((moment["stopped"], moment["source"]), ("NO_SIM", "QUALCOMM"))
        self.assertEqual([s["staleAt"] for s in moment["sims"]], [at(1), at(0)])
        back = log.moment(7)
        self.assertNotIn("stopped", back)
        self.assertEqual([s.get("staleAt") for s in back["sims"]], [None, None])

    def test_every_reading_is_a_step(self):
        """Those without a cell on any SIM stand beside the columns, which have the others."""
        for name, unserved in (("restart", [2, 3, 4, 5, 6]), ("service", [1, 2]), ("permission", [1])):
            with self.subTest(log=name):
                series = self.open(name).ask("s")
                self.assertEqual(series["unserved"], [at(second) for second in unserved])
                served = {t for sim in series["sims"].values() for t in sim["t"]}
                self.assertEqual(sorted(served | set(series["unserved"])), [at(second) for second in range(len(LOGS[name].split()))])
        self.assertNotIn("unserved", self.open("never").ask("s"))

    def test_no_service_is_no_stop(self):
        moment = self.open("service").moment(2)
        self.assertNotIn("stopped", moment)
        self.assertEqual(moment["source"], "QUALCOMM")
        self.assertEqual([s["staleAt"] for s in moment["sims"]], [at(0), at(0)])

    def test_nothing_stands_in_where_no_sim_was_read(self):
        moment = self.open("never").moment(1)
        self.assertEqual(moment["stopped"], "NO_SIM")
        self.assertFalse({"sims", "source"} & moment.keys())

    def test_other_stops_stay_empty(self):
        moment = self.open("permission").moment(1)
        self.assertEqual(moment["stopped"], "PERMISSION")
        self.assertFalse({"sims", "source"} & moment.keys())


if __name__ == "__main__":
    unittest.main()
