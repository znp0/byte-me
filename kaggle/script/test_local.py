"""Guard the local experiment's budget and honest reporting of failed workloads."""
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('local_paired', Path(__file__).parents[1] / 'local/paired.py')
paired = importlib.util.module_from_spec(spec)
spec.loader.exec_module(paired)


class LocalExperimentTests(unittest.TestCase):
    def test_budget_rejects_extra_cpus_memory_or_swap(self):
        for quota, memory, affinity, swap in (
            (8, 30 * 1024**3, {0, 2, 4, 6}, '0'),
            (4, 31 * 1024**3, {0, 2, 4, 6}, '0'),
            (4, 30 * 1024**3, set(range(20)), '0'),
            (4, 30 * 1024**3, {0, 2, 4, 6}, 'max'),
        ):
            with self.subTest(quota=quota, memory=memory, affinity=affinity, swap=swap), \
                    patch.object(paired.manifest, 'limits', return_value=dict(cpu_quota_cores=quota, memory_limit_bytes=memory)), \
                    patch.object(paired.os, 'sched_getaffinity', return_value=affinity), \
                    patch.object(Path, 'read_text', return_value=swap), self.assertRaises(RuntimeError):
                paired.preflight()

    def test_exact_shared_budget_is_accepted(self):
        with patch.object(paired.manifest, 'limits', return_value=dict(cpu_quota_cores=4, memory_limit_bytes=30*1024**3)), \
                patch.object(paired.os, 'sched_getaffinity', return_value={0, 2, 4, 6}), \
                patch.object(Path, 'read_text', side_effect=['0', '400000 100000']):
            self.assertEqual(paired.preflight()['cpu_max'], '400000 100000')

    def test_rejections_errors_and_failed_audits_are_not_filtered(self):
        rows = [dict(case='cart', api='cart_write', variant='after', successful_rps=str(n),
                     rejected_requests='100', error_requests='2', data_errors='1') for n in (1, 2, 9)]
        data = paired.comparison(rows)[0]['after']
        self.assertEqual(data['successful_rps'], dict(median=2, min=1, max=9))
        self.assertEqual(data['rejected_requests']['median'], 100)
        self.assertEqual(data['error_requests']['median'], 2)
        self.assertEqual(data['data_errors']['median'], 1)
