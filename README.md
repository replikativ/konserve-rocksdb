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

RocksDB keys and values are encoded with [boring](https://github.com/replikativ/boring)
(CBOR, `:archival` profile), which konserve already depends on.

### Upgrading from 0.2.26 or earlier

Releases up to 0.2.26 encoded keys and values with nippy. Opening such a store
converts it to boring, in atomic batches; an interrupted conversion resumes on
the next open, and a store with nothing to convert costs one seek. Every key
and value is kept. The conversion is one-way: **older releases cannot read a
converted store** (they cannot find its keys), so upgrade every process that
opens a store before writing to it with the new release.

Keys written by unreleased builds from late 2023 to late 2025 (nippy 3.3.0
encoded short strings differently, so released versions could not find them)
are recovered too, where the store has no entry for the same key in the
released encoding.

## License

Copyright © 2021-2026 Christian Weilbach, Judith Massa

Licensed under Eclipse Public License (see [LICENSE](LICENSE)).
