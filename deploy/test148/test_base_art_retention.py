"""保留预演的安全边界，不访问服务器、不调用删除 API。"""
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('base_art_retention', Path(__file__).with_name('audit-base-art-retention.py'))
audit = importlib.util.module_from_spec(spec); spec.loader.exec_module(audit)


class RetentionTest(unittest.TestCase):
    def setUp(self):
        self.file = {'sha256': 'a' * 64, 'size': '10'}
        self.objects = [{'domain': domain, **self.file, 'prefix': 'resources/test/', 'path': 'a'} for domain in ('owner-a', 'owner-b')]

    def test_same_bytes_in_another_domain_are_not_implicitly_protected(self):
        result = audit.classify(self.objects, [('owner-a', '100', '1', [self.file])], [])
        self.assertEqual(['RETAIN', 'REVIEW_ONLY'], [row['action'] for row in result])

    def test_old_revision_and_shared_model_references_are_preserved(self):
        result = audit.classify(self.objects[:1], [('owner-a', '100', '1', [self.file]), ('owner-a', '101', '2', [self.file])], [])
        self.assertEqual(2, len(result[0]['reasons']))
        self.assertEqual('RETAIN', result[0]['action'])

    def test_inflight_operations_protect_shared_bytes(self):
        result = audit.classify(self.objects[:1], [], [('owner-a', 'pending', [self.file])])
        self.assertEqual('RETAIN', result[0]['action'])

    def test_unreferenced_objects_only_receive_manual_review(self):
        result = audit.classify(self.objects, [], [])
        self.assertTrue(all(row['action'] == 'REVIEW_ONLY' for row in result))


if __name__ == '__main__':
    unittest.main()
