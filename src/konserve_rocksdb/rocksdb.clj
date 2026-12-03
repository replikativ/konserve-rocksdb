(ns ^:no-doc konserve-rocksdb.rocksdb
  "The few RocksDB calls konserve-rocksdb makes outside `core`, over
  rocksdbjni directly. They replace org.replikativ/clj-rocksdb, of which only
  opening, syncing and destroying a database were still used: keys and values
  are raw bytes, so its encoder layer had nothing left to do, and everything
  else in `core` already called rocksdbjni itself."
  (:import (java.io Closeable)
           (org.rocksdb OptimisticTransactionDB Options RocksDB WriteBatch WriteOptions)))

(set! *warn-on-reflection* true)

(RocksDB/loadLibrary)

;; `db` is the open OptimisticTransactionDB. `options` is held as long as it:
;; `open` does not take ownership of the `Options` handed to it, the native
;; database keeps a pointer into them, and collecting them while it is open
;; crashes the JVM. They are closed after the database.
(defrecord Database [^OptimisticTransactionDB db ^Options options]
  Closeable
  (close [_]
    (.close db)
    (.close options)))

(defn open
  "Open the database at `path`, creating it if it is missing.

  The options are RocksDB's defaults with create-if-missing, exactly what
  clj-rocksdb 0.1.36 opened with: its other options (compression, buffer
  and cache sizes) never reached RocksDB. An OptimisticTransactionDB, which
  is a RocksDB with `beginTransaction` added, for fenced writes."
  ^Database [^String path]
  (let [options (doto (Options.) (.setCreateIfMissing true))]
    (try
      (->Database (OptimisticTransactionDB/open options path) options)
      (catch Throwable t
        (.close options)
        (throw t)))))

(defn sync!
  "Write an empty batch with `sync` set, as clj-rocksdb's `sync` did."
  [^Database database]
  (with-open [wb (WriteBatch.)
              wo (doto (WriteOptions.) (.setSync true))]
    (.write ^RocksDB (:db database) wo wb)))

(defn destroy!
  "Delete the database at `path`."
  [^String path]
  (with-open [options (Options.)]
    (RocksDB/destroyDB path options)))
