"""Deterministic benchmark data for both the legacy schema and Flyway."""
import hashlib
import json
import subprocess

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


def read_rows(database, log):
    queries = [
        f"SELECT '{table}', JSON_ARRAY({columns}) FROM {table} ORDER BY id;"
        for table, columns in COLUMNS.items()
    ]
    result = subprocess.run(["mysql", "--default-character-set=utf8mb4", "-NBr", database],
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
        self.count = config.account_count
        self.app_url = config.app_url
        self.customers = range(START, START + self.count)
        # Keep the original cart for size 3. Add dedicated foods for larger carts.
        self.foods = [1, 2, 14][:config.cart_size] + list(range(START, START + config.cart_size - 3))
        self.stock = 2 * self.count
        self.accounts = []

    def sql(self, statement):
        subprocess.run(["mysql", self.database], input=statement, text=True, stderr=self.log, check=True)

    def items(self, user):
        base = START + (user - START) * len(self.foods)
        return [[base + i, user, food, 1 if i == 1 else 2] for i, food in enumerate(self.foods)]

    def create(self):
        expected = read_rows(self.database, self.log)
        if fingerprint(expected)["counts"] != SEED_COUNTS:
            raise ValueError("Unexpected record counts in seed.sql")
        for row in expected["foods"]:
            if row[0] in self.foods:
                row[6] = max(row[6], self.stock)
        for food in self.foods[3:]:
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
        self.reference = fingerprint(expected)

        users = ",".join(f"({user})" for user in self.customers)
        slots = ",".join(f"({i},{food})" for i, food in enumerate(self.foods))
        self.sql(f"""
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
            SELECT food_id, 1, CONCAT('Benchmark food ', food_id), 50000, {self.stock}, 'ACTIVE', @stamp, @stamp
            FROM menu WHERE pos >= 3;
            UPDATE foods JOIN menu ON foods.id = menu.food_id
            SET stock_quantity = GREATEST(stock_quantity, {self.stock}), updated_at = @stamp;
            INSERT INTO cart_items (id, cart_id, food_id, quantity, created_at, updated_at)
            SELECT {START} + (b.id - {START}) * {len(self.foods)} + m.pos, b.id, m.food_id,
                   IF(m.pos = 1, 1, 2), @stamp, @stamp FROM benchmark_ids b CROSS JOIN menu m;
            COMMIT;
        """)
        self.verify_data()

    def verify_data(self):
        actual = fingerprint(read_rows(self.database, self.log))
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
        # Suppress the session's metrics token when testing anonymous access.
        if session.get(url, headers={"Authorization": None}, timeout=30).status_code != 401:
            raise ValueError("Anonymous cart access must return 401")
        headers = {"Authorization": "Bearer " + self.admin_token}
        if session.get(url, headers=headers, timeout=30).status_code != 403:
            raise ValueError("Admin cart access must return 403")
        for user, account in zip(self.customers, self.accounts, strict=True):
            self.verify_cart(session, user, account["token"])

    def authorize(self, session):
        self.admin_token = self.login(session, 1, "admin@byteme.example", "ADMIN")
        for user in self.customers:
            email = f"vu{user}@byteme.example"
            token = self.login(session, user, email, "CUSTOMER")
            self.accounts.append({"userId": user, "email": email, "token": token,
                                  "itemId": self.items(user)[0][0]})
        self.verify_access(session)

    def reset(self, session):
        # Only the PUT workload mutates business data. Reject unexpected changes elsewhere.
        self.sql(f"""UPDATE cart_items SET quantity = 2, updated_at = '2026-10-01 00:00:00'
                     WHERE food_id = 1 AND cart_id BETWEEN {START} AND {self.customers.stop - 1};""")
        self.verify_data()
        self.verify_access(session)
