from io import StringIO
import unittest
from unittest.mock import Mock, patch

import fixtures
import manifest
from runner import Config


class FixtureTests(unittest.TestCase):
    def fixture(self, size=3, count=2):
        return fixtures.Fixture(Config(levels=(count,), cart_size=size), "test", StringIO())

    def test_item_ownership_and_stock(self):
        for size in (1, 3, 10, 50):
            data = self.fixture(size, 500)
            items = [item for user in data.customers for item in data.items(user)]
            self.assertEqual(len({row[0] for row in items}), 500 * size)
            self.assertEqual(len({row[2] for row in items}), size)
            self.assertEqual(sum(row[3] for row in items if row[2] == 1), data.stock)
        self.assertEqual(self.fixture().foods, [1, 2, 14])
        for value in (0, -1, 51, True):
            with self.assertRaises(ValueError):
                Config(cart_size=value)

    def test_same_count_different_contents_fails_reset(self):
        data = self.fixture()
        data.reference = fixtures.fingerprint({"foods": [[1, 50]]})
        with patch.object(data, "sql"), patch("fixtures.read_rows", return_value={"foods": [[1, 49]]}):
            with self.assertRaisesRegex(ValueError, "Fixture mismatch"):
                data.reset(Mock())

    def test_incomplete_seed_rejected_before_insert(self):
        data = self.fixture()
        with patch.object(data, "sql") as execute, patch("fixtures.read_rows", return_value={}):
            with self.assertRaisesRegex(ValueError, "record counts"):
                data.create()
            execute.assert_not_called()

    def test_wrong_role_or_empty_token_fails_before_cart(self):
        for role, token in [("ADMIN", "test"), ("CUSTOMER", "")]:
            session = Mock()
            session.get.return_value.status_code = 401
            session.post.return_value.json.return_value = {
                "accessToken": token, "tokenType": "Bearer", "expiresIn": 90,
                "user": {"id": "10001", "role": role, "email": "vu10001@byteme.example", "status": "ACTIVE"},
            }
            with self.assertRaisesRegex(ValueError, "Invalid credentials"):
                self.fixture().login(session, 10001, "vu10001@byteme.example", "CUSTOMER")

    def test_access_after_reset_requires_anonymous_and_admin_denial(self):
        data = self.fixture(count=1)
        data.admin_token = "admin"
        data.accounts = [{"token": "customer"}]
        session = Mock()
        for codes in ((200,), (401, 200)):
            session.get.side_effect = [Mock(status_code=code) for code in codes]
            with self.assertRaises(ValueError):
                data.verify_access(session)
        session.get.side_effect = [Mock(status_code=401), Mock(status_code=403)]
        with patch.object(data, "verify_cart") as verify:
            data.verify_access(session)
            verify.assert_called_once_with(session, 10001, "customer")

    def test_wrong_owner_and_stock_rejected(self):
        data = self.fixture(size=1)
        for user, stock in [(10002, 5), (10001, 0)]:
            session = Mock()
            session.get.return_value.json.return_value = {
                "id": 10001, "userId": user, "items": [
                    {"id": 10001, "quantity": 2, "food": {"id": 1, "status": "ACTIVE", "stockQuantity": stock}}
                ]}
            with self.assertRaises(ValueError):
                data.verify_cart(session, 10001, "test")

    def test_missing_or_different_fixture_fails_comparison(self):
        base = {"version": 1, "revision": "a", "sha256": {"fixtures.py": "f"},
                "config": {}, "environment": {}, "fixture": fixtures.fingerprint({"foods": [[1]]})}
        self.assertFalse(list(manifest.differences(base, dict(base))))
        for value in (None, fixtures.fingerprint({"foods": [[2]]})):
            self.assertTrue(list(manifest.differences(base, dict(base, fixture=value))))
