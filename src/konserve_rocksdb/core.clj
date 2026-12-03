(ns konserve-rocksdb.core
  "Address globally aggregated immutable key-value stores(s)."
  (:require [konserve.impl.defaults :refer [connect-default-store]]
            [konserve.protocols :as protocols]
            [konserve.encryptor :refer [associated-data]]
            [konserve.impl.storage-layout :refer [PBackingStore PBackingBlob PBackingLock
                                                  PBackingOpen PKeyPageBackingStore
                                                  PMultiWriteBackingStore PMultiReadBackingStore
                                                  -delete-store header-size parse-header]]
            [konserve.utils :refer [async+sync *default-sync-translation*]]
            [konserve.store :as store]
            [superv.async :refer [go-try-]]
            [clojure.core.async :as async]
            [clj-rocksdb :as rocksdb]
            [konserve-rocksdb.legacy :as legacy]
            [replikativ.logging :as log]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io ByteArrayInputStream Closeable)
           (java.nio.charset StandardCharsets)
           (java.util Arrays ArrayList)
           (org.rocksdb OptimisticTransactionDB ReadOptions RocksDB RocksDBException
                        RocksIterator Status$Code Transaction WriteBatch WriteOptions)))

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
;; Up to 0.2.26 all three went through nippy, which was never needed. Those
;; entries are read where they are and replaced on the next write of their
;; key, see "Legacy entries" below.

(defn- encode-key
  "The RocksDB key for store key `k`: its UTF-8 bytes.

  It may not start with \"NPY\": that prefix is how a legacy (nippy) key is
  recognised, and reads, listing and `port!` rely on it naming legacy keys
  and nothing else. konserve never makes such a key (its store keys are
  lowercase hex UUIDs plus suffixes, see
  `konserve.impl.defaults/key->store-key`), so this refuses nothing in
  practice; it makes the invariant hold by construction rather than by
  konserve's naming."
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
  "`{:header :meta}` of a `.meta` entry."
  [^bytes entry]
  (when (< (alength entry) header-size)
    (throw (ex-info (str "konserve-rocksdb: a .meta entry is shorter than konserve's "
                         header-size "-byte header")
                    {:type :konserve-rocksdb/corrupt-meta-entry
                     :length (alength entry)})))
  {:header (Arrays/copyOfRange entry 0 (int header-size))
   :meta (Arrays/copyOfRange entry (int header-size) (alength entry))})

(def rocks-db-config
  {:key-encoder encode-key
   :key-decoder decode-key
   :val-encoder check-bytes
   :val-decoder identity
   ;; Opens an OptimisticTransactionDB, which is what a fenced write needs. It
   ;; costs nothing otherwise — an OptimisticTransactionDB IS a RocksDB, so
   ;; every other operation is unchanged.
   :transactional? true
   :create-if-missing? true})

(extend-protocol PBackingLock
  Boolean
  (-release [_ env]
    (if (:sync? env) nil (go-try- nil))))

;; ---------------------------------------------------------------------------
;; Raw access. Everything below works on RocksDB keys as bytes; clj-rocksdb's
;; encoders are only for callers of `rocks-db-config`.

(defn- raw ^RocksDB [backing]
  (:db @(:db backing)))

(defn- raw-get ^bytes [backing ^bytes k]
  (.get (raw backing) k))

(defn- present?
  "Is there an entry at `k`? Exact (RocksDB double-checks a may-exist with a
  read), and nothing of the value is copied out."
  [backing ^bytes k]
  (.keyExists (raw backing) k))

(defn- write!
  "`puts` ([key value] byte pairs) and `deletes` (keys) in one atomic write.
  Not `rocksdb/batch`: clj-rocksdb 0.1.36 gives each batch a `WriteOptions`
  it never closes, a native allocation per call."
  [backing puts deletes]
  (with-open [wb (WriteBatch.)
              wo (WriteOptions.)]
    (doseq [[^bytes k ^bytes v] puts]
      (.put wb k (check-bytes v)))
    (doseq [^bytes k deletes]
      (.delete wb k))
    (.write (raw backing) wo wb)))

(defn- fences
  "A check for `write-fenced!`: every [key expected] still holds `expected`
  (nil: absent)."
  [kvs]
  (fn [current]
    (every? (fn [[k ^bytes expected]]
              (let [^bytes v (current k)]
                (if expected (Arrays/equals v expected) (nil? v))))
            kvs)))

(def ^:private ^:const fenced-attempts 8)

(defn- write-fenced!
  "`puts` and `deletes` in one optimistic transaction that commits only if
  `check` holds. `check` is given a function from a key to its current bytes,
  read with `getForUpdate`, so nobody can write a key it read before the
  commit. True when it committed, false when the check failed.

  A commit can also fail with Busy or TryAgain when nobody wrote a fenced
  key: an optimistic transaction validates against the memtables only, and
  after a flush (automatic, or forced by `port!`'s compaction) the history it
  needs is gone (`max_write_buffer_size_to_maintain` is 0 by default). So a
  conflict is retried with a new transaction, which reads the keys again and
  checks them again against what the caller expects: a real write in between
  changes them and fails the check, a flush does not.

  The transaction API directly, not `rocksdb/compare-and-put!`: that compares
  one key and puts, and a write here also deletes the key's legacy entries,
  and a write over a legacy entry fences both the legacy key it read and the
  current key it must not find."
  [backing check puts deletes]
  (let [^OptimisticTransactionDB otdb (raw backing)
        attempt! (fn []
                   (with-open [wo (WriteOptions.)
                               ro (ReadOptions.)]
                     (let [^Transaction txn (.beginTransaction otdb wo)]
                       (try
                         ;; `getForUpdate`, so each read is a precondition of the
                         ;; commit: a write by anyone else to a fenced key in
                         ;; between fails the commit.
                         (if (check (fn [^bytes k] (.getForUpdate txn ro k true)))
                           (do (doseq [[^bytes k ^bytes v] puts]
                                 (.put txn k (check-bytes v)))
                               (doseq [^bytes k deletes]
                                 (.delete txn k))
                               (.commit txn)
                               :committed)
                           (do (.rollback txn) :refused))
                         (catch RocksDBException e
                           (.rollback txn)
                           (if (contains? #{Status$Code/Busy Status$Code/TryAgain}
                                          (some-> (.getStatus e) .getCode))
                             :conflict
                             (throw e)))
                         (finally (.close txn))))))]
    (loop [n 1]
      (case (attempt!)
        :committed true
        :refused false
        :conflict (if (< n fenced-attempts)
                    (recur (inc n))
                    ;; Writers kept winning the key; that is the refusal.
                    false)))))

;; ---------------------------------------------------------------------------
;; Legacy entries
;;
;; Up to 0.2.26 every key and value was nippy output. Such an entry is read
;; where it is and replaced on the next write of its key: read old, write new.
;; Nothing converts a store as a whole, and nothing has to; `port!` does it on
;; request.
;;
;; - Reads look up the current-format key first, and only when it has no
;;   complete pair the key's legacy keys (`konserve-rocksdb.legacy`, which
;;   decodes exactly what konserve-rocksdb froze and nothing else).
;; - Every write and delete of a key also deletes its legacy entries, value
;;   and `.meta`, in every legacy encoding, in the same atomic write. So once
;;   this release has written a key, its legacy entries are gone.
;; - A store opened without any legacy key never probes for one: no key can
;;   become legacy later, since nothing writes that format any more.
;;
;; A store key can have legacy entries in two encodings: `:released` (string
;; id 105, what nippy 3.1, 3.2 and 3.4 to 3.8 froze) and `:nippy-3-3` (id 96, what nippy
;; 3.3.x and 3.9+ freeze: unreleased builds of late 2023 to late 2025, and any
;; application that resolved a newer nippy than the release declared). Only
;; complete pairs count (see below). If both encodings hold one, the one whose
;; metadata has the later `:last-write` is read, value and metadata together.
;; When that cannot be told (no `:last-write`, or metadata konserve cannot
;; decode here), the released one is.
;;
;; An entry that cannot be decoded fails reads of its own key with
;; `:konserve-rocksdb/unreadable-legacy-entry` (and so a `multi-get` that
;; includes it); deleting or overwriting the key replaces it.

(defn- legacy-on? [backing]
  @(:legacy? backing))

(defn- any-legacy-key? [^RocksDB db]
  (with-open [^RocksIterator it (.newIterator db)]
    (.seek it (legacy/legacy-prefix))
    (when-not (.isValid it) (.status it))
    (boolean (and (.isValid it) (legacy/legacy-bytes? (.key it))))))

(defn- legacy-keys
  "Every legacy RocksDB key store key `sk` can have: value and `.meta`, in
  each encoding."
  [sk]
  (map second (concat (legacy/key-variants sk) (legacy/key-variants (str sk ".meta")))))

(defn- existing-legacy
  "[key bytes] of the legacy entries of the store keys `sks` that exist."
  [backing sks]
  (if (legacy-on? backing)
    (let [db (raw backing)]
      (into []
            (keep (fn [^bytes k] (when-some [v (.get db k)] [k v])))
            (mapcat legacy-keys sks)))
    []))

(defn- legacy-deletes
  "The legacy keys of `sks` to delete in a write of them: those that exist,
  checked without reading them. Not every possible one: a delete of a key
  that is not there still leaves a tombstone, and the legacy range is what a
  store's open seeks through."
  [backing sks]
  (if (legacy-on? backing)
    (filterv #(present? backing %) (mapcat legacy-keys sks))
    []))

(defn- legacy-entry?
  "Is there a legacy entry at `lk` that is not a frozen nil (which read as
  absent under nippy too)? Copies at most five bytes of it."
  [backing ^bytes lk]
  (let [buf (byte-array 5)
        n (.get (raw backing) lk buf)]
    (cond
      (neg? n) false
      (not= n 5) true
      :else (not (legacy/frozen-nil? buf)))))

;; A store key EXISTS when it has both a value and a `.meta` entry from the
;; same write: both current, or both legacy in one encoding. Anything else is
;; an orphan, and reads, existence checks, `multi-get` and listing all treat
;; it as absent, as 0.2.26 did. Orphans are real: releases up to 0.2.24
;; deleted only the value on `dissoc`, leaving the legacy `.meta`; a backup
;; copy (`<key>.backup`) has a value and no `.meta`.

(defn- raw-complete? [backing ^String sk]
  (and (present? backing (encode-key (str sk ".meta")))
       (present? backing (encode-key sk))))

(defn- legacy-pairs
  "The legacy encodings in which `sk` has both a value and a `.meta` entry,
  preferred first."
  [backing ^String sk]
  (if (legacy-on? backing)
    (into []
          (keep (fn [[enc ^bytes vk]]
                  (let [mk (legacy/key-bytes enc (str sk ".meta"))]
                    (when (and mk (legacy-entry? backing vk) (legacy-entry? backing mk))
                      enc))))
          (legacy/key-variants sk))
    []))

;; `port!` is the one writer that does not take konserve's per-key lock, so
;; a read can interleave with it. It only ever moves a complete legacy pair
;; to the current format with the same bytes, in one transaction, so every
;; look below that misses in the legacy format looks in the current one
;; again: the key may have moved in between, never back.

(defn- blob-exists? [backing ^String sk]
  (or (raw-complete? backing sk)
      (and (legacy-on? backing)
           (or (boolean (seq (legacy-pairs backing sk)))
               (raw-complete? backing sk)))))

(defn- last-write
  "`:last-write` of a candidate's metadata, if konserve's decoding of it here
  succeeds."
  [backing sk {:keys [header meta]}]
  (when-let [decode-meta @(:meta-decoder backing)]
    (try
      (let [lw (:last-write (decode-meta header meta sk))]
        (when (inst? lw) (inst-ms lw)))
      (catch Exception _ nil))))

(defn- newest
  "Of complete legacy candidates in preference order, the one with the later
  `:last-write`; the first when that cannot be told for all of them."
  [backing sk candidates]
  (let [lws (mapv #(last-write backing sk %) candidates)]
    (if (every? some? lws)
      (nth candidates (reduce (fn [best i] (if (> (long (lws i)) (long (lws best))) i best))
                              0 (range (count candidates))))
      (first candidates))))

(defn- resolve-legacy
  "Of `sk`'s complete legacy pairs, the one to read: {:source encoding,
  :header, :meta, :fence [rocksdb-key bytes-read]}, or nil. Incomplete twins
  are orphans and never chosen, so a value always comes with its own
  metadata. ::moved when an entry `legacy-pairs` saw is gone by the time it
  is read: `port!` moved the key, and choosing among the twins that are left
  could pick another write than the one it moved."
  [backing ^String sk]
  (let [mk (str sk ".meta")
        pairs (legacy-pairs backing sk)
        candidates (into []
                         (keep (fn [enc]
                                 (let [lk (legacy/key-bytes enc mk)]
                                   (when-some [ba (raw-get backing lk)]
                                     (assoc (legacy/decode-meta ba sk lk) :source enc :fence [lk ba])))))
                         pairs)]
    (cond
      (< (count candidates) (count pairs)) ::moved
      (empty? candidates) nil
      (= 1 (count candidates)) (first candidates)
      :else (newest backing sk candidates))))

(def ^:private ^:const resolve-attempts 8)

(defn- resolve-meta
  "Where store key `sk`'s metadata is and what it holds: nil when it has no
  complete pair, else {:source :raw or a legacy encoding, :header, :meta,
  :fence [rocksdb-key bytes-read]}."
  [backing ^String sk]
  (let [resolve-raw (fn []
                      (let [rk (encode-key (str sk ".meta"))
                            entry (raw-get backing rk)]
                        (when (and entry (present? backing (encode-key sk)))
                          (assoc (split-meta-entry entry) :source :raw :fence [rk entry]))))]
    (loop [attempt 1]
      (let [r (or (resolve-raw)
                  (when (legacy-on? backing)
                    (or (resolve-legacy backing sk)
                        ;; `port!` may have moved it between the two looks.
                        (resolve-raw))))]
        (if (and (= ::moved r) (< attempt resolve-attempts))
          (recur (inc attempt))
          (when-not (= ::moved r) r))))))

(defn- read-value-from
  "Store key `sk`'s value from where `r` (a `resolve-meta` result) found its
  metadata, so value and metadata come from the same write.

  The value is read after the metadata, so `port!` can move a legacy pair in
  between; then the legacy value is gone. `port!` copies the bytes as they
  are, so if the current pair holds the header and meta that were read, it
  is the same write and its value is returned. The current value and `.meta`
  are read in one multi-get, so they come from one point in time: konserve's
  per-key lock keeps single-key writes out during this read, but not
  `multi-assoc`/`multi-dissoc`, and not `port!`. A key deleted meanwhile reads
  as nil, as a deleted current key does; any other change fails the read
  with `:konserve-rocksdb/changed-while-read` instead of returning a value
  from another write."
  ^bytes [backing ^String sk {:keys [source header meta]}]
  (case source
    nil nil
    :raw (raw-get backing (encode-key sk))
    (let [lk (legacy/key-bytes source sk)]
      (if-some [ba (raw-get backing lk)]
        (legacy/decode-value ba sk lk)
        (let [^java.util.Collection ks [(encode-key sk) (encode-key (str sk ".meta"))]
              [^bytes v ^bytes entry] (vec (.multiGetAsList (raw backing) (ArrayList. ks)))
              now (when (and v entry) (split-meta-entry entry))]
          (cond
            (and now
                 (Arrays/equals ^bytes header ^bytes (:header now))
                 (Arrays/equals ^bytes meta ^bytes (:meta now)))
            v
            (and (nil? v) (nil? entry) (not (blob-exists? backing sk))) nil
            :else
            (throw (ex-info (str "konserve-rocksdb: " (pr-str sk) " changed while it was read")
                            {:type :konserve-rocksdb/changed-while-read :store-key sk}))))))))

(defn- current-pair
  "Store key `sk`'s metadata (as `resolve-meta`) with its `:value`, or nil."
  [backing ^String sk]
  (when-let [m (resolve-meta backing sk)]
    (assoc m :value (read-value-from backing sk m))))

(defn- copy-value
  "Store key `sk`'s value for a backup copy: the current one when the key
  has a complete current pair (one read and one existence check, the common
  case), else that of its complete legacy pair."
  ^bytes [backing ^String sk]
  (let [v (raw-get backing (encode-key sk))]
    (if (and v (present? backing (encode-key (str sk ".meta"))))
      v
      (when (legacy-on? backing)
        ;; `current-pair` looks in the current format again after the
        ;; legacy one, so a key `port!` moves meanwhile is still found.
        (:value (current-pair backing sk))))))

;; ---------------------------------------------------------------------------
;; Blobs

(defn- load-meta!
  "Resolve `key`'s metadata into the blob's `data`, remembering its source so
  the value is read from the same write."
  [backing key data env]
  (let [r (resolve-meta backing key)]
    (swap! data merge (select-keys r [:header :meta]) {:source (:source r ::none)})
    ;; Remember what was read for a fenced `-sync`, and only for one. The read
    ;; preceding a conditional write carries `:expected-revision` in its env,
    ;; so we can tell — caching on every read would hold the metadata of every
    ;; key a store ever touched. The raw bytes, in whichever format they came,
    ;; since that is what the fence compares.
    (when (:expected-revision env)
      (swap! (:read-cache backing) assoc key
             (if r
               (let [[k bytes] (:fence r)]
                 {:key k :bytes bytes :source (:source r)
                  ;; What `port!` would turn this legacy entry into.
                  :converted (when-not (= :raw (:source r))
                               (try (meta-entry (:header r) (:meta r))
                                    (catch clojure.lang.ExceptionInfo _ nil)))})
               ::absent)))
    r))

(defn- blob-value [backing key data]
  (or (:value @data)
      (let [_ (when-not (contains? @data :source) (load-meta! backing key data {}))
            {:keys [source header meta]} @data
            value (read-value-from backing key
                                   {:source (when-not (= ::none source) source)
                                    :header header :meta meta})]
        (swap! data assoc :value value)
        value)))

(defrecord RocksDBKV [store key data]
  PBackingBlob
  (-sync [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (let [{:keys [header meta value]} @data
                       expected-revision (:expected-revision env)
                       rk-meta (encode-key (str key ".meta"))]
                   (when (and header meta value)
                     (let [puts [[rk-meta (meta-entry header meta)]
                                 [(encode-key key) value]]]
                       (if expected-revision
                       ;; FENCED. konserve has already compared the revision it read
                       ;; against the caller's; the transaction closes the window
                       ;; BETWEEN that read and this write, which is the half no
                       ;; counter can do. Both together are the compare-and-set.
                       ;;
                       ;; The fence is on the META entry, because that is where the
                       ;; revision lives — the bytes `-read-header` read, in whichever
                       ;; format. Over a legacy entry it reads the legacy key and the
                       ;; current `.meta` key, and holds when either
                       ;;   - the legacy entry is unchanged and no current one exists, or
                       ;;   - the legacy entry is gone and the current one holds exactly
                       ;;     the header and meta bytes that were read: `port!` (or
                       ;;     anything) rewrote the same write in the new format.
                       ;; The second is sound because konserve's metadata changes on
                       ;; every write (`:revision`, `:last-write`): equal bytes are the
                       ;; same write, which is all a fence on the raw entry checks too.
                       ;; Every write of a key deletes its legacy entries, so any other
                       ;; write in between fails it. The new entries and the legacy
                       ;; deletes are in the one transaction, so a fenced write cannot
                       ;; leave the metadata ahead of the value, or a legacy twin behind.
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
                               read (get @cache key ::absent)
                               check (cond
                                       (= ::absent read) (fences [[rk-meta nil]])
                                       (= :raw (:source read)) (fences [[(:key read) (:bytes read)]])
                                       :else (let [{:keys [key bytes converted]} read
                                                   ^bytes converted converted]
                                               (fn [current]
                                                 (let [^bytes lv (current key)
                                                       ^bytes rm (current rk-meta)]
                                                   (or (and (Arrays/equals lv ^bytes bytes) (nil? rm))
                                                       (and (nil? lv) (some? converted)
                                                            (Arrays/equals rm converted)))))))]
                           (try
                             (when-not (write-fenced! store check puts (legacy-deletes store [key]))
                               (throw (ex-info (str "Conditional write rejected: the stored metadata is "
                                                    "not the one this write was derived from.")
                                               {:type :konserve/revision-mismatch
                                                :key key
                                                :expected expected-revision})))
                             (finally
                             ;; Whatever happened, this read is spent.
                               (swap! cache dissoc key))))
                       ;; One write, like the fenced one: as two puts, a delete
                       ;; between them (`multi-dissoc` takes no per-key lock), or
                       ;; a crash, left a value without its metadata.
                         (write! store puts (legacy-deletes store [key])))))))))
  (-close [_ env]
    (if (:sync? env) (reset! data {}) (go-try- (reset! data {}))))
  (-get-lock [_ env]
    (if (:sync? env) true (go-try- true)))                       ;; May not return nil, otherwise eternal retries
  (-read-header [_ env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (or (:header @data)
                             (:header (load-meta! store key data env))))))
  (-read-meta [_ _meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (or (:meta @data)
                             (:meta (load-meta! store key data env))))))
  (-read-value [_ _meta-size env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (blob-value store key data))))
  (-read-binary [_ _meta-size locked-cb env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (locked-cb {:input-stream (ByteArrayInputStream. (blob-value store key data))
                                     :size         nil}))))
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
;; Listing
;;
;; RocksDB's bytewise order puts the legacy keys (all "NPY...") between the
;; current ones that sort below "N" (store keys starting with a digit) and
;; above it (starting with a-f). A listing walks that physical order once and
;; names each entry by its store key: a current key as it is, a legacy key
;; decoded. Current keys are listed as they are, artifacts included, as
;; before: konserve skips its own. A legacy key is listed only at the value
;; of its store key's first complete legacy pair (value and `.meta` in one
;; encoding), and only when the store key has no current value, which would
;; be listed already; legacy orphans are not listed, as they are absent to
;; reads.
;; Each of those decisions depends only on the store, not on where a page
;; starts, so pages compose: every key is listed once, at one fixed position.
;;
;; The cursor is that position: the last listed RocksDB key, as the store key
;; for a current key, and as "NPY:" + hex for a legacy one, which no store key
;; can look like (`encode-key` refuses the prefix). A page seeks to it and
;; continues after it, also when it has been deleted since.
;;
;; Pages are fresh iterators, not one snapshot, as before. A key written
;; during a scan can be missed or listed twice by that scan, and that
;; includes a legacy key whose first write moves it from the legacy range to
;; its current position. A key nobody writes during the scan is listed
;; exactly once.

(defn- listed-name
  "The store key listed for RocksDB key `k`, or nil when `k` is not listed
  at its position."
  [backing ^bytes k]
  (if (legacy/legacy-bytes? k)
    (let [sk (try (legacy/decode-key k)
                  (catch clojure.lang.ExceptionInfo e
                    (log/warn :konserve-rocksdb/unlisted-legacy-key
                              {:msg "A legacy key that cannot be decoded is left out of the listing."
                               :raw-key (legacy/hex k) :error (ex-message e)})
                    nil))]
      ;; Listed where the first complete legacy pair's value is, and only
      ;; when the key has no current value: a current key is listed where it
      ;; is (as every current key is, complete or not), so this one would
      ;; name it twice.
      (when (and sk
                 (not (str/ends-with? sk ".meta"))
                 (not (str/starts-with? sk "NPY"))
                 (not (present? backing (encode-key sk))))
        (when-let [enc (first (legacy-pairs backing sk))]
          (when (Arrays/equals k (legacy/key-bytes enc sk))
            sk))))
    (let [sk (decode-key k)]
      (when-not (str/ends-with? sk ".meta") sk))))

(defn- position->cursor ^String [^bytes k]
  (if (legacy/legacy-bytes? k)
    (str "NPY:" (legacy/hex k))
    (decode-key k)))

(defn- cursor->position ^bytes [^String cursor]
  (if (str/starts-with? cursor "NPY:")
    (let [h (subs cursor 4)]
      (byte-array (map #(unchecked-byte (Integer/parseInt (subs h % (+ % 2)) 16))
                       (range 0 (count h) 2))))
    (.getBytes cursor StandardCharsets/UTF_8)))

(defn- key-page
  "At most `limit` of the store keys `-keys` lists, in the order above,
  starting after `cursor` (nil starts at the first key). The cursor returned
  is the position of the page's last key, or nil when the database has no
  key after it.

  A raw iterator rather than `rocksdb/iterator`, which decodes every value it
  passes: a page needs keys only, and a value is a whole blob."
  [backing cursor limit]
  (with-open [^RocksIterator it (.newIterator (raw backing))]
    (if (some? cursor)
      (let [after (cursor->position cursor)]
        (.seek it after)
        (when (and (.isValid it) (Arrays/equals after (.key it)))
          (.next it)))
      (.seekToFirst it))
    (loop [ks [] ^bytes pos nil]
      (let [valid? (.isValid it)]
        ;; An iterator also stops on an I/O error; `status` throws it, so a
        ;; failed seek or step is not mistaken for the end of the keys and a
        ;; sweep does not end early, reporting success.
        (when-not valid? (.status it))
        (cond
          (= limit (count ks)) {:keys ks :cursor (when valid? (position->cursor pos))}
          valid? (let [k (.key it)
                       sk (listed-name backing k)]
                   (.next it)
                   (if sk
                     (recur (conj ks sk) k)
                     (recur ks pos)))
          :else {:keys ks :cursor nil})))))

;; ---------------------------------------------------------------------------
;; port!

(def ^:private ^:const port-attempts 16)

(defn- port-key!
  "Rewrite store key `sk`'s legacy entries in the current format, in one
  transaction that also deletes them, fenced on every entry it read so a
  concurrent write of the key wins. Returns
    :ported      a complete legacy pair was rewritten
    :superseded  the key has a complete current pair, which reads already
                 prefer; its legacy entries were only deleted
    :orphan      no complete pair anywhere (a `.meta` a 0.2.24 `dissoc` left,
                 a stray backup value): its legacy entries were deleted,
                 since nothing could read them
    nil          nothing legacy was left"
  [backing ^String sk]
  (loop [attempt 1]
    (let [legacy (existing-legacy backing [sk])]
      (when (seq legacy)
        (let [rk (encode-key sk)
              rk-meta (encode-key (str sk ".meta"))
              raw-val (raw-get backing rk)
              raw-meta (raw-get backing rk-meta)
              ;; A write landing meanwhile can make the read fail with
              ;; changed-while-read (or show the key moved); then try again,
              ;; and the next look finds the write.
              pair (when-not (and raw-val raw-meta)
                     (try
                       (let [m (resolve-legacy backing sk)]
                         (if (= ::moved m)
                           ::retry
                           (when m (assoc m :value (read-value-from backing sk m)))))
                       (catch clojure.lang.ExceptionInfo e
                         (if (= :konserve-rocksdb/changed-while-read (:type (ex-data e)))
                           ::retry
                           (throw e)))))]
          (if (= ::retry pair)
            (if (< attempt port-attempts)
              (recur (inc attempt))
              (throw (ex-info "konserve-rocksdb: port! kept conflicting with writes of a key"
                              {:type :konserve-rocksdb/port-conflict :store-key sk})))
            (let [outcome (cond (and raw-val raw-meta) :superseded
                                (and pair (:value pair)) :ported
                                :else :orphan)
                  puts (if (= :ported outcome)
                         [[rk-meta (meta-entry (:header pair) (:meta pair))] [rk (:value pair)]]
                         [])]
              (cond
                (write-fenced! backing (fences (into [[rk raw-val] [rk-meta raw-meta]] legacy))
                               puts (mapv first legacy))
                outcome
                (< attempt port-attempts) (recur (inc attempt))
                :else (throw (ex-info "konserve-rocksdb: port! kept conflicting with writes of a key"
                                      {:type :konserve-rocksdb/port-conflict :store-key sk}))))))))))

(defn- legacy-key-batch
  "Up to 1000 legacy RocksDB keys after `cursor`, or from the first."
  [backing ^bytes cursor]
  (with-open [^RocksIterator it (.newIterator (raw backing))]
    (if cursor
      (do (.seek it cursor)
          (when (and (.isValid it) (Arrays/equals cursor (.key it)))
            (.next it)))
      (.seek it (legacy/legacy-prefix)))
    (loop [acc []]
      (let [valid? (.isValid it)]
        (when-not valid? (.status it))
        (if (and valid? (< (count acc) 1000) (legacy/legacy-bytes? (.key it)))
          (let [k (.key it)] (.next it) (recur (conj acc k)))
          acc)))))

;; ---------------------------------------------------------------------------
;; Backing

;; A RocksDB database always has a CURRENT file. The directory alone says
;; nothing: it can be empty, or hold something else.
(defn- database-exists? [path]
  (.exists (io/file path "CURRENT")))

(defn- open-db!
  "Open the database at `path` into the backing, and note whether it holds
  legacy entries (one seek)."
  [backing path]
  (let [rdb (rocksdb/create-db path rocks-db-config)
        legacy? (try (any-legacy-key? (:db rdb))
                     (catch Throwable t (.close ^Closeable rdb) (throw t)))]
    (reset! (:legacy? backing) legacy?)
    (when legacy?
      (log/info :konserve-rocksdb/legacy-entries
                {:msg (str "This store holds entries written by konserve-rocksdb 0.2.26 or earlier. "
                           "They are read as they are and rewritten in the current format when "
                           "their key is written; konserve-rocksdb.core/port! rewrites all of them.")
                 :path path}))
    (reset! (:db backing) rdb)))

(defrecord RocksDBStore [path db read-cache legacy? meta-decoder]
  ;; RocksDB evaluates the comparison — a fenced write runs inside an
  ;; optimistic transaction whose commit fails if anyone wrote a compared key in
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
                (go-try- (RocksDBKV. this store-key (atom {})))))
  ;; Both entries of the blob, in both formats. Deleting only the value left
  ;; the `.meta` entry behind for good: no listing shows it, so nothing could
  ;; reclaim it.
  (-delete-blob [this store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (write! this [] (into [(encode-key store-key)
                                                (encode-key (str store-key ".meta"))]
                                               (legacy-deletes this [store-key]))))))
  ;; A miss also drops any fenced read remembered for the key. A fenced
  ;; create-if-absent never reads (konserve probes here, finds nothing, and
  ;; goes straight to `-sync`), so an entry left by an earlier fenced read
  ;; that never reached `-sync` (the read threw, or konserve's revision check
  ;; refused it) would make it fence on stale bytes. konserve's per-key lock
  ;; keeps this from racing the fenced operation it belongs to.
  (-blob-exists? [this store-key env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (or (blob-exists? this store-key)
                             (do (swap! read-cache dissoc store-key) false)))))
  ;; A copy of an absent key leaves `to` absent. Under nippy this put a frozen
  ;; nil, which read back as absent too. Only the value is copied, as before.
  ;;
  ;; konserve copies a key to its backup before writing it. A legacy value
  ;; that cannot be decoded has no current-format copy, and refusing would
  ;; refuse the write that replaces it, so there is no backup then: the write
  ;; itself is one atomic batch either way.
  (-copy [this from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (let [v (try (copy-value this from)
                                      (catch clojure.lang.ExceptionInfo e
                                        (if (= :konserve-rocksdb/unreadable-legacy-entry
                                               (:type (ex-data e)))
                                          (do (log/warn :konserve-rocksdb/no-backup-of-unreadable-entry
                                                        {:store-key from :error (ex-message e)})
                                              nil)
                                          (throw e))))
                               rk (encode-key to)]
                           (write! this
                                   (if v [[rk v]] [])
                                   (cond-> (legacy-deletes this [to]) (nil? v) (conj rk)))))))
  ;; Only `:in-place? false` moves: konserve writes the whole blob under a
  ;; staging key and moves it over the target, as the file store renames a
  ;; file. So both entries move, in one write that also deletes both keys'
  ;; legacy entries. Up to this release only the value moved, which left the
  ;; target's old `.meta` beside the new value; deleting a legacy `.meta`
  ;; without writing one would have made that worse.
  (-atomic-move [this from to env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (let [pair (current-pair this from)
                               rk (encode-key to)
                               rk-meta (encode-key (str to ".meta"))
                               deletes (into [(encode-key from) (encode-key (str from ".meta"))]
                                             (legacy-deletes this [from to]))]
                           (if (:value pair)
                             (write! this
                                     [[rk (:value pair)]
                                      [rk-meta (if (= :raw (:source pair))
                                                 (second (:fence pair))
                                                 (meta-entry (:header pair) (:meta pair)))]]
                                     deletes)
                             (write! this [] (into deletes [rk rk-meta])))))))
  (-migratable [_ _key _store-key env]
    (if (:sync? env) nil (go-try- nil)))
  (-migrate [_backing _migration-key _key-vec _serializer _read-handlers _write-handlers env]
    (if (:sync? env) nil (go-try- nil)))
  (-handle-foreign-key [_ _migration-key _serializer _read-handlers _write-handlers env]
    (if (:sync? env) nil (go-try- nil)))
  ;; RocksDB's `create_if_missing` makes only the LAST directory of the path,
  ;; so `a/b` with no `a` failed with "While mkdir if missing: ... No such
  ;; file or directory". The parents are made here, as the file backend does.
  (-create-store [this env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (some-> (io/file path) .getAbsoluteFile .getParentFile .mkdirs)
                         (open-db! this path))))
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
  (-keys [this env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (loop [cursor nil acc []]
                           (let [{ks :keys next-cursor :cursor} (key-page this cursor 1000)
                                 acc (into acc ks)]
                             (if next-cursor (recur next-cursor acc) acc))))))

  ;; One page of what `-keys` lists, so `konserve.gc/sweep!` reads key
  ;; metadata a page at a time. Batch deletion needs nothing here: konserve
  ;; derives it from `-multi-delete-blobs` below for an in-place store.
  PKeyPageBackingStore
  (-key-page-blobs [this cursor env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (key-page this cursor (:limit env 1000)))))

  ;; `-create-store` also OPENS the database handle, so an existing store needs
  ;; this to get one: `connect-default-store` calls `-create-store` only for a
  ;; missing store. Without it, every operation on a reopened store reaches a
  ;; nil handle.
  PBackingOpen
  (-open-store [this env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try- (open-db! this path))))

  PMultiWriteBackingStore
  (-multi-write-blobs [this store-key-values env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-key-values)
                   {}
                   ;; One batch: both entries of every key, and the deletes of
                   ;; their legacy entries.
                   (let [puts (mapcat (fn [[store-key {:keys [header meta value]}]]
                                        [[(encode-key store-key) value]
                                         [(encode-key (str store-key ".meta")) (meta-entry header meta)]])
                                      store-key-values)]
                     (write! this puts (legacy-deletes this (map first store-key-values)))
                     (into {} (map (fn [[store-key _]] [store-key true]) store-key-values)))))))

  (-multi-delete-blobs [this store-keys env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-keys)
                   {}
                   ;; Which keys existed is only the answer; both entries of
                   ;; EVERY requested key are deleted, in both formats. konserve's
                   ;; batch deletion reports each key it hands here as deleted,
                   ;; and a `.meta` entry can outlive its value (a `-delete-blob`
                   ;; before it deleted both), so skipping absent values would
                   ;; leave it.
                   (let [existing-keys (into #{} (filter #(blob-exists? this %)) store-keys)
                         deletes (into (into [] (mapcat (fn [store-key]
                                                          [(encode-key store-key)
                                                           (encode-key (str store-key ".meta"))]))
                                             store-keys)
                                       (legacy-deletes this store-keys))]
                     (write! this [] deletes)
                     (into {} (map (fn [k] [k (contains? existing-keys k)]) store-keys)))))))

  PMultiReadBackingStore
  (-multi-read-blobs [this store-keys env]
    (async+sync (:sync? env) *default-sync-translation*
                (go-try-
                 (if (empty? store-keys)
                   {}
                   ;; Current entries in one multi-get, as blobs with their data.
                   ;; A key with a complete legacy pair instead gets a blob that
                   ;; resolves it when read. A key with neither is absent, orphans
                   ;; included. A legacy entry that cannot be decoded throws when
                   ;; its blob is read, which fails konserve's whole multi-get: it
                   ;; is not left out, since that would report stored data as
                   ;; missing.
                   (let [all-keys (ArrayList. ^java.util.Collection
                                   (mapcat (fn [k] [(encode-key k) (encode-key (str k ".meta"))])
                                           store-keys))
                         results (vec (.multiGetAsList (raw this) all-keys))]
                     (reduce (fn [acc [i store-key]]
                               (let [value (results (* 2 i))
                                     entry (results (inc (* 2 i)))]
                                 (cond
                                   (and value entry)
                                   (assoc acc store-key
                                          (RocksDBKV. this store-key
                                                      (atom (assoc (split-meta-entry entry)
                                                                   :value value :source :raw))))

                                   ;; Looking at the current format again: `port!` may
                                   ;; have moved the key since the multi-get.
                                   (and (legacy-on? this)
                                        (or (seq (legacy-pairs this store-key))
                                            (raw-complete? this store-key)))
                                   (assoc acc store-key (RocksDBKV. this store-key (atom {})))

                                   :else acc)))
                             {}
                             (map-indexed vector store-keys))))))))

(defn- -port!
  [backing]
  (loop [cursor nil counts {:ported 0 :superseded 0 :orphans-deleted 0} failed []]
    (let [batch (legacy-key-batch backing cursor)]
      (if (empty? batch)
        (do (when (pos? (reduce + (vals counts)))
              ;; Every rewrite left tombstones in the legacy range, which a
              ;; later open's seek and every listing would step over until
              ;; RocksDB compacts them on its own schedule.
              (.compactRange (raw backing) (legacy/legacy-prefix) (byte-array [78 80 90])))
            (when (and (empty? failed) (not (any-legacy-key? (raw backing))))
              (reset! (:legacy? backing) false))
            (assoc counts :failed failed))
        (let [[counts failed]
              (reduce (fn [[counts failed] ^bytes k]
                        (try
                          (let [sk (legacy/decode-key k)
                                base (if (str/ends-with? sk ".meta")
                                       (subs sk 0 (- (count sk) 5))
                                       sk)
                                outcome (port-key! backing base)]
                            [(case outcome
                               :ported (update counts :ported inc)
                               :superseded (update counts :superseded inc)
                               :orphan (update counts :orphans-deleted inc)
                               nil counts)
                             failed])
                          (catch clojure.lang.ExceptionInfo e
                            [counts (conj failed {:raw-key (legacy/hex k)
                                                  :store-key (:store-key (ex-data e))
                                                  :error (ex-message e)})])))
                      [counts failed]
                      batch)]
          (recur (peek batch) counts failed))))))

(defn port!
  "Rewrite every remaining legacy (nippy) entry of `store`, a connected
  konserve-rocksdb store, in the current format. Optional: reads and writes
  work without it. Each store key is one transaction, fenced against
  concurrent writes, so it can run while the store is in use; keys stream in
  batches of 1000, so memory stays bounded.

  Returns {:ported n, :superseded n, :orphans-deleted n, :failed [...]}:
  - ported: store keys whose complete legacy pair was rewritten;
  - superseded: keys that already had a current pair, so their legacy
    entries were only deleted;
  - orphans-deleted: keys with legacy entries but no complete pair anywhere
    (a `.meta` a 0.2.24 `dissoc` left, a stray backup value), deleted since
    nothing can read them;
  - failed: [{:raw-key :store-key :error}] for entries that cannot be decoded,
    left as they are.
  Afterwards the legacy key range is compacted, so the tombstones do not slow
  later opens and listings, and once nothing legacy is left the store stops
  probing for it.

  Concurrency: it does not take konserve's per-key locks, and needs none.
  Writes, deletes and fenced writes of a key it is moving either win its
  fenced transaction or see the key already moved (see `-sync`); reads that
  interleave with it find the moved pair, which holds the same bytes. A key
  LISTING taken while it runs can miss a key or name one twice, since keys
  move from the legacy range to the current one in between pages. konserve's
  GC is unaffected: a key it does not see is not swept, and deleting a key
  twice is harmless."
  [store]
  (-port! (or (:backing store) store)))

(defn- meta-decoder
  "Decodes a blob's metadata the way konserve's read path does, for telling
  which of two legacy twins was written last."
  [{:keys [serializers read-handlers config]}]
  (fn [^bytes header ^bytes meta store-key]
    (let [[version serializer compressor encryptor] (parse-header header serializers)
          enc (encryptor (:encryptor config))
          plain (protocols/-decrypt enc meta (associated-data version store-key :meta) {:sync? true})]
      (with-open [in (ByteArrayInputStream. ^bytes plain)]
        (protocols/-deserialize (compressor serializer) read-handlers in)))))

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
        backing (RocksDBStore. path (atom nil) (atom {}) (atom false) (atom nil))
        store-config (merge {:default-serializer :FressianSerializer
                             :buffer-size        (* 1024 1024)}
                            (dissoc params :opts :config)
                            {:path   path
                             :opts   complete-opts
                             :config (merge {:sync-blob? true
                                             :in-place? true
                                             :lock-blob? true}
                                            config)})
        ;; The backing decodes metadata only to order legacy twins, with the
        ;; store's own serializers, handlers and encryptor. It is attached
        ;; after connecting, and nothing reads a key before: connecting calls
        ;; only `-store-exists?` and `-open-store`/`-create-store`, whose
        ;; `open-db!` seeks once for a legacy key and reads none.
        attach (fn [s]
                 (when (map? s) (reset! (:meta-decoder backing) (meta-decoder s)))
                 s)
        connected (connect-default-store backing store-config)]
    (if (:sync? complete-opts)
      (attach connected)
      (async/go (attach (async/<! connected))))))

(defn delete-rocksdb-store [path & {:keys [opts]}]
  (let [complete-opts (merge {:sync? true} opts)
        backing (RocksDBStore. path (atom nil) (atom {}) (atom false) (atom nil))]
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
