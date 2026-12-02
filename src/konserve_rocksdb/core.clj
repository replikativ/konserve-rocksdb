(ns konserve-rocksdb.core
  "Address globally aggregated immutable key-value stores(s)."
  (:require [konserve.impl.defaults :refer [connect-default-store]]
            [konserve.protocols :as protocols]
            [konserve.impl.storage-layout :refer [PBackingStore PBackingBlob PBackingLock
                                                  PBackingOpen PKeyPageBackingStore
                                                  PMultiWriteBackingStore PMultiReadBackingStore
                                                  -delete-store]]
            [konserve.utils :refer [async+sync *default-sync-translation*]]
            [konserve.store :as store]
            [superv.async :refer [go-try-]]
            [clj-rocksdb :as rocksdb]
            [boring.core :as boring]
            [konserve-rocksdb.legacy :as legacy]
            [replikativ.logging :as log]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io ByteArrayInputStream Closeable)
           (java.util Arrays)
           (org.rocksdb RocksDB RocksIterator WriteBatch WriteOptions)))

(set! *warn-on-reflection* 1)

;; Keys and values are boring (CBOR), :archival profile: no string references,
;; map keys sorted, so equal values encode to equal bytes. `compare-and-put!`
;; relies on that: it re-encodes the metadata it read and compares bytes.
;;
;; Up to 0.2.26 both were nippy. A store written then is converted when it is
;; opened, see `migrate-legacy!`.
(defn- encode ^bytes [x]
  (boring/encode x {:profile :archival}))

(defn- decode [^bytes ba]
  (boring/decode ba))

(def rocks-db-config
  {:key-encoder encode
   :key-decoder decode
   :val-encoder encode
   :val-decoder decode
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
  (let [encode-key (:key-encoder rdb)
        encode-val (:val-encoder rdb)]
    (with-open [wb (WriteBatch.)
                wo (WriteOptions.)]
      (doseq [[k v] (partition 2 puts)]
        (.put wb ^bytes (encode-key k) ^bytes (encode-val v)))
      (doseq [k deletes]
        (.delete wb ^bytes (encode-key k)))
      (.write ^RocksDB (:db rdb) wo wb))))

(defrecord RocksDBKV [store db key data]
  PBackingBlob
  (-sync [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (let [{:keys [header meta value]} @data
                       expected-revision (:expected-revision env)
                       meta-key (str key ".meta")
                       new-meta (dissoc @data :value)]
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
                       ;; is create-if-absent.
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
                                      {meta-key new-meta key (:value @data)})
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
                       (write-batch! db {:put [meta-key new-meta key (:value @data)]})))))))
  (-close [_ env]
    (if (:sync? env) (reset! data {}) (go-try- (reset! data {}))))
  (-get-lock [_ env]
    (if (:sync? env) true (go-try- true)))                       ;; May not return nil, otherwise eternal retries
  (-read-header [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (if-let [header (:header @data)]
                           header
                           (let [meta (rocksdb/get db (str key ".meta"))]
                             (swap! data merge meta)
                             ;; Remember it for a fenced `-sync`, and only for one.
                             ;; The read preceding a conditional write carries
                             ;; `:expected-revision` in its env, so we can tell —
                             ;; caching on every read would hold the metadata of
                             ;; every key a store ever touched.
                             (when (:expected-revision env)
                               (swap! (:read-cache store) assoc (str key ".meta") meta))
                             (:header meta))))))
  (-read-meta [_ _meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (if-let [header (:meta @data)]
                           header
                           (let [meta (rocksdb/get db (str key ".meta"))]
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
;; Stores written before boring
;;
;; 0.2.26 and earlier froze every key and value with nippy. A key is looked up
;; by its encoded bytes, so a store has to be in one encoding throughout; it
;; is converted, once, when it is opened. Every nippy-encoded key starts with
;; "NPY" and no boring-encoded one can, so the legacy keys are one contiguous
;; range of RocksDB's key order, and whether any remain is one seek.
;;
;; Each batch puts the converted entries and deletes the legacy ones in one
;; atomic write, so an interrupted migration leaves every entry in exactly one
;; encoding and the next open resumes where it stopped. A legacy entry that
;; cannot be read stops the migration with an error, its batch unwritten.
;;
;; A legacy entry in the encoding every release wrote is authoritative: it is
;; what the last release read. If its converted twin exists too, the legacy
;; one was written later (migration never leaves both), by an older release
;; opened on the converted store, and it replaces the twin.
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
  (let [prefix (legacy/legacy-prefix)]
    (with-open [^RocksIterator it (.newIterator raw)]
      (if cursor
        (do (.seek it cursor)
            (when (and (.isValid it) (Arrays/equals cursor (.key it)))
              (.next it)))
        (.seek it prefix))
      (loop [acc []]
        (let [valid? (.isValid it)]
          (when-not valid? (.status it))
          (if (and valid?
                   (< (count acc) migration-batch-size)
                   (legacy/legacy-bytes? (.key it)))
            (let [entry [(.key it) (.value it)]]
              (.next it)
              (recur (conj acc entry)))
            acc))))))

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
        (let [store-key (legacy/thaw k)
              _ (when-not (string? store-key)
                  (throw (ex-info "konserve-rocksdb: a legacy key is not a string"
                                  {:type :konserve-rocksdb/unreadable-legacy-entry
                                   :key store-key})))
              new-key (encode store-key)
              obsolete? (not (Arrays/equals k (legacy/released-key-bytes store-key)))
              superseded? (and obsolete?
                               (or (.contains written store-key)
                                   (some? (.get raw new-key))))]
          (when-not superseded?
            (.put wb new-key (encode (legacy/thaw v)))
            (.add written store-key))
          (.delete wb k)))
      (.write raw wo wb))))

(defn migrate-legacy!
  "Convert every nippy-encoded entry of the open database `rdb` to boring.
  Returns the number of legacy entries converted (0 for a store that has
  none, after one seek)."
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
                          {:msg "Converting a store written by konserve-rocksdb 0.2.26 or earlier from nippy to boring. Older releases cannot read it afterwards."}))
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
        encode (:key-encoder rdb)
        decode (:key-decoder rdb)]
    (with-open [^RocksIterator it (.newIterator raw)]
      (if (some? cursor)
        (let [^bytes after (encode cursor)]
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
            valid? (let [k (decode (.key it))]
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
  (-copy [_ from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (rocksdb/put @db to (rocksdb/get @db from)))))
  (-atomic-move [_ from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (write-batch! @db {:put [to (rocksdb/get @db from)] :delete [from]}))))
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
                                         (str store-key ".meta") {:header header :meta meta}])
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
                                     meta-data (get results (str store-key ".meta"))]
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
