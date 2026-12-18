"""Validated, isolated Qwen3-VL index; never opens the legacy Chroma stores."""
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import uuid

import numpy as np

try:
    from .qa import clean_context
except ImportError:
    from qa import clean_context

MODEL = "qwen3-vl-embedding-2b"
DIMENSION = 2048
PIPELINE = "qwen-vl-rgb-jpeg-v1"
ROOT_NAME = "gateway-" + MODEL
IDENTITY = {"model": MODEL, "dimension": DIMENSION, "pipeline": PIPELINE}
# Small catalogues must flush HNSW even below Chroma's default 1000-record threshold.
COLLECTION_METADATA = {**IDENTITY, "hnsw:space": "cosine", "hnsw:batch_size": 2,
                       "hnsw:sync_threshold": 2}
KINDS = ("images", "texts")


def json_bytes(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                      allow_nan=False).encode("utf-8")


def digest(value):
    return hashlib.sha256(json_bytes(value)).hexdigest()


def file_digest(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError("Expected a regular file: " + str(path))
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def read_json(path):
    if path.is_symlink():
        raise ValueError("Symlink is not allowed: " + str(path))
    with path.open(encoding="utf-8") as stream:
        return json.load(stream)


def atomic_json(path, value):
    if path.is_symlink() or path.parent.resolve() != path.parent:
        raise ValueError("Unsafe output path")
    temp = path.with_name("." + path.name + "." + uuid.uuid4().hex + ".tmp")
    try:
        with temp.open("xb") as stream:
            stream.write(json_bytes(value))
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(str(temp), str(path))
    finally:
        if temp.exists():
            temp.unlink()


def build_path(path):
    path = Path(os.path.abspath(str(path)))
    if (path.resolve() != path or path.is_symlink() or
            path.parent.name != ROOT_NAME or path.parent.parent.name != "vector_db" or
            not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,100}", path.name)):
        raise ValueError("Expected an isolated vector_db/" + ROOT_NAME + "/<build-id>")
    return path


def checked_vector(vector):
    try:
        with np.errstate(over="ignore", invalid="ignore"):
            array = np.asarray(vector, dtype=np.float32)
    except (TypeError, ValueError, OverflowError) as exc:
        raise ValueError("Invalid embedding") from exc
    if array.shape != (DIMENSION,) or not np.isfinite(array).all():
        raise ValueError("Embedding must contain 2048 finite values")
    norm = float(np.linalg.norm(array.astype(np.float64)))
    if abs(norm - 1.0) > 0.001:
        raise ValueError("Embedding must be normalized")
    return array.tolist()


def checkpoint_name(kind, record):
    return "checkpoints/" + kind + "-" + digest(record["embedding_id"]) + ".json"


def read_checkpoint(path, source_digest, kind, record):
    value = read_json(path)
    if (value.get("source_digest") != source_digest or value.get("collection") != kind or
            value.get("embedding_id") != record["embedding_id"]):
        raise ValueError("Checkpoint does not match this source/build")
    return checked_vector(value["vector"])


def vector_digest(pairs):
    h = hashlib.sha256()
    for embedding_id, vector in sorted(pairs):
        h.update(json_bytes(embedding_id))
        h.update(np.asarray(checked_vector(vector), dtype="<f4").tobytes())
    return h.hexdigest()


def check_identity(value):
    if any(value.get(key) != expected for key, expected in IDENTITY.items()):
        raise ValueError("Model/dimension/pipeline mismatch")


def open_collections(path, create=False):
    path = build_path(path)
    if not create and not (path / "chroma.sqlite3").is_file():
        raise ValueError("Missing built Chroma database")
    if (path / "chroma.sqlite3").is_symlink():
        raise ValueError("Unsafe Chroma database path")
    import chromadb
    from chromadb.config import Settings

    client = chromadb.PersistentClient(path=str(path), settings=Settings(anonymized_telemetry=False))
    try:
        names = {item if isinstance(item, str) else item.name for item in client.list_collections()}
        if names - set(KINDS) or (not create and names != set(KINDS)):
            raise ValueError("Unexpected Chroma collections")
        columns = {}
        for kind in KINDS:
            if kind not in names:
                column = client.create_collection(kind, metadata=dict(COLLECTION_METADATA),
                                                  embedding_function=None)
            else:
                column = client.get_collection(kind, embedding_function=None)
            metadata = column.metadata or {}
            if any(metadata.get(key) != value for key, value in COLLECTION_METADATA.items()):
                raise ValueError("Collection model/dimension/pipeline/cosine mismatch")
            columns[kind] = column
        return client, columns
    except BaseException:
        client.close()
        raise


def validate_collections(columns, snapshot, path=None):
    result = {}
    source_digest = digest(snapshot)
    for kind in KINDS:
        expected = {row["embedding_id"]: row for row in snapshot["records"][kind]}
        column = columns[kind]
        if not expected or column.count() != len(expected):
            raise ValueError("Vector count mismatch: " + kind)
        got = column.get(include=["embeddings", "documents", "metadatas"])
        ids = got["ids"]
        if len(ids) != len(expected) or set(ids) != set(expected):
            raise ValueError("Embedding IDs mismatch: " + kind)
        if any(got[key] is None or len(got[key]) != len(ids)
               for key in ("embeddings", "documents", "metadatas")):
            raise ValueError("Incomplete Chroma records")
        pairs = []
        for index, embedding_id in enumerate(ids):
            row = expected[embedding_id]
            if (got["documents"][index] != row["document"] or
                    digest(got["metadatas"][index]) != digest(row["metadata"])):
                raise ValueError("Document/metadata mismatch: " + kind)
            vector = checked_vector(got["embeddings"][index])
            if path is not None:
                expected_vector = read_checkpoint(path / checkpoint_name(kind, row), source_digest, kind, row)
                # Cosine HNSW re-normalizes float32; compare direction, then hash stored bits exactly.
                if not np.allclose(vector, expected_vector, rtol=0, atol=2e-7):
                    raise ValueError("Stored vector differs from gateway checkpoint: " + kind)
            pairs.append((embedding_id, vector))
        result[kind] = vector_digest(pairs)
    return result


def validate_build(path, require_ready=True):
    path = build_path(path)
    manifest = read_json(path / "manifest.json")
    check_identity(manifest)
    if manifest.get("format_version") != 1 or manifest.get("build_id") != path.name:
        raise ValueError("Manifest build identity mismatch")
    if require_ready:
        ready = read_json(path / "ready")
        if ready != {"build_id": path.name, "manifest_sha256": file_digest(path / "manifest.json")}:
            raise ValueError("Invalid ready marker")
    snapshot = read_json(path / "sources.json")
    check_identity(snapshot)
    source_digest = digest(snapshot)
    if manifest["digests"]["source"] != source_digest:
        raise ValueError("Source snapshot digest mismatch")
    expected_files = {"sources.json"}
    checkpoint_digests = {}
    for kind in KINDS:
        rows = snapshot["records"][kind]
        ids = [row["embedding_id"] for row in rows]
        if not rows or len(ids) != len(set(ids)) or manifest["counts"].get(kind) != len(rows):
            raise ValueError("Manifest record counts mismatch")
        if manifest["digests"]["records"][kind] != digest(rows):
            raise ValueError("Record digest mismatch")
        pairs = []
        for row in rows:
            name = checkpoint_name(kind, row)
            expected_files.add(name)
            checkpoint = path / name
            if checkpoint.resolve().parent != path / "checkpoints":
                raise ValueError("Unsafe checkpoint path")
            pairs.append((row["embedding_id"], read_checkpoint(checkpoint, source_digest, kind, row)))
        checkpoint_digests[kind] = vector_digest(pairs)
    if set(manifest["files"]) != expected_files:
        raise ValueError("Manifest file inventory mismatch")
    for name, expected_hash in manifest["files"].items():
        if file_digest(path / name) != expected_hash:
            raise ValueError("Build file digest mismatch: " + name)
    if (manifest.get("source_files") != snapshot["source_files"] or
            manifest["digests"]["checkpoints"] != checkpoint_digests):
        raise ValueError("Manifest embedding/source-file digests mismatch")
    client, columns = open_collections(path)
    try:
        if validate_collections(columns, snapshot, path) != manifest["digests"]["embeddings"]:
            raise ValueError("Stored vector digest mismatch")
        return client, columns, manifest
    except BaseException:
        client.close()
        raise


def activate_build(path):
    path = build_path(path)
    client, _, manifest = validate_build(path)
    with closing(client):
        atomic_json(path.parent / "active.json", {
            "build_id": path.name, **IDENTITY,
            "manifest_sha256": file_digest(path / "manifest.json"),
            "counts": manifest["counts"],
        })


class GatewayIndex:
    def __init__(self, path):
        self.path = build_path(path)
        self._client, columns, self.manifest = validate_build(self.path)
        self.img_col, self.txt_col = columns["images"], columns["texts"]

    def close(self):
        self._client.close()

    def artifact_names(self):
        images = self.img_col.get(include=["metadatas"])["metadatas"]
        texts = self.txt_col.get(include=["metadatas"])["metadatas"]
        in_images = {meta["artifact_name"] for meta in images}
        in_texts = {meta["name"] for meta in texts}
        return [{"name": name, "has_image": name in in_images, "has_text": name in in_texts}
                for name in sorted(in_texts | in_images)]

    def retrieve(self, artifact, question, embed_text):
        if artifact:
            got = self.txt_col.get(where={"name": artifact}, include=["documents", "metadatas"])
            pairs = sorted(zip(got["metadatas"], got["documents"]),
                           key=lambda pair: pair[0].get("chunk_idx") or 0)
            context = clean_context([doc for _, doc in pairs])
            if not context or len(context) <= 900 or not question or len(pairs) <= 1:
                return context[:900]
            hits = self.txt_col.query(
                query_embeddings=[checked_vector(embed_text(f"{artifact} {question}"))],
                n_results=min(2, len(pairs)), where={"name": artifact}, include=["documents"])
            first = pairs[0][1]
            chunks = [first] + [doc for doc in hits["documents"][0] if doc != first]
            return clean_context(chunks)[:900]
        if not question or not self.txt_col.count():
            return ""
        hits = self.txt_col.query(query_embeddings=[checked_vector(embed_text(question))],
                                  n_results=min(3, self.txt_col.count()), include=["documents"])
        return clean_context(hits["documents"][0])[:900]

    def recognize_embedding(self, vector):
        """Return the highest per-artifact cosine similarity, NOT a probability."""
        vector = checked_vector(vector)
        count = self.img_col.count()
        if not count:
            return None, 0.0
        hits = self.img_col.query(query_embeddings=[vector], n_results=count,
                                  include=["metadatas", "distances"])
        scores = {}
        for meta, distance in zip(hits["metadatas"][0], hits["distances"][0]):
            if not np.isfinite(distance):
                raise ValueError("Non-finite cosine distance")
            name = meta["artifact_name"]
            score = max(-1.0, min(1.0, 1.0 - float(distance)))
            scores[name] = max(scores.get(name, -float("inf")), score)
        if not scores:
            return None, 0.0
        best = max(sorted(scores), key=scores.get)
        return best, scores[best]
