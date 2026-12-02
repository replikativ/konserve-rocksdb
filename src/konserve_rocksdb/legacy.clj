(ns konserve-rocksdb.legacy
  "Reads the keys and values konserve-rocksdb 0.2.26 and earlier wrote with
  nippy, for the one-way conversion in `konserve-rocksdb.core/migrate-legacy!`.

  Every RocksDB key and value was `taoensso.nippy/freeze` output then, and
  what was frozen is narrow: a key is a string; a value entry is a byte array,
  or nil where a backup copied an absent key; a `.meta` entry is a map of
  `:header` and `:meta` byte arrays. Thawing goes through nippy 3.10.0 (the
  release that fixes GHSA-3j76-gphv-mwch) with an EMPTY Serializable
  allowlist, and every result is checked against exactly those types.
  Anything else aborts the conversion before its batch is written.

  The allowlist covers Java serialization only. nippy also thaws Clojure
  records and deftypes by calling the named class's factory or constructor,
  and the type checks run after `thaw` returns, so they reject such an entry
  but cannot stop that call. The bytes come from the store being opened."
  (:require [taoensso.nippy :as nippy])
  (:import (java.nio.charset StandardCharsets)
           (java.util Arrays)))

(set! *warn-on-reflection* true)

(def ^:private ^"[B" head-sig
  "The first three bytes of nippy's header. A fourth names compressor and
  encryptor."
  (.getBytes "NPY" StandardCharsets/US_ASCII))

(defn legacy-bytes?
  "Does `ba` start with nippy's header signature, \"NPY\"? Every legacy key
  does. No current key can, `konserve-rocksdb.core/encode-key` refuses one, so
  in RocksDB's bytewise order the legacy keys are exactly the keys with this
  prefix: one contiguous range."
  [^bytes ba]
  (and (some? ba)
       (>= (alength ba) (alength head-sig))
       (Arrays/equals ba 0 (alength head-sig) head-sig 0 (alength head-sig))))

(defn legacy-prefix
  "The bytes every legacy key starts with."
  ^bytes []
  (aclone head-sig))

(defn- hex [^bytes ba]
  (apply str (map #(format "%02x" (bit-and (long %) 0xff)) ba)))

(defn- unreadable [what ^bytes raw-key detail]
  (throw (ex-info (str "konserve-rocksdb: cannot convert a legacy (nippy) entry: " what
                       ". Nothing in this batch was written; the store is unchanged from"
                       " the last completed batch, and opening it will retry.")
                  (merge {:type :konserve-rocksdb/unreadable-legacy-entry
                          :raw-key (some-> raw-key hex)}
                         detail))))

(def ^:private thaw-opts
  ;; No class may be thawed through Java serialization: konserve-rocksdb never
  ;; froze a Serializable object. A disallowed one thaws to a
  ;; `{:nippy/unthawable ...}` map, which the type checks below reject.
  {:serializable-allowlist #{}})

(defn- thaw
  "nippy's thaw of `ba`, refusing every envelope but the two nippy's defaults
  wrote, uncompressed (header byte 0) and LZ4 (8). Encrypted or otherwise
  compressed bytes were never written here."
  [^bytes ba ^bytes raw-key]
  (when-not (and (legacy-bytes? ba) (> (alength ba) 3))
    (unreadable "no nippy header" raw-key {}))
  (let [envelope (aget ba 3)]
    (when-not (contains? #{0 8} (long envelope))
      (unreadable (str "nippy header byte " envelope
                       " (only uncompressed and LZ4 were ever written)")
                  raw-key {:header-byte envelope})))
  (try
    (nippy/thaw ba thaw-opts)
    (catch Exception e
      (unreadable (str "nippy could not thaw it (" (ex-message e) ")") raw-key {:cause e}))))

(defn thaw-key
  "The store key a legacy RocksDB key froze, a string."
  ^String [^bytes raw-key]
  (let [k (thaw raw-key raw-key)]
    (when-not (string? k)
      (unreadable (str "the key thawed to " (.getName (class k)) ", not a string")
                  raw-key {}))
    k))

(defn thaw-value
  "The value entry `ba` froze: a byte array, or nil (a backup copy of an
  absent key)."
  [^bytes ba ^bytes raw-key]
  (let [v (thaw ba raw-key)]
    (when-not (or (nil? v) (bytes? v))
      (unreadable (str "a value thawed to " (.getName (class v)) ", not a byte array")
                  raw-key {}))
    v))

(defn thaw-meta
  "The `.meta` entry `ba` froze: `{:header bytes :meta bytes}` and nothing
  else, or nil like a value entry."
  [^bytes ba ^bytes raw-key]
  (let [m (thaw ba raw-key)]
    (when-not (or (nil? m)
                  (and (map? m)
                       (= #{:header :meta} (set (keys m)))
                       (bytes? (:header m))
                       (bytes? (:meta m))))
      (unreadable "a .meta entry is not a map of :header and :meta byte arrays"
                  raw-key {:thawed-type (some-> m class .getName)
                           :thawed-keys (when (map? m) (vec (keys m)))}))
    m))

(defn released-key-bytes
  "The bytes every released konserve-rocksdb froze string `s` to (nippy 3.1.1
  and 3.4.2 agree), when they are not LZ4 compressed (frozen strings up to
  8 KiB), else nil.

  Unreleased builds from late 2023 to late 2025 ran nippy 3.3.0, which wrote
  strings of up to 255 bytes with another type id; nippy 3.4 went back to the
  old one by default. Released versions could not find keys written that way.
  A legacy key that differs from this comes from such a build.

  Written out rather than computed with nippy: nippy 3.9+ freezes strings with
  3.3.0's type id again, so `nippy/freeze` no longer produces these bytes."
  ^bytes [^String s]
  (let [ba (.getBytes s StandardCharsets/UTF_8)
        n (alength ba)
        head (cond
               (zero? n) [34]
               (<= n Byte/MAX_VALUE) [105 n]
               (<= n Short/MAX_VALUE) [16 (bit-shift-right n 8) (bit-and n 0xff)]
               :else nil)]
    (when (and head (<= (+ (count head) n) 8192))
      (let [out (java.io.ByteArrayOutputStream. (+ 4 (count head) n))]
        (.write out head-sig 0 3)
        (.write out 0)
        (doseq [b head] (.write out (int (bit-and (long b) 0xff))))
        (.write out ba 0 n)
        (.toByteArray out)))))
