"""Offline unittest fixtures and fake gateway; scratch writes stay under an isolated temp gateway root."""
import contextlib
import io
import logging
import os
from pathlib import Path
import socket
import sqlite3
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True
SCRIPTS = Path(__file__).resolve().parent
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))
import rebuild_gateway_index as builder
import gateway_index as index
from PIL import Image

NAME = "竹雕獸面紋貫耳壺"
ALIAS = "竹雕獸面紋貫耳壺证明"
TEST_ROOT = Path(tempfile.gettempdir()).resolve() / "MuseumGlasses-gateway-tests" / "vector_db" / index.ROOT_NAME


@contextlib.contextmanager
def connect(database):
    # sqlite3's own context manager commits but leaves the file locked on Windows.
    with contextlib.closing(sqlite3.connect(database)) as con, con:
        yield con


def unit(coordinate=0):
    vector = [0.0] * index.DIMENSION
    vector[coordinate] = 1.0
    return vector


class FakeGateway:
    embedding_model = index.MODEL

    def __init__(self, fail_at=None):
        self.calls = []
        self.fail_at = fail_at

    def record(self, kind, data):
        self.calls.append((kind, data))
        if len(self.calls) == self.fail_at:
            raise RuntimeError("FAKE_SENSITIVE_PAYLOAD_DO_NOT_PRINT")

    def embed_text(self, text):
        self.record("texts", text)
        return unit()

    def embed_image(self, image):
        if image.mode != "RGB":
            raise AssertionError("Expected RGB JPEG preprocessing")
        pixel = image.getpixel((0, 0))[0]
        self.record("images", pixel)
        return unit(0 if pixel < 50 else 1)


class GatewayIndexTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        TEST_ROOT.mkdir(parents=True, exist_ok=True)
        cls.network_guard = patch.object(socket.socket, "connect", side_effect=AssertionError("Network forbidden"))
        cls.network_guard.start()
        cls.connection_guard = patch("socket.create_connection", side_effect=AssertionError("Network forbidden"))
        cls.connection_guard.start()
        cls.dns_guard = patch("socket.getaddrinfo", side_effect=AssertionError("DNS forbidden"))
        cls.dns_guard.start()
        logging.getLogger("chromadb.telemetry.product.posthog").setLevel(logging.CRITICAL)

    @classmethod
    def tearDownClass(cls):
        cls.dns_guard.stop()
        cls.connection_guard.stop()
        cls.network_guard.stop()

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="offline-test-", dir=str(TEST_ROOT))
        self.base = Path(self.temp.name)
        self.root = self.base / "vector_db" / index.ROOT_NAME
        self.output = io.StringIO()
        self.out_guard = contextlib.redirect_stdout(self.output)
        self.err_guard = contextlib.redirect_stderr(self.output)
        self.out_guard.__enter__()
        self.err_guard.__enter__()
        self.make_sources()

    def tearDown(self):
        try:
            self.doCleanups()
            self.temp.cleanup()
        finally:
            self.err_guard.__exit__(None, None, None)
            self.out_guard.__exit__(None, None, None)

    def load_index(self, path):
        loaded = index.GatewayIndex(path)
        self.addCleanup(loaded.close)
        return loaded

    def database(self, kind):
        return self.base / "vector_db" / ("images" if kind == "images" else "sculptures") / "chroma.sqlite3"

    def create_legacy(self, kind, records):
        database = self.database(kind)
        database.parent.mkdir(parents=True)
        collection = "artifact_images" if kind == "images" else "npm_sculptures"
        with connect(str(database)) as con:
            con.executescript("""
                CREATE TABLE collections (id TEXT PRIMARY KEY, name TEXT NOT NULL);
                CREATE TABLE segments (id TEXT PRIMARY KEY, collection TEXT, scope TEXT);
                CREATE TABLE embeddings (id INTEGER PRIMARY KEY, segment_id TEXT, embedding_id TEXT);
                CREATE TABLE embedding_metadata (id INTEGER, key TEXT, string_value TEXT,
                    int_value INTEGER, float_value REAL, bool_value INTEGER, PRIMARY KEY(id,key));
                INSERT INTO collections VALUES ('other','unrelated');
                INSERT INTO segments VALUES ('other-meta','other','METADATA');
                INSERT INTO embeddings VALUES (999,'other-meta','must-not-copy');
                INSERT INTO embedding_metadata VALUES (999,'chroma:document','wrong collection',NULL,NULL,NULL);
            """)
            con.execute("INSERT INTO collections VALUES ('wanted',?)", (collection,))
            con.execute("INSERT INTO segments VALUES ('metadata','wanted','METADATA')")
            con.execute("INSERT INTO segments VALUES ('vector','wanted','VECTOR')")
            con.execute("INSERT INTO embeddings VALUES (998,'vector','must-not-copy-vector')")
            for internal_id, record in enumerate(records, 1):
                con.execute("INSERT INTO embeddings VALUES (?,'metadata',?)", (internal_id, record[0]))
                for key, value in {**record[2], "chroma:document": record[1]}.items():
                    values = [None] * 4
                    position = 3 if isinstance(value, bool) else 1 if isinstance(value, int) else 2 if isinstance(value, float) else 0
                    values[position] = value
                    con.execute("INSERT INTO embedding_metadata VALUES (?,?,?,?,?,?)", (internal_id, key, *values))

    def make_sources(self):
        images = self.base / "knowledge_base" / "images"
        images.mkdir(parents=True)
        image_records = []
        for number, name in enumerate((ALIAS, "展品乙", "展品乙")):
            filename = "image-%d.png" % number
            with Image.new("L", (8, 8), color=10 + number * 90) as picture:
                picture.save(images / filename)
            image_records.append(("img-%d" % number, name,
                                  {"artifact_name": name, "filename": filename, "angle": "front"}))
        self.create_legacy("images", image_records)
        self.create_legacy("texts", [
            ("txt-a", "[name]" + NAME + "\n[era]西元十八世紀\n[id]hidden-id\n[src]https://example.invalid\n[desc]精美雕刻。",
             {"name": NAME, "chunk_idx": 0, "flag": True, "rating": 1.5}),
            ("txt-a2", "[desc]有两个贯耳。", {"name": NAME, "chunk_idx": 1}),
            ("txt-b", "[name]展品乙\n[desc]另一件展品。", {"name": "展品乙", "chunk_idx": 0}),
            ("txt-c", "[name]仅有文本\n[desc]没有配图。", {"name": "仅有文本", "chunk_idx": 0}),
        ])

    def build(self, gateway=None, **kwargs):
        gateway = gateway or FakeGateway()
        return builder.build(self.base, client_factory=lambda: gateway, **kwargs)

    def failed_build_id(self):
        return next(path.name for path in self.root.iterdir() if path.is_dir())

    def update_metadata(self, kind, internal_id, key, value):
        with connect(str(self.database(kind))) as con:
            con.execute("UPDATE embedding_metadata SET string_value=? WHERE id=? AND key=?", (value, internal_id, key))

    def test_readonly_schema_collection_filter_and_preservation(self):
        before = {kind: index.file_digest(self.database(kind)) for kind in index.KINDS}
        rows = builder.read_legacy(self.database("texts"), "npm_sculptures")
        self.assertEqual(len(rows), 4)
        self.assertEqual(rows[0]["metadata"]["flag"], True)
        self.assertEqual(rows[0]["metadata"]["rating"], 1.5)
        snapshot = builder.collect_sources(self.base)
        self.assertEqual(snapshot["records"]["images"][0]["document"], ALIAS)
        self.assertEqual(snapshot["records"]["images"][0]["metadata"]["artifact_name"], NAME)
        self.assertEqual(snapshot["records"]["images"][0]["metadata"]["source_artifact_name"], ALIAS)
        self.assertEqual(before, {kind: index.file_digest(self.database(kind)) for kind in index.KINDS})
        self.assertIn("alias:", self.output.getvalue())

    def test_legacy_uri_is_readonly(self):
        original = sqlite3.connect
        seen = []

        def connect(database_uri, **kwargs):
            seen.append(database_uri)
            connection = original(database_uri, **kwargs)
            with self.assertRaises(sqlite3.OperationalError):
                connection.execute("CREATE TABLE forbidden (id INTEGER)")
            return connection

        with patch.object(builder.sqlite3, "connect", side_effect=connect):
            builder.read_legacy(self.database("images"), "artifact_images")
        self.assertTrue(seen[0].endswith("?mode=ro"))

    def test_unsupported_schema_fails(self):
        with connect(str(self.database("images"))) as con:
            con.execute("ALTER TABLE embeddings RENAME TO broken")
        with self.assertRaises(builder.SourceError):
            builder.collect_sources(self.base)

    def test_missing_image_document_or_name_fails_before_gateway(self):
        for key, value in (("artifact_name", "unknown"), ("filename", "missing.png")):
            with self.subTest(key=key):
                original = ALIAS if key == "artifact_name" else "image-0.png"
                self.update_metadata("images", 1, key, value)
                factory = unittest.mock.Mock()
                with self.assertRaises(builder.SourceError):
                    builder.build(self.base, client_factory=factory)
                factory.assert_not_called()
                self.update_metadata("images", 1, key, original)
        self.update_metadata("texts", 1, "chroma:document", "")
        with self.assertRaises(builder.SourceError):
            builder.collect_sources(self.base)
        self.assertFalse(self.root.exists())

    def test_alias_requires_existing_target(self):
        with connect(str(self.database("texts"))) as con:
            con.execute("UPDATE embedding_metadata SET string_value='different' WHERE key='name' AND string_value=?", (NAME,))
        with self.assertRaises(builder.SourceError):
            builder.collect_sources(self.base)

    def test_dense_vectors_allow_chroma_rounding_but_not_post_build_changes(self):
        array = index.np.random.default_rng(42).normal(size=index.DIMENSION)
        vector = (array / index.np.linalg.norm(array)).tolist()
        gateway = FakeGateway()
        with patch.object(gateway, 'embed_text', return_value=vector), \
                patch.object(gateway, 'embed_image', return_value=vector):
            loaded = self.load_index(self.build(gateway))
        self.assertIn('checkpoints', loaded.manifest['digests'])
        changed = list(vector)
        changed[0] += 1e-7
        loaded.img_col.update(ids=['img-0'], embeddings=[changed])
        with self.assertRaises(ValueError):
            index.GatewayIndex(loaded.path)

    def test_source_preparation_preserves_exif_for_shared_encoder(self):
        data = io.BytesIO()
        with Image.new('RGB', (800, 200)) as source:
            source.getexif()[274] = 6
            source.save(data, format='JPEG', exif=source.getexif())
        with builder.prepare_image(data.getvalue()) as prepared:
            self.assertEqual(prepared.mode, 'RGB')
            self.assertEqual(prepared.getexif()[274], 6)
        self.assertEqual(builder.PREPROCESSING['thumbnail'], [512, 512])
        self.assertTrue(builder.PREPROCESSING['exif_transpose'])
        self.assertEqual(builder.PREPROCESSING['jpeg_quality'], 90)

    def test_declared_image_only_artifact_is_kept_without_borrowed_text(self):
        self.update_metadata("images", 3, "artifact_name", "銅貫耳瓶")
        loaded = self.load_index(self.build())
        self.assertEqual(loaded.manifest["counts"], {"images": 3, "texts": 4})
        snapshot = index.read_json(loaded.path / "sources.json")
        self.assertEqual(snapshot["image_only_names"], ["銅貫耳瓶"])
        self.assertIn({"name": "銅貫耳瓶", "has_image": True, "has_text": False}, loaded.artifact_names())
        callback = unittest.mock.Mock(side_effect=AssertionError("Must not search other artifacts"))
        self.assertEqual(loaded.retrieve("銅貫耳瓶", "介绍", callback), "")
        callback.assert_not_called()

    def test_image_paths_cannot_escape_or_read_captures(self):
        for filename in ("../image.png", "../../captures/a.png", "D:\\outside.png", "/outside.png", "captures/a.png", "pulled/a.png"):
            with self.subTest(filename=filename), self.assertRaises(builder.SourceError):
                builder.image_path(self.base, filename)

    def test_complete_build_ready_manifest_and_explicit_activation(self):
        before = {kind: index.file_digest(self.database(kind)) for kind in index.KINDS}
        gateway = FakeGateway()
        path = self.build(gateway)
        self.assertEqual(len(gateway.calls), 7)
        self.assertFalse((self.root / "active.json").exists())
        loaded = self.load_index(path)
        self.assertEqual(loaded.manifest["counts"], {"images": 3, "texts": 4})
        self.assertEqual(loaded.img_col.metadata, index.COLLECTION_METADATA)
        self.assertEqual(loaded.img_col.get(ids=["img-0"])["documents"], [ALIAS])
        self.assertEqual(loaded.artifact_names(), [
            {"name": name, "has_image": name != "仅有文本", "has_text": True}
            for name in sorted((NAME, "展品乙", "仅有文本"))])
        factory = unittest.mock.Mock(side_effect=AssertionError("No gateway needed"))
        builder.build(self.base, resume=path.name, activate=True, client_factory=factory)
        factory.assert_not_called()
        self.assertEqual(index.read_json(self.root / "active.json")["build_id"], path.name)
        self.assertEqual(before, {kind: index.file_digest(self.database(kind)) for kind in index.KINDS})

    def test_failure_resume_reuses_each_checkpoint(self):
        gateway = FakeGateway(fail_at=3)
        with self.assertRaises(RuntimeError):
            self.build(gateway)
        build_id = self.failed_build_id()
        path = self.root / build_id
        self.assertEqual(len(list((path / "checkpoints").glob("*.json"))), 2)
        self.assertFalse((path / "ready").exists())
        resumed = FakeGateway()
        self.build(resumed, resume=build_id)
        self.assertEqual(len(resumed.calls), 5)
        self.load_index(path)

    def test_checkpoint_precedes_chroma_write(self):
        original = builder.open_collections

        class BrokenWrite:
            def upsert(self, **kwargs):
                raise RuntimeError("simulated local write failure")

        def opened(*args, **kwargs):
            client, columns = original(*args, **kwargs)
            columns["images"] = BrokenWrite()
            return client, columns

        first = FakeGateway()
        with patch.object(builder, "open_collections", side_effect=opened), self.assertRaises(RuntimeError):
            self.build(first)
        self.assertEqual(len(first.calls), 1)
        second = FakeGateway()
        self.build(second, resume=self.failed_build_id())
        self.assertEqual(len(second.calls), 6)

    def test_full_replay_after_checkpoints_and_cold_reopens(self):
        from chromadb.api.client import SharedSystemClient
        from chromadb.api.models.Collection import Collection

        snapshot = builder.collect_sources(self.base)
        source_digest = index.digest(snapshot)
        expected_writes = [(kind, [row["embedding_id"]]) for kind in index.KINDS
                           for row in snapshot["records"][kind]]
        expected_writes += [(kind, [row["embedding_id"] for row in snapshot["records"][kind]])
                            for kind in index.KINDS]
        writes, clients = [], []
        original = builder.open_collections

        def opened(path, **kwargs):
            client, columns = original(path, **kwargs)
            self.addCleanup(client.close)
            clients.append(client)
            for kind, column in list(columns.items()):
                def upsert(kind=kind, column=column, **values):
                    self.assertFalse((path / "manifest.json").exists())
                    self.assertFalse((path / "ready").exists())
                    rows = [row for row in snapshot["records"][kind]
                            if row["embedding_id"] in values["ids"]]
                    vectors = [index.read_checkpoint(path / index.checkpoint_name(kind, row),
                                                     source_digest, kind, row) for row in rows]
                    self.assertEqual(values, {
                        "ids": [row["embedding_id"] for row in rows], "embeddings": vectors,
                        "documents": [row["document"] for row in rows],
                        "metadatas": [row["metadata"] for row in rows]})
                    if len(rows) > 1:
                        self.assertEqual(len(list((path / "checkpoints").glob("*.json"))), 7)
                        self.assertEqual(checkpoints.call_args_list[-len(rows):], [
                            unittest.mock.call(path / index.checkpoint_name(kind, row),
                                               source_digest, kind, row) for row in rows])
                    writes.append((kind, values["ids"]))
                    self.assertEqual(writes, expected_writes[:len(writes)])
                    return column.upsert(**values)
                columns[kind] = unittest.mock.Mock(wraps=column)
                columns[kind].upsert.side_effect = upsert
            return client, columns

        def validate(*args, **kwargs):
            self.assertEqual(writes, expected_writes)
            return index.validate_collections(*args, **kwargs)

        with patch.object(builder, "open_collections", side_effect=opened), \
                patch.object(builder, "read_checkpoint", wraps=index.read_checkpoint) as checkpoints, \
                patch.object(builder, "validate_collections", side_effect=validate):
            path = self.build()
        self.assertEqual(writes, expected_writes)
        self.assertTrue(all(client._closed for client in clients))
        before = {item: index.file_digest(item) for item in path.rglob("*")
                  if item.is_file() and (item.suffix == ".json" or item.name == "ready")}
        factory = unittest.mock.Mock(side_effect=AssertionError("No gateway needed"))
        with patch.object(Collection, "upsert", side_effect=AssertionError("Validation must not repair")):
            for number in range(50):
                with self.subTest(reopen=number):
                    self.assertNotIn(str(path), SharedSystemClient._identifier_to_system)
                    with contextlib.closing(index.GatewayIndex(path)) as loaded:
                        self.assertEqual(loaded.manifest["counts"], {"images": 3, "texts": 4})
                        self.assertEqual(len(loaded.img_col.get(include=["embeddings"])["ids"]), 3)
                        self.assertEqual(len(loaded.txt_col.get(include=["embeddings"])["ids"]), 4)
                        self.assertEqual(loaded.img_col.get(ids=["img-2"], include=["embeddings"])["ids"], ["img-2"])
                        self.assertEqual(loaded.recognize_embedding(unit(1))[0], "展品乙")
                    self.assertNotIn(str(path), SharedSystemClient._identifier_to_system)
            builder.build(self.base, resume=path.name, activate=True, client_factory=factory)
        factory.assert_not_called()
        self.assertEqual(before, {item: index.file_digest(item) for item in before})
        self.assertNotIn(str(path), SharedSystemClient._identifier_to_system)

    def test_checkpoint_only_resume_still_replays_without_gateway(self):
        from chromadb.api.models.Collection import Collection

        original = Collection.upsert
        writes = []

        def upsert(column, **kwargs):
            writes.append((column.name, kwargs["ids"]))
            if len(writes) == 8:
                raise RuntimeError("simulated full replay failure")
            return original(column, **kwargs)

        with patch.object(Collection, "upsert", autospec=True, side_effect=upsert), self.assertRaises(RuntimeError):
            self.build()
        path = self.root / self.failed_build_id()
        self.assertEqual(len(list((path / "checkpoints").glob("*.json"))), 7)
        self.assertFalse((path / "ready").exists())
        factory = unittest.mock.Mock(side_effect=AssertionError("All checkpoints are cached"))
        with patch.object(Collection, "upsert", autospec=True, side_effect=upsert):
            builder.build(self.base, resume=path.name, client_factory=factory)
        factory.assert_not_called()
        self.assertEqual(writes[-2:], [("images", ["img-0", "img-1", "img-2"]),
                                      ("texts", ["txt-a", "txt-a2", "txt-b", "txt-c"])])
        self.load_index(path)

    def test_client_close_ownership_on_success_and_failure(self):
        import chromadb

        original = chromadb.PersistentClient
        clients = []

        def persistent(*args, **kwargs):
            client = original(*args, **kwargs)
            self.addCleanup(client.close)
            clients.append(client)
            return client

        with patch.object(chromadb, "PersistentClient", side_effect=persistent):
            with self.assertRaises(RuntimeError):
                self.build(FakeGateway(fail_at=1))
            self.assertTrue(all(client._closed for client in clients))
            path = self.build(activate=True)
            self.assertTrue(all(client._closed for client in clients))
            client, _, _ = index.validate_build(path)
            self.assertFalse(client._closed)
            client.close()
            loaded = self.load_index(path)
            loaded.close()
            loaded.close()
            self.assertTrue(all(client._closed for client in clients))
            builder.build(self.base, resume=path.name, client_factory=unittest.mock.Mock())
            self.assertTrue(all(client._closed for client in clients))
            with patch.object(index, "atomic_json", side_effect=OSError("simulated active write failure")), \
                    self.assertRaises(OSError):
                index.activate_build(path)
            self.assertTrue(all(client._closed for client in clients))
            with patch.object(index, "validate_collections", side_effect=RuntimeError("simulated validation failure")), \
                    self.assertRaises(RuntimeError):
                index.validate_build(path)
            self.assertTrue(all(client._closed for client in clients))
            with patch.object(index, "validate_collections", return_value={}), self.assertRaises(ValueError):
                index.validate_build(path)
            self.assertTrue(all(client._closed for client in clients))
            loaded = self.load_index(path)
            loaded.img_col.modify(metadata={**index.IDENTITY, "dimension": 768})
            with self.assertRaises(ValueError):
                index.open_collections(path)
            self.assertTrue(clients[-1]._closed)
            self.assertFalse(loaded._client._closed)
            self.assertEqual(loaded.txt_col.count(), 4)
            loaded.close()
            self.assertTrue(all(client._closed for client in clients))

    def test_resume_rejects_source_image_model_and_preprocessing_changes(self):
        with self.assertRaises(RuntimeError):
            self.build(FakeGateway(fail_at=2))
        build_id = self.failed_build_id()
        factory = unittest.mock.Mock(side_effect=AssertionError("Must not call gateway"))
        image = self.base / "knowledge_base" / "images" / "image-0.png"
        original = image.read_bytes()
        image.write_bytes(original + b"changed")
        with self.assertRaises(ValueError):
            builder.build(self.base, resume=build_id, client_factory=factory)
        image.write_bytes(original)
        self.update_metadata("texts", 1, "chroma:document", "changed")
        with self.assertRaises(ValueError):
            builder.build(self.base, resume=build_id, client_factory=factory)
        # Restore using the persisted source snapshot, then change preprocessing/model summaries.
        snapshot = index.read_json(self.root / build_id / "sources.json")
        self.update_metadata("texts", 1, "chroma:document", snapshot["sources"]["texts"][0]["document"])
        with patch.dict(builder.PREPROCESSING, {"version": 2}), self.assertRaises(ValueError):
            builder.build(self.base, resume=build_id, client_factory=factory)
        with patch.dict(builder.IDENTITY, {"model": "other-model"}), self.assertRaises(ValueError):
            builder.build(self.base, resume=build_id, client_factory=factory)
        factory.assert_not_called()

    def test_failed_build_and_invalid_activation_preserve_previous_active(self):
        good = self.build(activate=True)
        before = (self.root / "active.json").read_bytes()
        with self.assertRaises(RuntimeError):
            self.build(FakeGateway(fail_at=2), activate=True)
        self.assertEqual(before, (self.root / "active.json").read_bytes())
        loaded = self.load_index(good)
        loaded.img_col.delete(ids=["img-0"])
        with self.assertRaises(ValueError):
            index.activate_build(good)
        self.assertEqual(before, (self.root / "active.json").read_bytes())

    def test_loader_rejects_unready_wrong_metadata_and_legacy_paths(self):
        path = self.build()
        marker = (path / "ready").read_bytes()
        (path / "ready").unlink()
        with patch.object(index, "open_collections", side_effect=AssertionError("Must not open")):
            with self.assertRaises(FileNotFoundError):
                index.GatewayIndex(path)
            with self.assertRaises(ValueError):
                index.GatewayIndex(self.database("images").parent)
        (path / "ready").write_bytes(marker)
        loaded = self.load_index(path)
        loaded.img_col.modify(metadata={**index.IDENTITY, "dimension": 768})
        with self.assertRaises(ValueError):
            index.GatewayIndex(path)

    def test_loader_checks_all_vectors_documents_and_checkpoint_digests(self):
        path = self.build()
        loaded = self.load_index(path)
        loaded.img_col.update(ids=["img-0"], embeddings=[unit(2)])
        with self.assertRaises(ValueError):
            index.GatewayIndex(path)
        loaded.img_col.update(ids=["img-0"], embeddings=[unit()], documents=["changed"])
        with self.assertRaises(ValueError):
            index.GatewayIndex(path)
        loaded.img_col.update(ids=["img-0"], embeddings=[unit()], documents=[ALIAS])
        checkpoint = next((path / "checkpoints").glob("*.json"))
        checkpoint.write_bytes(checkpoint.read_bytes() + b" ")
        with self.assertRaises(ValueError):
            index.GatewayIndex(path)

    def test_invalid_vectors_and_client_model_never_ready(self):
        for vector in ([1.0] * 768, [float("nan")] * 2048, [float("inf")] * 2048, [0.0] * 2048, [1.0] * 2048):
            with self.subTest(length=len(vector)), self.assertRaises(ValueError):
                index.checked_vector(vector)
        gateway = FakeGateway()
        gateway.embedding_model = "clip"
        with self.assertRaises(ValueError):
            self.build(gateway)
        self.assertEqual(gateway.calls, [])
        self.assertFalse((self.root / self.failed_build_id() / "ready").exists())

    def test_exact_retrieval_cleans_and_avoids_unnecessary_embedding(self):
        loaded = self.load_index(self.build())
        callback = unittest.mock.Mock(side_effect=AssertionError("Embedding not needed"))
        context = loaded.retrieve(NAME, "介绍", callback)
        self.assertIn("名称：", context)
        self.assertNotIn("[", context)
        self.assertNotIn("https://", context)
        self.assertNotIn("hidden-id", context)
        self.assertEqual(loaded.retrieve("unknown", "介绍", callback), "")
        self.assertEqual(loaded.retrieve(None, None, callback), "")
        callback.assert_not_called()
        result = loaded.recognize_embedding(unit())
        self.assertEqual(result[0], NAME)
        self.assertAlmostEqual(result[1], 1.0, places=5)

    def test_long_retrieval_filters_name_and_limits_900(self):
        self.update_metadata("texts", 1, "chroma:document", "[name]" + NAME + "\n[desc]" + "甲" * 600)
        self.update_metadata("texts", 2, "chroma:document", "[desc]" + "乙" * 600)
        loaded = self.load_index(self.build())
        callback = unittest.mock.Mock(return_value=unit())
        result = loaded.retrieve(NAME, "细节", callback)
        self.assertEqual(len(result), 900)
        callback.assert_called_once_with(NAME + " 细节")
        self.assertNotIn("展品乙", result)
        callback.reset_mock()
        self.assertEqual(len(loaded.retrieve(NAME, "", callback)), 900)
        callback.assert_not_called()
        self.assertTrue(loaded.retrieve(None, "雕刻", callback))
        callback.assert_called_once_with("雕刻")

    def test_recognition_uses_max_not_votes_and_allows_negative_scores(self):
        loaded = object.__new__(index.GatewayIndex)
        loaded.img_col = unittest.mock.Mock()
        loaded.img_col.count.return_value = 4
        loaded.img_col.query.return_value = {
            "metadatas": [[{"artifact_name": name} for name in ("A", "B", "B", "B")]],
            "distances": [[1.1, 1.2, 1.3, 1.4]],
        }
        name, score = loaded.recognize_embedding(unit())
        self.assertEqual(name, "A")
        self.assertAlmostEqual(score, -0.1)

    def test_activation_checks_last_stored_vector_dimension_and_finiteness(self):
        path = self.build(activate=True)
        loaded = self.load_index(path)
        before = (self.root / "active.json").read_bytes()
        for invalid in ([1.0] * 768, [float("nan")] * 2048, [float("inf")] * 2048):
            got = loaded.img_col.get(include=["embeddings", "documents", "metadatas"])
            got["embeddings"] = list(got["embeddings"])
            got["embeddings"][-1] = invalid
            column = unittest.mock.Mock()
            column.count.return_value = len(got["ids"])
            column.get.return_value = got
            columns = {"images": column, "texts": loaded.txt_col}
            # The columns are borrowed; only the fake returned client is owned by validation.
            client = unittest.mock.Mock()
            with patch.object(index, "open_collections", return_value=(client, columns)):
                with self.assertRaises(ValueError):
                    index.activate_build(path)
            client.close.assert_called_once_with()
            self.assertEqual(loaded.img_col.count(), 3)
            self.assertEqual(before, (self.root / "active.json").read_bytes())

    def test_corrupt_checkpoint_stops_resume_without_gateway(self):
        with self.assertRaises(RuntimeError):
            self.build(FakeGateway(fail_at=2))
        build_id = self.failed_build_id()
        checkpoint = next((self.root / build_id / "checkpoints").glob("*.json"))
        value = index.read_json(checkpoint)
        value["source_digest"] = "wrong-source"
        index.atomic_json(checkpoint, value)
        factory = unittest.mock.Mock(side_effect=AssertionError("Must not call gateway"))
        with self.assertRaises(ValueError):
            builder.build(self.base, resume=build_id, client_factory=factory)
        factory.assert_not_called()

    def test_manifest_identity_rejected_before_opening_chroma(self):
        path = self.build()
        original = index.read_json(path / "manifest.json")
        for key, wrong in (("model", "clip"), ("dimension", 1024), ("pipeline", "other-pipeline")):
            manifest = {**original, key: wrong}
            index.atomic_json(path / "manifest.json", manifest)
            index.atomic_json(path / "ready", {
                "build_id": path.name, "manifest_sha256": index.file_digest(path / "manifest.json")})
            with patch.object(index, "open_collections", side_effect=AssertionError("Must not open")):
                with self.assertRaises(ValueError):
                    index.GatewayIndex(path)

    def test_gateway_factory_uses_from_env_without_loading_real_client(self):
        module = unittest.mock.Mock()
        with patch.dict(sys.modules, {"gateway_client": module}):
            result = builder.gateway_client()
        self.assertIs(result, module.GatewayClient.from_env.return_value)
        module.GatewayClient.from_env.assert_called_once_with()
        self.assertNotIn("config", sys.modules)
        self.assertNotIn("engine", sys.modules)

    def test_cli_client_error_nonzero_and_redacted(self):
        with patch.object(builder, "gateway_client", return_value=FakeGateway(fail_at=1)):
            result = builder.main(["--base", str(self.base), "--activate"])
        self.assertEqual(result, 1)
        self.assertNotIn("FAKE_SENSITIVE_PAYLOAD", self.output.getvalue())
        self.assertFalse((self.root / "active.json").exists())

    def test_atomic_active_replace_failure_keeps_previous_pointer(self):
        path = self.build(activate=True)
        before = (self.root / "active.json").read_bytes()
        original = os.replace

        def replace(source, destination):
            if Path(destination).name == "active.json":
                raise OSError("simulated replace failure")
            return original(source, destination)

        with patch.object(index.os, "replace", side_effect=replace), self.assertRaises(OSError):
            index.activate_build(path)
        self.assertEqual(before, (self.root / "active.json").read_bytes())


if __name__ == "__main__":
    unittest.main()
