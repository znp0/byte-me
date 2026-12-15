from io import StringIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, patch

import fixtures
import manifest
import runner
import telemetry
from mysql_client import command


class MySQLClientTests(unittest.TestCase):
    def test_standard_port_preserves_kaggle_socket_authentication(self):
        self.assertEqual(command("-e", "SELECT 1"), ["mysql", "-e", "SELECT 1"])

    def test_socket_connected_to_wrong_port_fails_before_mutation(self):
        with patch("subprocess.check_output", return_value="3307\n"), \
                patch("subprocess.run") as execute, TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(ValueError, "same server port"):
                with runner.database(Path(tmp), StringIO()):
                    self.fail("Must not create a schema on the wrong instance")
            execute.assert_not_called()

    def test_nonstandard_port_reaches_admin_fixtures_metrics_and_manifest(self):
        def query(args, **kwargs):
            if "SELECT @@port" in args:
                return "3307\n"
            if "SELECT VERSION()" in args:
                return "8.0.test\n"
            if args[0] == "k6":
                return "test k6"
            return "2\t1000000000\n"

        log = StringIO()
        with TemporaryDirectory() as tmp, patch("subprocess.check_output", side_effect=query) as read, \
                patch("subprocess.run", return_value=Mock(stdout="", stderr='openjdk version "21"')) as execute:
            root = Path(tmp)
            (root / "schema.sql").touch()
            (root / "seed.sql").touch()
            with runner.database(root, log, 3307) as (name, _):
                data = fixtures.Fixture(runner.Config(mysql_port=3307), name, log)
                data.sql("SELECT 1")
                fixtures.read_rows(name, log, 3307)
                self.assertEqual(telemetry.sql_counters(name, 1, 3307), (2, 1))
                self.assertEqual(manifest.environment(3307)["mysql"], "8.0.test")
            calls = [call.args[0] for mock in (read, execute) for call in mock.call_args_list
                     if call.args[0][0] == "mysql"]
            self.assertGreaterEqual(len(calls), 10)
            for args in calls:
                self.assertIn("--port=3307", args)
                self.assertIn("--host=127.0.0.1", args)
                self.assertIn("--protocol=TCP", args)
