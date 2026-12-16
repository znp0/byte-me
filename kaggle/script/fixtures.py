"""Deterministic benchmark data for both the legacy schema and Flyway."""
from collections import Counter
import hashlib
import json
import subprocess
from urllib.parse import urlencode

from mysql_client import command as mysql_command

# Explicit business columns in primary-key order. No schema metadata, JWTs or audit clocks.
COLUMNS = {
    "users": "id,full_name,email,phone,role,status",
    "categories": "id,name,description",
    "foods": "id,category_id,name,description,CAST(price AS CHAR),image_url,stock_quantity,status",
    "carts": "id,user_id",
    "cart_items": "id,cart_id,food_id,quantity",
    "orders": ("id,user_id,status,order_type,table_number,recipient_name,shipping_phone,"
               "shipping_address,payment_method,note,confirmed_by,cancelled_at,completed_at,created_at"),
    "order_items": "id,order_id,food_id,food_name,CAST(unit_price AS CHAR),quantity",
}
SEED_COUNTS = {"users": 8, "categories": 6, "foods": 18, "carts": 5, "cart_items": 6,
               "orders": 8, "order_items": 16}
START = 10001


def read_rows(database, log, port=3306):
    queries = [
        f"SELECT '{table}', JSON_ARRAY({columns}) FROM {table} ORDER BY id;"
        for table, columns in COLUMNS.items()
    ]
    result = subprocess.run(mysql_command("--default-character-set=utf8mb4", "-NBr", database, port=port),
                            input="\n".join(queries), stdout=subprocess.PIPE,
                            stderr=log, encoding="utf-8", check=True)
    rows = {table: [] for table in COLUMNS}
    for line in result.stdout.splitlines():
        table, payload = line.split("\t", 1)
        rows[table].append(json.loads(payload))
    return rows


def fingerprint(rows):
    encoded = json.dumps(rows, sort_keys=True, separators=(",", ":")).encode()
    return {"counts": {table: len(values) for table, values in rows.items()},
            "logical_sha256": hashlib.sha256(encoded).hexdigest()}


class Fixture:
    def __init__(self, config, database, log):
        self.database = database
        self.log = log
        self.config = config
        self.checkout = config.apis == ("checkout",) or "checkout" in config.mixed_load
        self.count = config.account_count
        self.app_url = config.app_url
        self.customers = range(START, START + self.count)
        # Keep the original cart for size 3. Add dedicated foods for larger carts.
        self.foods = [1, 2, 14][:config.cart_size] + list(range(START, START + config.cart_size - 3))
        extra = max(0, config.cart_size - 3)
        if self.checkout:
            self.foods = list(range(START, START + config.cart_size))
            extra = self.count * config.cart_size  # Identical menu for both contention modes.
        self.extra_foods = range(START, START + extra + config.menu_extra)
        self.stock = 2 * self.count
        self.accounts = []

    def sql(self, statement):
        subprocess.run(mysql_command(self.database, port=self.config.mysql_port),
                       input=statement, text=True, stderr=self.log, check=True)

    def items(self, user):
        base = START + (user - START) * len(self.foods)
        offset = base - START if self.checkout and self.config.checkout_mode == "distinct" else 0
        return [[base + i, user, food + offset, 1 if i == 1 else 2] for i, food in enumerate(self.foods)]

    def create(self):
        expected = read_rows(self.database, self.log, self.config.mysql_port)
        if fingerprint(expected)["counts"] != SEED_COUNTS:
            raise ValueError("Unexpected record counts in seed.sql")
        for row in expected["foods"]:
            if row[0] in self.foods:
                row[6] = max(row[6], self.stock)
        for food in self.extra_foods:
            expected["foods"].append([food, 1, f"Benchmark food {food}", None, "50000.00",
                                      None, self.stock, "ACTIVE"])
        for user in self.customers:
            expected["users"].append([user, f"Benchmark {user}", f"vu{user}@byteme.example",
                                      f"09{user:08d}", "CUSTOMER", "ACTIVE"])
            expected["carts"].append([user, user])
            expected["cart_items"].extend(self.items(user))
        active = [row for row in expected["foods"] if row[7] == "ACTIVE"]
        self.active_ids = [row[0] for row in active]
        self.search_ids = [row[0] for row in active
                           if "phở" in row[2].casefold() or "phở" in (row[3] or "").casefold()]
        order_sql = self.prepare_orders(expected)
        self.reference = fingerprint(expected)
        if self.checkout:
            self.before = expected

        users = ",".join(f"({user})" for user in self.customers)
        slots = ",".join(f"({i},{food})" for i, food in enumerate(self.foods))
        extra = ",".join(f"({food})" for food in self.extra_foods)
        extra_sql = f"INSERT INTO extra_foods VALUES {extra};" if extra else ""
        distinct = self.checkout and self.config.checkout_mode == "distinct"
        offset = f"(b.id - {START}) * {len(self.foods)}" if distinct else "0"
        self.sql(f"""
            CREATE TEMPORARY TABLE extra_foods (id BIGINT PRIMARY KEY);
            {extra_sql}
            CREATE TEMPORARY TABLE benchmark_ids (id BIGINT PRIMARY KEY);
            INSERT INTO benchmark_ids VALUES {users};
            CREATE TEMPORARY TABLE menu (pos INT PRIMARY KEY, food_id BIGINT);
            INSERT INTO menu VALUES {slots};
            SET @stamp = '2026-10-01 00:00:00';
            START TRANSACTION;
            INSERT INTO users (id, full_name, email, phone, password_hash, role, status, created_at, updated_at)
            SELECT b.id, CONCAT('Benchmark ', b.id), CONCAT('vu', b.id, '@byteme.example'),
                   CONCAT('09', LPAD(b.id, 8, '0')), u.password_hash, 'CUSTOMER', 'ACTIVE', @stamp, @stamp
            FROM benchmark_ids b CROSS JOIN users u WHERE u.id = 4;
            INSERT INTO carts (id, user_id, created_at, updated_at)
            SELECT id, id, @stamp, @stamp FROM benchmark_ids;
            INSERT INTO foods (id, category_id, name, price, stock_quantity, status, created_at, updated_at)
            SELECT id, 1, CONCAT('Benchmark food ', id), 50000, {self.stock}, 'ACTIVE', @stamp, @stamp
            FROM extra_foods;
            UPDATE foods JOIN menu ON foods.id = menu.food_id
            SET stock_quantity = GREATEST(stock_quantity, {self.stock}), updated_at = @stamp;
            INSERT INTO cart_items (id, cart_id, food_id, quantity, created_at, updated_at)
            SELECT {START} + (b.id - {START}) * {len(self.foods)} + m.pos, b.id, m.food_id + {offset},
                   IF(m.pos = 1, 1, 2), @stamp, @stamp FROM benchmark_ids b CROSS JOIN menu m;
            {order_sql}
            COMMIT;
        """)
        self.verify_data()

    def prepare_orders(self, rows):
        cfg = self.config
        stamp = "2026-10-01 00:00:00.000000"
        batch = []
        for i in range(cfg.order_count):
            key = START + i
            user = START + i % self.count
            status = cfg.order_statuses[i % len(cfg.order_statuses)]
            delivery = status == "SHIPPING" or (i // len(cfg.order_statuses)) % 2 == 1
            kind = "DELIVERY" if delivery else "DINE_IN"
            confirmed = status not in ("PENDING", "CANCELLED")
            details = [None, "Test", "0900000000", "Test", "COD"] if delivery else ["A", None, None, None, "CASH"]
            rows["orders"].append([key, user, status, kind, *details, None, 2 if confirmed else None,
                                   stamp if status == "CANCELLED" else None,
                                   stamp if status == "COMPLETED" else None, stamp])
            rows["order_items"].append([key, key, 1, rows["foods"][0][2], rows["foods"][0][4], 1])
            batch.append(f"({key},{user},'{status}','{kind}')")
        if "orders" in cfg.apis:
            statuses = [cfg.order_status] if cfg.order_status else ["PENDING", "CONFIRMED", "PROCESSING", "SHIPPING"]
            matches = [row for row in rows["orders"] if row[2] in statuses and
                       (not cfg.order_type or row[3] == cfg.order_type)]
            matches.sort(key=lambda row: (row[-1], row[0]), reverse=True)
            start = cfg.order_page * cfg.order_size
            self.page = dict(page=cfg.order_page, size=cfg.order_size, totalElements=len(matches),
                             content=[row[:4] for row in matches[start:start + cfg.order_size]])
            query = dict(page=cfg.order_page, size=cfg.order_size)
            if cfg.order_status:
                query["status"] = cfg.order_status
            if cfg.order_type:
                query["orderType"] = cfg.order_type
            self.order_query = urlencode(query)
        if not batch:
            return ""
        return f"""
            INSERT INTO orders (id,user_id,status,order_type,table_number,recipient_name,shipping_phone,
              shipping_address,payment_method,confirmed_by,confirmed_at,cancelled_at,completed_at,created_at,updated_at)
            SELECT id,uid,state,kind,IF(kind='DINE_IN','A',NULL),IF(kind='DELIVERY','Test',NULL),
              IF(kind='DELIVERY','0900000000',NULL),IF(kind='DELIVERY','Test',NULL),IF(kind='DELIVERY','COD','CASH'),
              IF(state IN ('PENDING','CANCELLED'),NULL,2),IF(state IN ('PENDING','CANCELLED'),NULL,@stamp),
              IF(state='CANCELLED',@stamp,NULL),IF(state='COMPLETED',@stamp,NULL),@stamp,@stamp
            FROM (VALUES {",".join("ROW" + row for row in batch)}) AS generated_orders(id,uid,state,kind);
            INSERT INTO order_items (id,order_id,food_id,food_name,unit_price,quantity,created_at)
            SELECT o.id,o.id,f.id,f.name,f.price,1,@stamp FROM orders o JOIN foods f ON f.id=1 WHERE o.id >= {START};
        """

    def verify_data(self):
        actual = fingerprint(read_rows(self.database, self.log, self.config.mysql_port))
        if actual != self.reference:
            raise ValueError(f"Fixture mismatch: expected {self.reference}, found {actual}")
        print(f"Verified {actual}", file=self.log, flush=True)

    def verify_cart(self, session, user, token):
        response = session.get(self.app_url + "/api/cart", headers={"Authorization": "Bearer " + token},
                               timeout=30)
        response.raise_for_status()
        cart = response.json()
        items = sorted([i["id"], cart["id"], i["food"]["id"], i["quantity"]] for i in cart["items"])
        if cart["userId"] != user or items != self.items(user):
            raise ValueError(f"Incorrect cart or token owner for user {user}")
        if any(i["food"]["status"] != "ACTIVE" or i["food"]["stockQuantity"] < self.stock
               for i in cart["items"]):
            raise ValueError(f"Insufficient active stock for user {user}")

    def login(self, session, user, email, role):
        response = session.post(self.app_url + "/api/auth/token", timeout=30,
                                json={"email": email, "password": "ByteMeDemo!2026"})
        response.raise_for_status()
        body = response.json()
        account = body["user"]
        if (body["tokenType"] != "Bearer" or not body["accessToken"] or body["expiresIn"] <= 0
                or str(account["id"]) != str(user) or account["email"] != email
                or account["role"] != role or account["status"] != "ACTIVE"):
            raise ValueError(f"Invalid credentials or role for user {user}")
        return body["accessToken"]

    def verify_access(self, session):
        url = self.app_url + "/api/cart"
        # Suppress the session's customer token when testing anonymous access.
        if session.get(url, headers={"Authorization": None}, timeout=30).status_code != 401:
            raise ValueError("Anonymous cart access must return 401")
        headers = {"Authorization": "Bearer " + self.admin_token}
        if session.get(url, headers=headers, timeout=30).status_code != 403:
            raise ValueError("Admin cart access must return 403")
        for user, account in zip(self.customers, self.accounts, strict=True):
            self.verify_cart(session, user, account["token"])

    def authorize(self, session):
        if "orders" in self.config.apis and not self.config.mixed_load:
            self.employee_token = self.login(session, 2, "huong.employee@byteme.example", "EMPLOYEE")
        self.admin_token = self.login(session, 1, "admin@byteme.example", "ADMIN")
        for user in self.customers:
            email = f"vu{user}@byteme.example"
            token = self.login(session, user, email, "CUSTOMER")
            self.accounts.append({"userId": user, "email": email, "token": token,
                                  "itemId": self.items(user)[0][0]})
            if self.checkout:
                self.accounts[-1]["items"] = [row[2:] for row in self.items(user)]
        self.verify_access(session)

    def reset(self, session):
        # Restore only the line targeted by the PUT workload.
        self.sql(f"""UPDATE cart_items SET quantity = 2, updated_at = '2026-10-01 00:00:00'
                     WHERE food_id = 1 AND cart_id BETWEEN {START} AND {self.customers.stop - 1};""")
        self.verify_data()
        self.verify_access(session)

    def check_checkout(self, result, users, path):
        current = read_rows(self.database, self.log, self.config.mysql_port)
        if self.config.mixed_load:
            buyers = [r["user"] for r in result.get("receipts", [])]
            if len(buyers) == users and len(set(buyers)) == users and set(buyers) <= set(self.customers):
                expected_users = sorted(buyers)
            else:
                expected_users = list(self.customers[:users])
        else:
            expected_users = list(self.customers[:users])
        report = checkout_report(self.before, current, result, expected_users)
        path.write_text(json.dumps(report, indent=2) + "\n")
        if report["errors"]:
            print(f"Checkout correctness failed: {path} {report['errors']}", file=self.log, flush=True)
        return len(report["errors"])

    def restore_checkout(self, session):
        # Save the audit first. A failed reset must stop the remaining workloads.
        last = self.customers.stop - 1
        self.sql(f"""
            START TRANSACTION;
            DELETE i FROM order_items i JOIN orders o ON i.order_id=o.id
              WHERE o.user_id BETWEEN {START} AND {last} AND o.id > {self.before['orders'][-1][0]};
            DELETE FROM orders WHERE user_id BETWEEN {START} AND {last} AND id > {self.before['orders'][-1][0]};
            DELETE FROM cart_items WHERE cart_id BETWEEN {START} AND {last};
            UPDATE foods SET stock_quantity={self.stock} WHERE id BETWEEN {START} AND {self.extra_foods.stop - 1};
            INSERT INTO cart_items (id,cart_id,food_id,quantity) VALUES
              {",".join("(" + ",".join(map(str, row)) + ")" for user in self.customers for row in self.items(user))};
            COMMIT;
        """)
        self.verify_data()
        self.verify_access(session)


def checkout_report(before, current, result, users):
    """Reconcile successful API receipts with all persisted changes, including failed buyers."""
    receipts = result["receipts"]
    orders = {r["user"]: r["order"] for r in receipts if r["order"]}
    errors = []
    if (Counter(r["user"] for r in receipts) != Counter(users)
            or any(r["count"] != 1 for r in receipts) or result["requests"] != len(users)):
        errors.append("expected one checkout per customer")
    if len(orders) != result["successful_requests"] or len(set(orders.values())) != len(orders):
        errors.append("duplicate or missing order receipts")
    new_orders = current["orders"][len(before["orders"]):]
    new_items = current["order_items"][len(before["order_items"]):]
    for table in ("orders", "order_items"):
        if current[table][:len(before[table])] != before[table]:
            errors.append("changed existing " + table)
    expected = sorted([key, user, "PENDING", "DINE_IN", "A", None, None, None, "CASH",
                       None, None, None, None] for user, key in orders.items())
    if [row[:-1] for row in new_orders] != expected:
        errors.append("unexpected order IDs, owners or state")
    foods = {food[0]: food for food in before["foods"]}
    sold = Counter()
    items, remaining = [], []
    for row in before["cart_items"]:
        _, user, food, qty = row
        if user in orders:
            sold[food] += qty
            items.append([orders[user], food, foods[food][2], foods[food][4], qty])
        else:
            remaining.append(row)
    if sorted(row[1:] for row in new_items) != sorted(items):
        errors.append("order item snapshot mismatch")
    if current["carts"] != before["carts"] or current["cart_items"] != remaining:
        errors.append("cart mismatch")
    stock = {row[0]: row[6] for row in current["foods"]}
    expected_stock = {key: row[6] - sold[key] for key, row in foods.items()}
    if stock != expected_stock or any(n < 0 for n in stock.values()):
        errors.append("stock mismatch")
    return dict(customers=len(users), successful=result["successful_requests"], created=len(new_orders),
                expected_items=len(items), actual_items=len(new_items), remaining_cart_items=len(current["cart_items"]),
                stock_deltas={key: dict(expected=expected_stock.get(key), actual=stock.get(key))
                              for key in sorted(stock.keys() | expected_stock.keys())
                              if stock.get(key) != expected_stock.get(key)}, errors=errors)
