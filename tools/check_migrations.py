#!/usr/bin/env python3
"""Проверяет SQL миграций 18→21 в памяти: python3 tools/check_migrations.py."""

import json
from pathlib import Path
import re
import sqlite3
import unittest

ROOT = Path(__file__).resolve().parents[1]
DATABASE = ROOT / "app/src/main/java/io/heckel/ntfy/db/Database.kt"
SCHEMAS = ROOT / "app/schemas/io.heckel.ntfy.db.Database"


def schema(version):
    data = json.loads((SCHEMAS / f"{version}.json").read_text(encoding="utf-8"))["database"]
    if data["version"] != version:
        raise AssertionError(f"Неверная версия схемы {version}")
    return data


def quote(identifier):
    return '"' + identifier.replace('"', '""') + '"'


def create_database(version):
    db = sqlite3.connect(":memory:")
    db.execute("PRAGMA foreign_keys = ON")
    for entity in schema(version)["entities"]:
        table = entity["tableName"]
        db.execute(entity["createSql"].replace("${TABLE_NAME}", table))
        for index in entity.get("indices", []):
            db.execute(index["createSql"].replace("${TABLE_NAME}", table))
    return db


def migration_sql(start, end):
    # Извлекаем реальные литералы, а не поддерживаем вторую копию SQL.
    source = DATABASE.read_text(encoding="utf-8")
    pattern = rf"\bval MIGRATION_{start}_{end}\s*=\s*object\s*:\s*Migration\({start},\s*{end}\)\s*\{{(.*?)\n        \}}"
    matches = re.findall(pattern, source, re.S)
    if len(matches) != 1:
        raise AssertionError(f"Не найдено однозначное определение MIGRATION_{start}_{end}")
    body = matches[0]
    calls = re.findall(r'db\.execSQL\(\s*("(?:[^"\\]|\\.)*")\s*\)', body)
    if not calls or len(calls) != len(re.findall(r"db\.execSQL\s*\(", body)):
        raise AssertionError(f"Миграция {start}→{end}: поддерживаются только строковые SQL литералы")
    remainder = re.sub(r'db\.execSQL\(\s*"(?:[^"\\]|\\.)*"\s*\)', "", body)
    remainder = re.sub(r"override fun migrate\(db: SupportSQLiteDatabase\)\s*\{|[}\s]", "", remainder)
    if remainder:
        raise AssertionError(f"Миграция {start}→{end} содержит непроверенную логику: {remainder}")
    result = [json.loads(call) for call in calls]
    if any("$" in sql for sql in result):
        raise AssertionError("Интерполяция Kotlin в SQL требует отдельной обработки")
    return result


def migrate(db, start=18):
    with db:
        for version in range(start, 21):
            for sql in migration_sql(version, version + 1):
                db.execute(sql)


def insert_legacy(db, table, **overrides):
    entity = next(e for e in schema(18)["entities"] if e["tableName"] == table)
    values = {
        field["columnName"]: 0 if field["affinity"] == "INTEGER" else ""
        for field in entity["fields"] if field.get("notNull", False)
    }
    values.update(overrides)
    columns = ", ".join(map(quote, values))
    placeholders = ", ".join("?" for _ in values)
    db.execute(f"INSERT INTO {quote(table)} ({columns}) VALUES ({placeholders})", tuple(values.values()))


def table_shape(db, table):
    # Порядок физических столбцов не влияет на Room; позиции составного PK влияют.
    columns = sorted(row[1:] for row in db.execute(f"PRAGMA table_info({quote(table)})"))
    indices = []
    for row in db.execute(f"PRAGMA index_list({quote(table)})"):
        name, unique, origin, partial = row[1:]
        fields = tuple((r[2], r[3], r[4]) for r in db.execute(f"PRAGMA index_xinfo({quote(name)})") if r[5])
        indices.append((name if origin == "c" else origin, unique, partial, fields))
    foreign_keys = sorted(tuple(row[2:]) for row in db.execute(f"PRAGMA foreign_key_list({quote(table)})"))
    return columns, sorted(indices), foreign_keys


class MigrationTests(unittest.TestCase):
    def setUp(self):
        self.db = create_database(18)
        self.addCleanup(self.db.close)

    def assert_schema21(self):
        expected = create_database(21)
        self.addCleanup(expected.close)
        tables = lambda db: {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
        self.assertEqual(tables(expected), tables(self.db), "Набор таблиц отличается от схемы 21")
        for table in tables(expected):
            with self.subTest(table=table):
                self.assertEqual(table_shape(expected, table), table_shape(self.db, table), f"Структура таблицы {table} отличается от схемы 21")
        self.assertEqual([], self.db.execute("PRAGMA foreign_key_check").fetchall())
        self.assertEqual([("ok",)], self.db.execute("PRAGMA integrity_check").fetchall())

    def test_empty_database_matches_generated_schema21(self):
        migrate(self.db)
        self.assert_schema21()
        self.assertEqual([], self.db.execute("SELECT * FROM ServerProfile").fetchall())
        self.assertEqual([], self.db.execute("SELECT * FROM EventReceipt").fetchall())

    def seed(self):
        insert_legacy(self.db, "Subscription", id=1, baseUrl="https://shared.example", topic="first", lastNotificationId="last")
        insert_legacy(self.db, "Subscription", id=2, baseUrl="https://shared.example", topic="second")
        insert_legacy(self.db, "Subscription", id=3, baseUrl="", topic="empty")
        insert_legacy(self.db, "User", baseUrl="https://shared.example", username="alice", password="secret")
        insert_legacy(self.db, "User", baseUrl="https://user.example", username="bob", password="password")
        insert_legacy(self.db, "CustomHeader", baseUrl="https://header.example", name="X-Key", value="value")
        insert_legacy(self.db, "TrustedCertificate", baseUrl="https://trusted.example", pem="certificate")
        insert_legacy(self.db, "ClientCertificate", baseUrl="https://client.example", p12Base64="p12", password="secret")
        insert_legacy(self.db, "Log", id=42, message="Сохранённая запись")
        insert_legacy(self.db, "Notification", id="same", subscriptionId=1, sequenceId="sequence", message="Сообщение")
        insert_legacy(self.db, "Notification", id="same", subscriptionId=2, deleted=1)
        insert_legacy(self.db, "Notification", id="other", subscriptionId=1)

    def test_preserves_every_legacy_column_and_matches_schema(self):
        self.seed()
        snapshots = {}
        for entity in schema(18)["entities"]:
            table = entity["tableName"]
            columns = ", ".join(quote(f["columnName"]) for f in entity["fields"])
            query = f"SELECT {columns} FROM {quote(table)} ORDER BY rowid"
            snapshots[query] = self.db.execute(query).fetchall()
        migrate(self.db)
        for query, rows in snapshots.items():
            self.assertEqual(rows, self.db.execute(query).fetchall(), f"Изменены старые данные: {query}")
        self.assertEqual([("basic", None), ("basic", None)], self.db.execute("SELECT authType, token FROM User ORDER BY baseUrl").fetchall())
        self.assert_schema21()

    def test_profiles_include_all_five_sources_without_empty_or_duplicate_urls(self):
        self.seed()
        migrate(self.db)
        urls = sorted(f"https://{host}.example" for host in ("shared", "user", "header", "trusted", "client"))
        self.assertEqual([(url, None, url, 0) for url in urls], self.db.execute("SELECT * FROM ServerProfile ORDER BY canonicalBaseUrl").fetchall())
        self.assertEqual([(url, 0, url) for url in urls], self.db.execute("SELECT * FROM ServerEndpoint ORDER BY canonicalBaseUrl").fetchall())

    def test_defaults_work_for_new_rows_without_new_columns(self):
        migrate(self.db)
        self.db.execute("INSERT INTO User (baseUrl, username, password) VALUES ('https://new.example', 'alice', 'secret')")
        self.assertEqual(("basic", None), self.db.execute("SELECT authType, token FROM User").fetchone())
        self.db.execute("INSERT INTO ServerProfile (canonicalBaseUrl, publicBaseUrl) VALUES ('https://new.example', 'https://public.example')")
        self.assertEqual((None, 0), self.db.execute("SELECT displayName, configRevision FROM ServerProfile").fetchone())

    def test_endpoint_unique_url_position_and_foreign_key_constraints(self):
        migrate(self.db)
        self.db.executemany("INSERT INTO ServerProfile (canonicalBaseUrl, publicBaseUrl) VALUES (?, ?)", [("first", "first"), ("second", "second")])
        self.db.execute("INSERT INTO ServerEndpoint VALUES ('first', 0, 'https://endpoint.example')")
        for values in [("second", 0, "https://endpoint.example"), ("first", 0, "https://another.example"), ("missing", 0, "https://orphan.example")]:
            with self.subTest(values=values), self.assertRaises(sqlite3.IntegrityError):
                self.db.execute("INSERT INTO ServerEndpoint VALUES (?, ?, ?)", values)
        self.db.execute("INSERT INTO ServerEndpoint VALUES ('first', 1, 'https://backup.example')")
        self.db.execute("DELETE FROM ServerProfile WHERE canonicalBaseUrl = 'first'")
        self.assertEqual([], self.db.execute("SELECT * FROM ServerEndpoint").fetchall(), "Не сработало каскадное удаление")

    def test_receipts_preserve_deleted_notifications_and_scope_ids_by_subscription(self):
        self.seed()
        migrate(self.db)
        self.assertEqual([(1, "other"), (1, "same"), (2, "same")], self.db.execute("SELECT * FROM EventReceipt ORDER BY subscriptionId, eventId").fetchall())
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("INSERT INTO EventReceipt VALUES (1, 'same')")
        self.db.execute("DELETE FROM Notification")
        self.assertEqual(3, self.db.execute("SELECT COUNT(*) FROM EventReceipt").fetchone()[0])

    def test_upgrade_from_generated_schema20_preserves_token_and_profile_configuration(self):
        self.db.close()
        self.db = create_database(20)
        self.addCleanup(self.db.close)
        self.db.execute("INSERT INTO User VALUES ('canonical', '', '', 'token', 'tk_secret')")
        self.db.execute("INSERT INTO ServerProfile VALUES ('canonical', 'Имя', 'public', 7)")
        self.db.executemany("INSERT INTO ServerEndpoint VALUES ('canonical', ?, ?)", [(0, "primary"), (1, "backup")])
        migrate(self.db, start=20)
        self.assertEqual(("canonical", "", "", "token", "tk_secret"), self.db.execute("SELECT * FROM User").fetchone())
        self.assertEqual(("canonical", "Имя", "public", 7), self.db.execute("SELECT * FROM ServerProfile").fetchone())
        self.assertEqual([("canonical", 0, "primary"), ("canonical", 1, "backup")], self.db.execute("SELECT * FROM ServerEndpoint ORDER BY position").fetchall())
        self.assert_schema21()


if __name__ == "__main__":
    unittest.main(verbosity=2)
