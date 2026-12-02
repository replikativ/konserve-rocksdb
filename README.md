# konserve-rocksdb

A [RocksDB](https://rocksdb.org/) backend for [konserve](https://github.com/replikativ/konserve), using [clj-rocksdb](https://github.com/replikativ/clj-rocksdb).

## Usage

Add to your dependencies:

[![Clojars Project](http://clojars.org/org.replikativ/konserve-rocksdb/latest-version.svg)](http://clojars.org/org.replikativ/konserve-rocksdb)

## Configuration

``` clojure
(require '[konserve-rocksdb.core]  ;; Registers the :rocksdb backend
         '[konserve.core :as k])

(def config
  {:backend :rocksdb
   :path "./tmp/rocksdb/konserve"
   :id #uuid "550e8400-e29b-41d4-a716-446655440000"
   ;; Optional:
   :map-size (* 1024 1024 1024)  ;; Default: 1GB
   :flags 0})

(def store (k/create-store config {:sync? true}))
```

For API usage (assoc-in, get-in, delete-store, etc.), see the [konserve documentation](https://github.com/replikativ/konserve).

## Implementation Details

### Multi-key Operations

This backend supports multi-key operations (`multi-assoc`, `multi-get`, `multi-dissoc`).

**No hard item limits** - operations scale with your RocksDB instance capacity.

| Operation | RocksDB API | Atomicity |
|-----------|------------|-----------|
| `multi-assoc` | WriteBatch | Atomic |
| `multi-get` | multiGetAsList | Efficient bulk read |
| `multi-dissoc` | WriteBatch | Atomic |

### Storage Format

Data is stored in two keys per entry (`key` for value, `key.meta` for header/metadata). This enables efficient metadata-only reads for garbage collection while using `multiGetAsList` to fetch both in a single call for full reads.

There is no serializer in this backend. konserve has already turned
everything into bytes before the backend sees it (its serializer, compressor
and encryptor produce a header, a meta array and a value array), so they are
stored as they are:

| RocksDB key | RocksDB value |
|-------------|---------------|
| the store key's UTF-8 bytes | konserve's value bytes |
| the store key + `.meta`, UTF-8 | konserve's 20-byte header followed by the meta bytes |

The `.meta` entry is laid out like the start of a konserve file-store blob and
is split by konserve's fixed header size. Conditional writes compare it
bytewise. Store keys are konserve's (lowercase hex UUIDs with suffixes), so
none starts with `NPY`; the backend refuses such a key, since that prefix marks
the legacy entries below.

### Upgrading from 0.2.26 or earlier

Releases up to 0.2.26 passed every key and value through nippy. Opening such a
store converts it to the format above, before the store is returned:

- Legacy keys all start with nippy's `NPY` header, so they are one contiguous
  range; a store with nothing to convert costs one seek.
- Entries are converted in batches of 1000. Each batch is one atomic RocksDB
  write that puts the converted entries and deletes the legacy ones, so a crash
  leaves every entry either converted or untouched, and the next open resumes.
- The legacy bytes are read with nippy 3.10.0 and an empty Java-serialization
  allowlist, and every result must be what konserve-rocksdb wrote: a key a
  string, a value a byte array, a `.meta` entry a map of `:header` and `:meta`
  byte arrays. A nil (a backup copy of a key that did not exist) reads as
  absent and converts to no entry. Anything else stops the conversion with an
  error and the store does not open; the batch holding that entry is not
  written, so nothing in it is deleted.
- If a key exists in both formats, the legacy entry wins. It is the later
  write: the conversion deletes each legacy key in the same write that creates
  its converted entry, so a legacy entry next to a converted one was written by
  an older release after the conversion had started.
- Keys written by unreleased builds from late 2023 to late 2025 (nippy 3.3.0
  encoded short strings differently, so released versions could not find them)
  are recovered too, where the store has no entry for the same key in the
  released encoding.

**The conversion is one-way.** Older releases cannot read a converted store
(they cannot find its keys), so upgrade every process that opens a store before
opening it with this release. nippy stays a dependency only for this
conversion.

## License

Copyright © 2021-2026 Christian Weilbach, Judith Massa

Licensed under Eclipse Public License (see [LICENSE](LICENSE)).
