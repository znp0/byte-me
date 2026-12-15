import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import manifest


class ManifestTests(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.membership = self.root / "membership"

    def test_nested_cgroup_v2(self):
        self.membership.write_text("0::/job\n")
        child = self.root / "job"
        child.mkdir()
        (self.root / "cpu.max").write_text("150000 100000")
        (child / "cpu.max").write_text("max 100000")
        (self.root / "memory.max").write_text("max")
        (child / "memory.max").write_text("4294967296")
        self.assertEqual(manifest.limits(self.root, self.membership),
                         {"cpu_quota_cores": 1.5, "memory_limit_bytes": 4294967296})

    def test_legacy_cgroup_and_missing_memory(self):
        self.membership.write_text("3:cpu,cpuacct:/\n4:memory:/\n")
        cpu = self.root / "cpu"
        cpu.mkdir()
        (cpu / "cpu.cfs_quota_us").write_text("200000")
        (cpu / "cpu.cfs_period_us").write_text("100000")
        self.assertEqual(manifest.limits(self.root, self.membership),
                         {"cpu_quota_cores": 2, "memory_limit_bytes": None})

    def test_checksum_list_must_cover_all_inputs(self):
        (self.root / "revision.txt").write_text("a" * 40)
        names = ["revision.txt", "application.jar", "benchmark.py", "load.js", "mixed.js", "seed.sql", "manifest.py", "runner.py", "fixtures.py", "telemetry.py", "mysql_client.py"]
        (self.root / "SHA256SUMS").write_text("".join("b" * 64 + "  " + f + "\n" for f in names))
        revision, hashes = manifest.inputs(self.root)
        self.assertEqual(revision, "a" * 40)
        self.assertEqual(set(hashes), set(names))
        (self.root / "schema.sql").touch()
        with self.assertRaisesRegex(ValueError, "schema.sql"):
            manifest.inputs(self.root)

    @patch("manifest.environment", return_value={"java": "21", "cpu_quota_cores": 2})
    def test_comparison_and_secret_exclusion(self, _):
        config = {"tomcat_max_threads": 200, "levels": [50], "mysql_port": 3307}
        hashes = {"application.jar": "a", "schema.sql": "s", "load.js": "x"}
        with patch.dict(os.environ, DB_PASSWORD="sensitive"):
            manifest.write_manifest(self.root, "old", hashes, config)
        _.assert_called_once_with(3307)
        raw = (self.root / "manifest.json").read_text()
        self.assertNotIn("sensitive", raw)
        old, new = json.loads(raw), json.loads(raw)
        new["sha256"]["application.jar"] = "b"
        self.assertEqual(len(list(manifest.differences(old, new))), 1)
        new["revision"] = "new"
        del new["sha256"]["schema.sql"]
        self.assertEqual(list(manifest.differences(old, new)), [])
        new["sha256"]["load.js"] = "y"
        new["environment"]["cpu_quota_cores"] = 4
        new["config"]["tomcat_max_threads"] = 100
        self.assertEqual(len(list(manifest.differences(old, new))), 3)
