(ns konserve-rocksdb.core
  "Address globally aggregated immutable key-value stores(s)."
  (:require [konserve.impl.defaults :refer [connect-default-store]]
            [konserve.protocols :as protocols]
            [konserve.impl.storage-layout :refer [PBackingStore PBackingBlob PBackingLock
                                                  PBackingOpen PKeyPageBackingStore
                                                  PMultiWriteBackingStore PMultiReadBackingStore
                                                  -delete-store header-size]]
            [konserve.utils :refer [async+sync *default-sync-translation*]]
            [konserve.store :as store]
            [superv.async :refer [go-try-]]
            [clj-rocksdb :as rocksdb]
            [konserve-rocksdb.legacy :as legacy]
            [replikativ.logging :as log]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io ByteArrayInputStream Closeable)
           (java.nio.charset StandardCharsets)
           (java.util Arrays)
           (org.rocksdb RocksDB RocksIterator WriteBatch WriteOptions)))

(set! *warn-on-reflection* 1)

;; ---------------------------------------------------------------------------
;; On-disk format
;;
;; No serializer. konserve has turned everything into bytes before the backend
;; sees it: its serializer, compressor and encryptor produce a header, a meta
;; array and a value array, and store keys are strings. So:
;;
;;   key            the store key's UTF-8 bytes
;;   value          konserve's value bytes, unchanged
;;   key + ".meta"  konserve's header bytes followed by its meta bytes
;;
;; Up to 0.2.26 all three went through nippy, which was never needed. A store
;; written then is converted when it is opened, see `migrate-legacy!`.

(defn- encode-key
  "The RocksDB key for store key `k`: its UTF-8 bytes.

  It may not start with \"NPY\": that prefix is how a legacy (nippy) key is
  recognised, and the conversion relies on it naming legacy keys and nothing
  else. konserve never makes such a key (its store keys are lowercase hex
  UUIDs plus suffixes, see `konserve.impl.defaults/key->store-key`), so this
  refuses nothing in practice; it makes the invariant hold by construction
  rather than by konserve's naming."
  ^bytes [^String k]
  (let [ba (.getBytes k StandardCharsets/UTF_8)]
    (when (legacy/legacy-bytes? ba)
      (throw (ex-info (str "konserve-rocksdb: a store key may not start with \"NPY\", "
                           "the prefix that marks legacy (nippy) keys: " (pr-str k))
                      {:type :konserve-rocksdb/reserved-key-prefix :key k})))
    ba))

(defn- decode-key ^String [^bytes ba]
  (String. ba StandardCharsets/UTF_8))

(defn- check-bytes
  "Values are konserve's byte arrays, written as they are. Anything else is a
  bug here, not something to serialize."
  ^bytes [v]
  (when-not (bytes? v)
    (throw (ex-info (str "konserve-rocksdb: a value must be a byte array, not "
                         (if (nil? v) "nil" (.getName (class v))))
                    {:type :konserve-rocksdb/not-bytes})))
  v)

;; The `.meta` entry is header ++ meta, the first `header-size` + meta-size
;; bytes of a file-store blob. It is split by konserve's fixed header size,
;; not by a length prefix of our own: `create-header` always makes
;; `header-size` (20) bytes, and the file store depends on the same constant,
;; reading the header from offset 0 and the meta from offset `header-size`.
;; A different header size would be a konserve format change that every
;; backend has to meet, and if it came, `meta-entry` refuses to write rather
;; than store an entry it could not split. A prefix would only restate what
;; the constant already fixes. The meta size inside the header is not needed
;; to split (the meta is the rest of the entry) and is left to konserve.
(defn- meta-entry
  "The `.meta` entry for `header` and `meta`."
  ^bytes [^bytes header ^bytes meta]
  (check-bytes header)
  (check-bytes meta)
  (when-not (== header-size (alength header))
    (throw (ex-info (str "konserve-rocksdb: a konserve header must be " header-size
                         " bytes, got " (alength header))
                    {:type :konserve-rocksdb/unexpected-header-size
                     :header-size (alength header)})))
  (let [out (byte-array (+ header-size (alength meta)))]
    (System/arraycopy header 0 out 0 header-size)
    (System/arraycopy meta 0 out header-size (alength meta))
    out))

(defn- split-meta-entry
  "`{:header :meta}` of a `.meta` entry, or nil for none."
  [^bytes entry]
  (when entry
    (when (< (alength entry) header-size)
      (throw (ex-info (str "konserve-rocksdb: a .meta entry is shorter than konserve's "
                           header-size "-byte header")
                      {:type :konserve-rocksdb/corrupt-meta-entry
                       :length (alength entry)})))
    {:header (Arrays/copyOfRange entry 0 (int header-size))
     :meta (Arrays/copyOfRange entry (int header-size) (alength entry))}))

(def rocks-db-config
  {:key-encoder encode-key
   :key-decoder decode-key
   :val-encoder check-bytes
   :val-decoder identity
   ;; Opens an OptimisticTransactionDB, which is what `compare-and-put!` needs to
   ;; fence a write. It costs nothing otherwise — an OptimisticTransactionDB IS a
   ;; RocksDB, so every other operation is unchanged.
   :transactional? true
   :create-if-missing? true})

(extend-protocol PBackingLock
  Boolean
  (-release [_ env]
    (if (:sync? env) nil (go-try- nil))))

;; `rocksdb/batch` with the same argument: the puts (alternating keys and
;; values) and deletes land in one atomic write. Not `rocksdb/batch` itself:
;; clj-rocksdb 0.1.36 gives each batch a `WriteOptions` it never closes, a
;; native allocation per call, and every write and delete comes here.
(defn- write-batch! [rdb {puts :put deletes :delete}]
  (let [enc-key (:key-encoder rdb)
        enc-val (:val-encoder rdb)]
    (with-open [wb (WriteBatch.)
                wo (WriteOptions.)]
      (doseq [[k v] (partition 2 puts)]
        (.put wb ^bytes (enc-key k) ^bytes (enc-val v)))
      (doseq [k deletes]
        (.delete wb ^bytes (enc-key k)))
      (.write ^RocksDB (:db rdb) wo wb))))

(defrecord RocksDBKV [store db key data]
  PBackingBlob
  (-sync [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (let [{:keys [header meta value]} @data
                       expected-revision (:expected-revision env)
                       meta-key (str key ".meta")]
                   (when (and header meta value)
                     (if expected-revision
                       ;; FENCED. konserve has already compared the revision it read
                       ;; against the caller's; the transaction closes the window
                       ;; BETWEEN that read and this write, which is the half no
                       ;; counter can do. Both together are the compare-and-set.
                       ;;
                       ;; The comparison is on the META entry, because that is where
                       ;; the revision lives — and both entries are written inside
                       ;; the one transaction that carries it, so a fenced write
                       ;; cannot leave the metadata ahead of the value.
                       ;;
                       ;; What was read is remembered by `-read-header`, since
                       ;; `-sync` runs on a DIFFERENT blob record than the read did.
                       ;; No entry means no read happened, which for a fenced write
                       ;; is create-if-absent. The comparison is bytewise, against
                       ;; the entry's bytes exactly as they were read.
                       ;;
                       ;; THIS ASSUMES ONE IN-FLIGHT FENCED WRITE PER KEY PER
                       ;; BACKING, and that holds because konserve's `go-locked`
                       ;; serialises per key on a store instance and RocksDB refuses
                       ;; a second open of the same directory, so there is exactly
                       ;; one such instance. Break either and the entry is wrong
                       ;; rather than missing: a second reader would overwrite it,
                       ;; and the first writer would then fence against a revision
                       ;; it never read. Measured, by forcing that state with
                       ;; independent lock registries over one backing: 55 of 60
                       ;; increments survived. The assumption is doing real work, so
                       ;; it is written down rather than left implicit.
                       (let [cache (:read-cache store)
                             expected (get @cache meta-key rocksdb/absent)]
                         (try
                           (when-not (rocksdb/compare-and-put!
                                      db meta-key expected
                                      {meta-key (meta-entry header meta) key value})
                             (throw (ex-info (str "Conditional write rejected: the stored metadata is "
                                                  "not the one this write was derived from.")
                                             {:type :konserve/revision-mismatch
                                              :key key
                                              :expected expected-revision})))
                           (finally
                             ;; Whatever happened, this read is spent.
                             (swap! cache dissoc meta-key))))
                       ;; One write, like the fenced one: as two puts, a delete
                       ;; between them (`multi-dissoc` takes no per-key lock), or
                       ;; a crash, left a value without its metadata.
                       (write-batch! db {:put [meta-key (meta-entry header meta) key value]})))))))
  (-close [_ env]
    (if (:sync? env) (reset! data {}) (go-try- (reset! data {}))))
  (-get-lock [_ env]
    (if (:sync? env) true (go-try- true)))                       ;; May not return nil, otherwise eternal retries
  (-read-header [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (if-let [header (:header @data)]
                           header
                           (let [entry (rocksdb/get db (str key ".meta"))
                                 meta (split-meta-entry entry)]
                             (swap! data merge meta)
                             ;; Remember it for a fenced `-sync`, and only for one.
                             ;; The read preceding a conditional write carries
                             ;; `:expected-revision` in its env, so we can tell —
                             ;; caching on every read would hold the metadata of
                             ;; every key a store ever touched. The raw entry, since
                             ;; that is what `compare-and-put!` compares.
                             (when (:expected-revision env)
                               (swap! (:read-cache store) assoc (str key ".meta")
                                      (or entry rocksdb/absent)))
                             (:header meta))))))
  (-read-meta [_ _meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (if-let [header (:meta @data)]
                           header
                           (let [meta (split-meta-entry (rocksdb/get db (str key ".meta")))]
                             (swap! data merge meta)
                             (:meta meta))))))
  (-read-value [_ _meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (or (:value @data)
                             (let [value (rocksdb/get db key)]
                               (swap! data assoc :value value)
                               value)))))
  (-read-binary [_ _meta-size locked-cb env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (let [value (or (:value @data)
                                         (let [value (rocksdb/get db key)]
                                           (swap! data assoc :value value)
                                           value))]
                           (locked-cb {:input-stream (ByteArrayInputStream. value)
                                       :size         nil})))))
  (-write-header [_ header env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (swap! data assoc :header header))))
  (-write-meta [_ meta env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (swap! data assoc :meta meta))))
  (-write-value [_ value _meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (swap! data assoc :value value))))
  (-write-binary [_ _meta-size blob env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (swap! data assoc :value blob)))))

;; ---------------------------------------------------------------------------
;; Stores written with nippy
;;
;; 0.2.26 and earlier froze every key and value with nippy. A key is looked up
;; by its bytes, so a store has to be in one format throughout; it is
;; converted, once, when it is opened, before the store is handed out.
;;
;; Every nippy key starts with "NPY" (nippy's header), and no current key
;; can: konserve's store keys are lowercase hex UUIDs with suffixes, and
;; `encode-key` refuses that prefix besides. So the legacy keys are exactly
;; the "NPY" prefix range of RocksDB's bytewise order, and whether any remain
;; is one seek. The converted keys sort outside that range, so the scan never
;; meets its own output.
;;
;; Each batch of up to 1000 legacy entries is ONE atomic WriteBatch that puts
;; the converted entries and deletes the legacy ones, so a crash leaves every
;; legacy entry either converted or untouched, and the next open resumes
;; where it stopped. A legacy entry that does not thaw to the expected type
;; (`konserve-rocksdb.legacy`) throws, its batch unwritten: nothing it holds
;; is deleted, and the open fails rather than hand out a half-read store.
;; Batches written before it stay converted, which loses nothing.
;;
;; A legacy entry beside a current-format entry for the same store key wins,
;; and replaces it in the same batch that deletes the legacy key. The legacy
;; one is always the later write: conversion deletes a legacy key in the very
;; write that creates its converted entry, and this code reads or writes a
;; store only after converting all of it, so a legacy entry next to a
;; converted one was written afterwards, by an older release opened on the
;; (partly) converted store. A crash between batches cannot make such a pair.
;;
;; A legacy value or `.meta` entry that thaws to nil (a backup copy of an
;; absent key) reads as absent, as it did before. RocksDB has no nil value, so
;; it converts to no entry, deleting a current-format twin by the rule above.
;;
;; Unreleased builds from late 2023 to late 2025 ran nippy 3.3.0, which
;; encoded short strings differently; released versions never found keys
;; written that way. Such an entry is converted only where no entry in the
;; released encoding exists for the same key, so it can fill a gap but never
;; replace what a release wrote.

(def ^:private ^:const migration-batch-size 1000)

(defn- legacy-batch
  "Up to `migration-batch-size` [key value] pairs of legacy entries, in key
  order, after `cursor` (a raw key) or from the first."
  [^RocksDB raw ^bytes cursor]
  (with-open [^RocksIterator it (.newIterator raw)]
    (if cursor
      (do (.seek it cursor)
          (when (and (.isValid it) (Arrays/equals cursor (.key it)))
            (.next it)))
      (.seek it (legacy/legacy-prefix)))
    (loop [acc []]
      (let [valid? (.isValid it)]
        (when-not valid? (.status it))
        (if (and valid?
                 (< (count acc) migration-batch-size)
                 (legacy/legacy-bytes? (.key it)))
          (let [entry [(.key it) (.value it)]]
            (.next it)
            (recur (conj acc entry)))
          acc)))))

(defmacro ^:private unconvertible-when-thrown
  "`body`, with a refusal from the current format's own checks (`encode-key`,
  `meta-entry`) reported as an unconvertible legacy entry."
  [store-key & body]
  `(try
     ~@body
     (catch clojure.lang.ExceptionInfo e#
       (throw (ex-info (str "konserve-rocksdb: cannot convert a legacy (nippy) entry: "
                            (ex-message e#) ". Nothing in this batch was written.")
                       (assoc (ex-data e#)
                              :type :konserve-rocksdb/unreadable-legacy-entry
                              :reason (:type (ex-data e#))
                              :store-key ~store-key)
                       e#)))))

(defn- convert-entry
  "The current-format value of legacy entry `v` under store key `store-key`,
  or nil for none."
  ^bytes [^String store-key ^bytes raw-key ^bytes v]
  (if (str/ends-with? store-key ".meta")
    (when-let [{:keys [header meta]} (legacy/thaw-meta v raw-key)]
      (unconvertible-when-thrown store-key (meta-entry header meta)))
    (legacy/thaw-value v raw-key)))

(defn- migrate-batch!
  "Convert `entries` in one atomic write.

  An entry in nippy 3.3.0's encoding is skipped when its converted key exists,
  in the database or earlier in this batch. Whichever of a pair sorts first,
  that is enough: a released-encoding twin that sorts after it (short keys:
  id 105 after 96) is converted later and replaces it; one that sorts before
  it (128-255 byte keys: id 16 before 96) has been converted already."
  [^RocksDB raw entries]
  (with-open [wb (WriteBatch.)
              wo (WriteOptions.)]
    (let [written (java.util.HashSet.)]
      (doseq [[^bytes k ^bytes v] entries]
        (let [store-key (legacy/thaw-key k)
              ^bytes new-key (unconvertible-when-thrown store-key (encode-key store-key))
              obsolete? (not (Arrays/equals k (legacy/released-key-bytes store-key)))
              superseded? (and obsolete?
                               (or (.contains written store-key)
                                   (some? (.get raw new-key))))]
          (when-not superseded?
            (if-some [converted (convert-entry store-key k v)]
              (.put wb new-key converted)
              (.delete wb new-key))
            (.add written store-key))
          (.delete wb k)))
      (.write raw wo wb))))

(defn migrate-legacy!
  "Convert every nippy-encoded entry of the open database `rdb` to the current
  format. Returns the number of legacy entries converted (0 for a store that
  has none, after one seek)."
  [rdb]
  (let [^RocksDB raw (:db rdb)]
    (loop [cursor nil n 0]
      (let [entries (legacy-batch raw cursor)]
        (if (empty? entries)
          (do (when (pos? n)
                (log/info :konserve-rocksdb/migrated-legacy-entries {:entries n}))
              n)
          (do (when (zero? n)
                (log/info :konserve-rocksdb/migrating-legacy-entries
                          {:msg "Converting a store written by konserve-rocksdb 0.2.26 or earlier from nippy to raw bytes. Older releases cannot read it afterwards."}))
              (migrate-batch! raw entries)
              (recur (first (peek entries)) (+ n (count entries)))))))))

(defn- open-db [path]
  (let [rdb (rocksdb/create-db path rocks-db-config)]
    (try
      (migrate-legacy! rdb)
      rdb
      (catch Throwable t
        (.close ^Closeable rdb)
        (throw t)))))

;; A RocksDB database always has a CURRENT file. The directory alone says
;; nothing: it can be empty, or hold something else.
(defn- database-exists? [path]
  (.exists (io/file path "CURRENT")))

;; The same physical keys `-keys` lists: everything but the `.meta` entry that
;; sits beside each blob.
(defn- listed-key? [k]
  (not (str/ends-with? k ".meta")))

(defn- key-page
  "At most `limit` of the physical keys `-keys` lists, in RocksDB's key order,
  starting after `cursor` (nil starts at the first key). The cursor returned is
  the last key of the page, or nil when the database has no key after it.

  A raw iterator rather than `rocksdb/iterator`, which decodes every value it
  passes: a page needs keys only, and a value is a whole blob. The cursor is
  encoded with the database's own key encoder, so the seek lands where the key
  is or would be: a cursor deleted since the last page still resumes after it.
  Every page is a fresh iterator, so pages are not one snapshot."
  [rdb cursor limit]
  (let [^RocksDB raw (:db rdb)
        enc-key (:key-encoder rdb)
        dec-key (:key-decoder rdb)]
    (with-open [^RocksIterator it (.newIterator raw)]
      (if (some? cursor)
        (let [^bytes after (enc-key cursor)]
          (.seek it after)
          (when (and (.isValid it) (Arrays/equals after (.key it)))
            (.next it)))
        (.seekToFirst it))
      (loop [ks []]
        (let [valid? (.isValid it)]
          ;; An iterator also stops on an I/O error; `status` throws it, so a
          ;; failed seek or step is not mistaken for the end of the keys and a
          ;; sweep does not end early, reporting success.
          (when-not valid? (.status it))
          (cond
            (= limit (count ks)) {:keys ks :cursor (when valid? (peek ks))}
            valid? (let [k (dec-key (.key it))]
                     (.next it)
                     (recur (if (listed-key? k) (conj ks k) ks)))
            :else {:keys ks :cursor nil}))))))

(defrecord RocksDBStore [path db read-cache]
  ;; RocksDB evaluates the comparison — `compare-and-put!` runs it inside an
  ;; optimistic transaction whose commit fails if anyone wrote the compared key in
  ;; between. konserve adds no mechanism of its own: no sidecar, no lock.
  protocols/PSelfConditionalWrite

  protocols/PConditionalWrite
  ;; `:process`, and no further. RocksDB takes an exclusive OS lock on the database
  ;; directory, so a second process cannot open it at all — the transaction is
  ;; atomic against every thread that can reach this database, and there is nobody
  ;; else by construction.
  (-conditional-write-domain [_] :process)

  PBackingStore
  (-create-blob [this store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (RocksDBKV. this @db store-key (atom {})))))
  ;; Both entries of the blob. Deleting only the value left the `.meta` entry
  ;; behind for good: no listing shows it, so nothing could reclaim it.
  (-delete-blob [_ store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (write-batch! @db {:delete [store-key (str store-key ".meta")]}))))
  (-blob-exists? [_ store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (rocksdb/get @db store-key))))
  ;; A copy of an absent key leaves `to` absent. RocksDB has no nil value to
  ;; store; under nippy this put a frozen nil, which read back as absent too.
  (-copy [_ from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (if-some [v (rocksdb/get @db from)]
                           (rocksdb/put @db to v)
                           (write-batch! @db {:delete [to]})))))
  (-atomic-move [_ from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (if-some [v (rocksdb/get @db from)]
                           (write-batch! @db {:put [to v] :delete [from]})
                           (write-batch! @db {:delete [to from]})))))
  (-migratable [_ _key _store-key env]
    (if (:sync? env) nil (go-try- nil)))
  (-migrate [_backing _migration-key _key-vec _serializer _read-handlers _write-handlers env]
    (if (:sync? env) nil (go-try- nil)))
  (-handle-foreign-key [_ _migration-key _serializer _read-handlers _write-handlers env]
    (if (:sync? env) nil (go-try- nil)))
  ;; RocksDB's `create_if_missing` makes only the LAST directory of the path,
  ;; so `a/b` with no `a` failed with "While mkdir if missing: ... No such
  ;; file or directory". The parents are made here, as the file backend does.
  (-create-store [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (some-> (io/file path) .getAbsoluteFile .getParentFile .mkdirs)
                         (reset! db (open-db path)))))
  ;; `connect-default-store` asks the BACKING whether the store exists, then
  ;; opens it (`-open-store`) or creates it (`-create-store`). The
  ;; `store/-store-exists?` multimethod below asks for a config, before there
  ;; is a backing; both answer with `database-exists?`.
  (-store-exists? [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (database-exists? path))))
  (-sync-store [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (rocksdb/sync @db))))
  (-delete-store [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (rocksdb/destroy-db path))))
  (-keys [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (->> (rocksdb/iterator @db)
                              (map first)
                              (filter listed-key?)))))

  ;; One page of what `-keys` lists, so `konserve.gc/sweep!` reads key
  ;; metadata a page at a time. Batch deletion needs nothing here: konserve
  ;; derives it from `-multi-delete-blobs` below for an in-place store.
  PKeyPageBackingStore
  (-key-page-blobs [_ cursor env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (key-page @db cursor (:limit env 1000)))))

  ;; `-create-store` also OPENS the database handle, so an existing store needs
  ;; this to get one: `connect-default-store` calls `-create-store` only for a
  ;; missing store. Without it, every operation on a reopened store reaches a
  ;; nil handle.
  PBackingOpen
  (-open-store [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (reset! db (open-db path)))))

  PMultiWriteBackingStore
  (-multi-write-blobs [_ store-key-values env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-key-values)
                   {}
                   ;; Build batch with all puts: both key (value) and key.meta (header+meta)
                   (let [puts (mapcat (fn [[store-key {:keys [header meta value]}]]
                                        ;; Put value at key, put header+meta at key.meta
                                        [store-key value
                                         (str store-key ".meta") (meta-entry header meta)])
                                      store-key-values)]
                     (write-batch! @db {:put puts})
                     ;; Return success map
                     (into {} (map (fn [[store-key _]] [store-key true]) store-key-values)))))))

  (-multi-delete-blobs [_ store-keys env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-keys)
                   {}
                   ;; Which keys existed is only the answer; both entries of
                   ;; EVERY requested key are deleted. konserve's batch deletion
                   ;; reports each key it hands here as deleted, and a `.meta`
                   ;; entry can outlive its value (a `-delete-blob` before it
                   ;; deleted both), so skipping absent values would leave it.
                   (let [existing-keys (into #{}
                                             (filter #(rocksdb/get @db %))
                                             store-keys)
                         deletes (mapcat (fn [store-key]
                                           [store-key (str store-key ".meta")])
                                         store-keys)]
                     (write-batch! @db {:delete deletes})
                     ;; Return map showing which keys existed
                     (into {} (map (fn [k] [k (contains? existing-keys k)]) store-keys)))))))

  PMultiReadBackingStore
  (-multi-read-blobs [this store-keys env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-keys)
                   {}
                   ;; Fetch all keys and meta keys in one multi-get call
                   (let [all-keys (mapcat (fn [k] [k (str k ".meta")]) store-keys)
                         results (rocksdb/multi-get @db all-keys)]
                     ;; Build sparse map of store-key -> RocksDBKV with pre-populated data
                     (reduce (fn [acc store-key]
                               (let [value (get results store-key)
                                     meta-data (split-meta-entry (get results (str store-key ".meta")))]
                                 (if (and value meta-data)
                                   ;; Create blob with pre-populated data atom
                                   (let [blob (RocksDBKV. this @db store-key
                                                          (atom (assoc meta-data :value value)))]
                                     (assoc acc store-key blob))
                                   acc)))
                             {}
                             store-keys)))))))

(defn connect-rocksdb-store
  "Connect a konserve store backed by RocksDB.

  Everything except `:opts` and `:config` is forwarded to
  `connect-default-store`, so `:default-serializer`, the handler maps and
  `:buffer-size` all work. They did not before: this built a LITERAL config
  map and destructured only `:opts`, so a caller asking for a different
  serializer got Fressian and was told nothing.

  It also passed `:compressor null-compressor` and `:encryptor
  null-encryptor`, which `connect-default-store` never reads -- it takes both
  from `(get-in config [:compressor :type])`. Dead keys that made a top-level
  spelling look supported; removed."
  [path & {:keys [opts config] :as params}]
  (let [complete-opts (merge {:sync? true} opts)
        backing (RocksDBStore. path (atom nil) (atom {}))
        store-config (merge {:default-serializer :FressianSerializer
                             :buffer-size        (* 1024 1024)}
                            (dissoc params :opts :config)
                            {:path   path
                             :opts   complete-opts
                             :config (merge {:sync-blob? true
                                             :in-place? true
                                             :lock-blob? true}
                                            config)})]
    (connect-default-store backing store-config)))

(defn delete-rocksdb-store [path & {:keys [opts]}]
  (let [complete-opts (merge {:sync? true} opts)
        backing (RocksDBStore. path (atom nil) (atom {}))]
    (-delete-store backing complete-opts)))

(defn release-rocksdb [store]
  (when-let [^Closeable db (some-> store :backing :db deref)]
    (.close db)))

;; =============================================================================
;; Multimethod Registration for konserve.store dispatch
;; =============================================================================

(defmethod store/-connect-store :rocksdb
  [{:keys [path] :as config} opts]
  (async+sync (:sync? opts) *default-sync-translation*
              (go-try-
               (when-not (database-exists? path)
                 (throw (ex-info (str "RocksDB store does not exist at path: " path)
                                 {:path path :config config})))
               (connect-rocksdb-store path))))

(defmethod store/-create-store :rocksdb
  [{:keys [path] :as config} opts]
  (async+sync (:sync? opts) *default-sync-translation*
              (go-try-
               (when (database-exists? path)
                 (throw (ex-info (str "RocksDB store already exists at path: " path)
                                 {:path path :config config})))
               (connect-rocksdb-store path))))

(defmethod store/-store-exists? :rocksdb
  [{:keys [path] :as config} opts]
  (async+sync (:sync? opts) *default-sync-translation*
              (go-try-
               (database-exists? path))))

(defmethod store/-delete-store :rocksdb
  [{:keys [path] :as config} opts]
  (async+sync (:sync? opts) *default-sync-translation*
              (go-try-
               (delete-rocksdb-store path))))

(defmethod store/-release-store :rocksdb
  [_config store opts]
  ;; Release and return proper async type
  (release-rocksdb store)
  (if (:sync? opts) nil (go-try- nil)))
