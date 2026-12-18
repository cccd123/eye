"""Rebuild an isolated gateway index from read-only legacy SQLite records."""
import argparse
from contextlib import closing, contextmanager
from datetime import datetime, timezone
import hashlib
import io
import math
import os
from pathlib import Path, PureWindowsPath
import sqlite3
import sys
import uuid

sys.dont_write_bytecode = True
from PIL import Image, __version__ as PIL_VERSION

SERVER = Path(__file__).resolve().parents[1] / "server"
if str(SERVER) not in sys.path:
    sys.path.insert(0, str(SERVER))
from gateway_index import (IDENTITY, KINDS, MODEL, ROOT_NAME, activate_build, atomic_json,
                           build_path, checked_vector, checkpoint_name, digest, file_digest,
                           open_collections, read_checkpoint, read_json, validate_build,
                           validate_collections, vector_digest)

ALIASES = {"竹雕獸面紋貫耳壺证明": "竹雕獸面紋貫耳壺"}
IMAGE_ONLY_NAMES = {"銅貫耳瓶"}
PREPROCESSING = {
    "version": 1, "pillow": PIL_VERSION, "image_mode": "RGB", "image_format": "JPEG",
    "image_encoder": "GatewayClient.embed_image (shared with online queries)",
    "exif_transpose": True, "thumbnail": [512, 512], "jpeg_quality": 90, "frame": 0,
    "text_input": "original document; no prefix or cleaning",
    "vector_storage": "normalized little-endian float32",
}


class SourceError(ValueError):
    pass


def read_legacy(database, collection):
    database = Path(database).absolute()
    if not database.is_file() or database.is_symlink():
        raise SourceError("Missing/unsafe legacy database: " + str(database))
    connection = sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)
    try:
        connection.execute("PRAGMA query_only=ON")
        connection.execute("BEGIN")
        required = {
            "collections": {"id", "name"}, "segments": {"id", "collection", "scope"},
            "embeddings": {"id", "segment_id", "embedding_id"},
            "embedding_metadata": {"id", "key", "string_value", "int_value", "float_value"},
        }
        schema = {}
        for table, columns in required.items():
            schema[table] = {row[1] for row in connection.execute("PRAGMA table_info(" + table + ")")}
            if not columns <= schema[table]:
                raise SourceError("Unsupported legacy schema: " + table)
        values = [name for name in ("string_value", "int_value", "float_value", "bool_value")
                  if name in schema["embedding_metadata"]]
        if any(name.endswith("_value") and name not in values for name in schema["embedding_metadata"]):
            raise SourceError("Unsupported legacy metadata value type")
        collections = connection.execute("SELECT id FROM collections WHERE name=?", (collection,)).fetchall()
        if len(collections) != 1:
            raise SourceError("Missing/ambiguous legacy collection: " + collection)
        segments = connection.execute(
            "SELECT id FROM segments WHERE collection=? AND scope='METADATA'", (collections[0][0],)
        ).fetchall()
        if len(segments) != 1:
            raise SourceError("Missing/ambiguous metadata segment: " + collection)
        query = """SELECT e.id, e.embedding_id, m.key, %s
                   FROM embeddings e JOIN segments s ON e.segment_id=s.id
                   JOIN collections c ON s.collection=c.id
                   LEFT JOIN embedding_metadata m ON e.id=m.id
                   WHERE c.name=? AND s.scope='METADATA' ORDER BY e.id, m.key""" % ", ".join(
                       "m." + name for name in values)
        records = {}
        for internal_id, embedding_id, key, *fields in connection.execute(query, (collection,)):
            row = records.setdefault(internal_id, {
                "sqlite_id": internal_id, "embedding_id": embedding_id, "metadata": {}, "document": None})
            if key is None:
                continue
            populated = [(column, value) for column, value in zip(values, fields) if value is not None]
            if len(populated) != 1:
                raise SourceError("Ambiguous/null metadata value: " + str(embedding_id))
            column, value = populated[0]
            if column == "bool_value":
                if value not in (0, 1):
                    raise SourceError("Invalid boolean metadata")
                value = bool(value)
            if isinstance(value, float) and not math.isfinite(value):
                raise SourceError("Non-finite metadata")
            if key == "chroma:document":
                row["document"] = value
            else:
                row["metadata"][key] = value
        result = sorted(records.values(), key=lambda row: row["embedding_id"])
        ids = [row["embedding_id"] for row in result]
        if not result or any(not isinstance(item, str) or not item for item in ids) or len(ids) != len(set(ids)):
            raise SourceError("Empty collection or invalid/duplicate embedding IDs: " + collection)
        if any(not isinstance(row["document"], str) or not row["document"].strip() for row in result):
            raise SourceError("Missing document in collection: " + collection)
        return result
    finally:
        connection.close()


def image_path(base, filename):
    root = base / "knowledge_base" / "images"
    if not isinstance(filename, str) or not filename:
        raise SourceError("Missing image metadata.filename")
    windows = PureWindowsPath(filename)
    relative = Path(filename.replace("\\", "/"))
    if (windows.drive or windows.is_absolute() or relative.is_absolute() or
            any(part.lower() in ("..", "captures", "pulled") for part in relative.parts) or
            relative.suffix.lower() not in (".png", ".jpg", ".jpeg", ".webp", ".bmp", ".tif", ".tiff", ".gif")):
        raise SourceError("Unsafe image filename: " + filename)
    path = root / relative
    if root.resolve() != root or path.resolve() != path or not path.is_file():
        raise SourceError("Missing/unsafe source image: " + filename)
    try:
        path.relative_to(root)
    except ValueError as exc:
        raise SourceError("Image is outside knowledge_base/images") from exc
    return path


def prepare_image(data):
    # Let the shared client encode JPEG once, identically to online recognition.
    with Image.open(io.BytesIO(data)) as source:
        source.seek(PREPROCESSING["frame"])
        return source.convert(PREPROCESSING["image_mode"])


def collect_sources(base):
    base = Path(base).resolve()
    originals = {
        "images": read_legacy(base / "vector_db" / "images" / "chroma.sqlite3", "artifact_images"),
        "texts": read_legacy(base / "vector_db" / "sculptures" / "chroma.sqlite3", "npm_sculptures"),
    }
    names = {row["metadata"].get("name") for row in originals["texts"]}
    if any(not isinstance(name, str) or not name.strip() for name in names):
        raise SourceError("Text record is missing metadata.name")
    records, source_files, applied_aliases, errors = {kind: [] for kind in KINDS}, {}, {}, []
    for kind in KINDS:
        for original in originals[kind]:
            metadata = dict(original["metadata"])
            name = metadata.get("artifact_name" if kind == "images" else "name")
            if not isinstance(name, str) or not name.strip():
                errors.append("Missing artifact name: " + original["embedding_id"])
                continue
            if "source_artifact_name" in metadata and metadata["source_artifact_name"] != name:
                errors.append("Conflicting source_artifact_name: " + original["embedding_id"])
                continue
            metadata["source_artifact_name"] = name
            if kind == "images":
                if name not in names:
                    target = ALIASES.get(name)
                    if target and target in names:
                        metadata["artifact_name"] = target
                        if name not in applied_aliases:
                            print("alias: " + name + " -> " + target)
                        applied_aliases[name] = target
                    elif name in IMAGE_ONLY_NAMES:
                        metadata["has_text"] = False
                        print("image only; no text document: " + name)
                    else:
                        errors.append("Image artifact has no exact text document: " + name)
                try:
                    path = image_path(base, metadata.get("filename"))
                    data = path.read_bytes()
                    with prepare_image(data):
                        pass
                    source_files[path.relative_to(base).as_posix()] = hashlib.sha256(data).hexdigest()
                except (SourceError, OSError, ValueError) as exc:
                    # Do not print image/decoder exception payloads.
                    errors.append("Missing/invalid/unsafe image for ID: " + original["embedding_id"] +
                                  " (" + type(exc).__name__ + ")")
            records[kind].append({"embedding_id": original["embedding_id"],
                                  "document": original["document"], "metadata": metadata})
    print("source counts: images=%d texts=%d" % tuple(len(originals[kind]) for kind in KINDS))
    if errors:
        for error in sorted(set(errors)):
            print("source error: " + error, file=sys.stderr)
        raise SourceError("Source validation failed; no aliases are guessed")
    return {"format_version": 1, **IDENTITY, "preprocessing": dict(PREPROCESSING),
            "alias_map": dict(ALIASES), "applied_aliases": applied_aliases,
            "image_only_names": sorted({row["metadata"]["artifact_name"] for row in records["images"]
                                        if row["metadata"].get("has_text") is False}),
            "sources": originals, "records": records, "source_files": source_files}


@contextmanager
def build_lock(path):
    lock_path = path / ".build.lock"
    if lock_path.is_symlink():
        raise ValueError("Unsafe build lock")
    with lock_path.open("a+b") as stream:
        if stream.tell() == 0:
            stream.write(b"0")
            stream.flush()
        stream.seek(0)
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            yield
        finally:
            stream.seek(0)
            if os.name == "nt":
                msvcrt.locking(stream.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(stream.fileno(), fcntl.LOCK_UN)


def gateway_client():
    from gateway_client import GatewayClient
    return GatewayClient.from_env()


def build(base, resume=None, activate=False, client_factory=None):
    base = Path(base).resolve()
    snapshot = collect_sources(base)
    source_digest = digest(snapshot)
    root = base / "vector_db" / ROOT_NAME
    build_id = resume or datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ-") + uuid.uuid4().hex[:12]
    if not isinstance(build_id, str) or Path(build_id).name != build_id:
        raise ValueError("--resume expects a build ID, not a path")
    path = build_path(root / build_id)
    if root.resolve() != root:
        raise ValueError("Unsafe gateway root")
    if resume:
        if not path.is_dir():
            raise ValueError("Resume build does not exist")
    else:
        root.mkdir(exist_ok=True)
        path.mkdir()
    print("build_id=" + build_id + " (resume: --resume " + build_id + ")", flush=True)
    with build_lock(path):
        sources_path = path / "sources.json"
        if sources_path.exists():
            if digest(read_json(sources_path)) != source_digest:
                raise ValueError("Resume source/model/preprocessing digest mismatch")
        else:
            if any(item.name != ".build.lock" for item in path.iterdir()):
                raise ValueError("Build has no source snapshot")
            atomic_json(sources_path, snapshot)
        if (path / "ready").exists():
            with closing(validate_build(path)[0]):
                pass
        else:
            checkpoint_dir = path / "checkpoints"
            if checkpoint_dir.resolve() != checkpoint_dir:
                raise ValueError("Unsafe checkpoint directory")
            checkpoint_dir.mkdir(exist_ok=True)
            expected = {checkpoint_name(kind, row) for kind in KINDS for row in snapshot["records"][kind]}
            if any(item.relative_to(path).as_posix() not in expected for item in checkpoint_dir.glob("*.json")):
                raise ValueError("Unexpected checkpoints")
            cached = {}
            for kind in KINDS:
                for row in snapshot["records"][kind]:
                    checkpoint = path / checkpoint_name(kind, row)
                    if checkpoint.exists():
                        cached[(kind, row["embedding_id"])] = read_checkpoint(checkpoint, source_digest, kind, row)
            chroma_client, columns = open_collections(path, create=True)
            with closing(chroma_client):
                client = None
                for kind in KINDS:
                    rows = snapshot["records"][kind]
                    for number, row in enumerate(rows, 1):
                        key = (kind, row["embedding_id"])
                        vector = cached.get(key)
                        if vector is None:
                            if client is None:
                                client = (client_factory or gateway_client)()
                            if client.embedding_model != MODEL:
                                raise ValueError("Gateway client model mismatch")
                            if kind == "images":
                                image = image_path(base, row["metadata"]["filename"])
                                data = image.read_bytes()
                                if hashlib.sha256(data).hexdigest() != snapshot["source_files"][image.relative_to(base).as_posix()]:
                                    raise ValueError("Source image changed during build")
                                with prepare_image(data) as prepared:
                                    vector = checked_vector(client.embed_image(prepared))
                            else:
                                vector = checked_vector(client.embed_text(row["document"]))
                            atomic_json(path / checkpoint_name(kind, row), {
                                "source_digest": source_digest, "collection": kind,
                                "embedding_id": row["embedding_id"], "vector": vector,
                            })
                        columns[kind].upsert(ids=[row["embedding_id"]], embeddings=[vector],
                                             documents=[row["document"]], metadatas=[row["metadata"]])
                        print("%s %d/%d checkpointed" % (kind, number, len(rows)), flush=True)
                if digest(collect_sources(base)) != source_digest:
                    raise ValueError("Source changed during build; refusing readiness")
                # Full replay persists Chroma 1.5.9's trailing HNSW batch before readiness.
                for kind in KINDS:
                    rows = snapshot["records"][kind]
                    columns[kind].upsert(
                        ids=[row["embedding_id"] for row in rows],
                        embeddings=[read_checkpoint(path / checkpoint_name(kind, row), source_digest, kind, row)
                                    for row in rows],
                        documents=[row["document"] for row in rows],
                        metadatas=[row["metadata"] for row in rows])
                embeddings = validate_collections(columns, snapshot, path)
                checkpoint_digests = {
                    kind: vector_digest([(row["embedding_id"], read_checkpoint(
                        path / checkpoint_name(kind, row), source_digest, kind, row))
                        for row in snapshot["records"][kind]]) for kind in KINDS}
                files = {name: file_digest(path / name) for name in sorted(expected | {"sources.json"})}
                manifest = {
                    "format_version": 1, "build_id": build_id, **IDENTITY,
                    "counts": {kind: len(snapshot["records"][kind]) for kind in KINDS},
                    "files": files, "source_files": snapshot["source_files"],
                    "digests": {"source": source_digest, "records": {
                        kind: digest(snapshot["records"][kind]) for kind in KINDS},
                        "embeddings": embeddings, "checkpoints": checkpoint_digests},
                }
                atomic_json(path / "manifest.json", manifest)
                with closing(validate_build(path, require_ready=False)[0]):
                    pass
                atomic_json(path / "ready", {"build_id": build_id,
                                             "manifest_sha256": file_digest(path / "manifest.json")})
        if activate:
            activate_build(path)
        print("ready: images=%d texts=%d activated=%s" % (
            len(snapshot["records"]["images"]), len(snapshot["records"]["texts"]), activate))
    return path


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", type=Path, default=Path(__file__).resolve().parents[1] / "data",
                        help="Data directory containing knowledge_base/ and vector_db/")
    parser.add_argument("--resume", metavar="BUILD_ID", help="Resume exactly the same source/model/pipeline")
    parser.add_argument("--activate", action="store_true", help="Validate then atomically replace active.json")
    args = parser.parse_args(argv)
    try:
        build(args.base, args.resume, args.activate)
    except Exception as exc:
        # Gateway exceptions may contain credentials or request bodies: never print them.
        print("Build failed (%s); fix the cause, then use --resume with the printed build_id." % type(exc).__name__,
              file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
