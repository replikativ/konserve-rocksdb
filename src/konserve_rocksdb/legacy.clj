(ns konserve-rocksdb.legacy
  "Reads the entries konserve-rocksdb 0.2.26 and earlier wrote with nippy,
  without nippy.

  Up to 0.2.26 every RocksDB key and value was `taoensso.nippy/freeze` output,
  and what was frozen is narrow: a key is a string; a value entry a byte array
  (nil where a backup copied an absent key, and a string where an old `bassoc`
  was handed one); a `.meta` entry the map `{:header bytes :meta bytes}`. This
  decodes exactly those, in every size form nippy used, inside nippy's
  uncompressed, LZ4 and zstd envelopes. Any other type id is refused by
  number, never interpreted: no class is looked up or instantiated, no
  reader, record, deftype or Serializable path exists here. Every declared
  length is checked against the input before anything is allocated.

  It also computes the legacy RocksDB keys of a store key, the bytes to look
  up on read and delete on write."
  (:import (java.io ByteArrayInputStream DataInputStream EOFException)
           (java.nio.charset StandardCharsets)
           (java.util Arrays)
           (net.jpountz.lz4 LZ4Factory LZ4SafeDecompressor)
           (org.replikativ.zstd ZstdDecompressor)))

(set! *warn-on-reflection* true)

(def ^:private ^"[B" head-sig
  "The first three bytes of nippy's header. A fourth names the envelope."
  (.getBytes "NPY" StandardCharsets/US_ASCII))

(defn legacy-bytes?
  "Does `ba` start with nippy's header signature, \"NPY\"? Every legacy key
  does, and no current key can (`konserve-rocksdb.core/encode-key` refuses
  one), so in RocksDB's bytewise order the legacy keys are exactly the keys
  with this prefix."
  [^bytes ba]
  (and (some? ba)
       (>= (alength ba) (alength head-sig))
       (Arrays/equals ba 0 (alength head-sig) head-sig 0 (alength head-sig))))

(defn legacy-prefix
  "The bytes every legacy key starts with."
  ^bytes []
  (aclone head-sig))

(def ^:private ^"[B" frozen-nil
  "nil, as every nippy version froze it: header, no envelope, type id 3."
  (byte-array [78 80 89 0 3]))

(defn frozen-nil?
  "Is `ba` a frozen nil, the value a backup of an absent key holds? Exact
  bytes, so existence checks need not decode a value."
  [^bytes ba]
  (Arrays/equals ba frozen-nil))

(defn hex ^String [^bytes ba]
  (let [sb (StringBuilder. (* 2 (alength ba)))]
    (doseq [b ba] (.append sb (format "%02x" (bit-and (long b) 0xff))))
    (str sb)))

(defn unreadable
  "Throw: the legacy entry at `raw-key` cannot be read."
  [what store-key ^bytes raw-key detail]
  (throw (ex-info (str "konserve-rocksdb: cannot read a legacy (nippy) entry"
                       (when store-key (str " of " (pr-str store-key)))
                       ": " what)
                  (merge {:type :konserve-rocksdb/unreadable-legacy-entry
                          :store-key store-key
                          :raw-key (some-> raw-key hex)}
                         detail))))

;; ---------------------------------------------------------------------------
;; Envelope

(def ^:private ^:const max-length
  "Larger than anything konserve-rocksdb wrote, smaller than an array can be."
  (- Integer/MAX_VALUE 8))

(def ^:private ^LZ4SafeDecompressor lz4
  ;; The pure-Java safe decompressor: it checks every offset against the
  ;; buffers, whatever the input claims.
  (.safeDecompressor (LZ4Factory/safeInstance)))

(defn- check-declared
  "A declared decompressed size `n`, refused before allocating when it is
  negative, beyond an array, or more than `ratio` times the `compressed`
  bytes can expand to."
  [^long n ^long compressed ^long ratio fail]
  (when (or (neg? n) (> n max-length) (> n (+ 64 (* ratio compressed))))
    (fail "declared decompressed size is impossible" {:declared n :compressed compressed})))

(defn- lz4-payload
  "nippy's LZ4 framing, the same in every nippy 3.x: a big-endian int with
  the uncompressed length, then one raw LZ4 block. LZ4 expands at most
  255-fold."
  ^bytes [^bytes ba fail]
  (when (< (alength ba) 8)
    (fail "LZ4 envelope too short" {}))
  (let [n (long (.getInt (java.nio.ByteBuffer/wrap ba 4 4)))
        src-off 8
        src-len (- (alength ba) src-off)
        _ (check-declared n src-len 255 fail)
        out (byte-array n)
        written (try (.decompress lz4 ba (int src-off) (int src-len) out 0 (int n))
                     (catch Exception e
                       (fail (str "LZ4 payload is corrupt (" (ex-message e) ")") {})))]
    (when-not (== (long written) n)
      (fail "LZ4 payload shorter than its declared length" {:declared n :decompressed written}))
    out))

(defn- zstd-payload
  "nippy's zstd framing (nippy 3.4+): one zstd frame, its content size in the
  frame header. A zstd block of up to 128 KiB can be as small as 4 bytes
  (an RLE block), so it expands at most 32768-fold."
  ^bytes [^bytes ba fail]
  (let [d (ZstdDecompressor/create)
        src-off 4
        src-len (- (alength ba) src-off)
        n (try (.getDecompressedSize d ba (int src-off) (int src-len))
               (catch Exception e
                 (fail (str "zstd frame header is corrupt (" (ex-message e) ")") {})))
        _ (check-declared n src-len 32768 fail)
        out (byte-array n)
        written (try (.decompress d ba (int src-off) (int src-len) out 0 (int n))
                     (catch Exception e
                       (fail (str "zstd payload is corrupt (" (ex-message e) ")") {})))]
    (when-not (== (long written) n)
      (fail "zstd payload shorter than its declared length" {:declared n :decompressed written}))
    out))

(defn- payload
  "The bytes inside nippy's envelope: uncompressed (header byte 0), LZ4 (8)
  or zstd (20). Encrypted and other envelopes were never written here."
  ^bytes [^bytes ba fail]
  (when-not (and (legacy-bytes? ba) (> (alength ba) 3))
    (fail "no nippy header" {}))
  (case (long (aget ba 3))
    0 (Arrays/copyOfRange ba 4 (alength ba))
    8 (lz4-payload ba fail)
    20 (zstd-payload ba fail)
    (fail (str "nippy envelope byte " (aget ba 3)
               " (only uncompressed, LZ4 and zstd are read)")
          {:envelope (aget ba 3)})))

;; ---------------------------------------------------------------------------
;; Payload
;;
;; nippy's type ids (its `types-spec`) for the types konserve-rocksdb froze,
;; each with its count. The "sm" counts are one signed byte (0..127), the
;; "sm*" ones (nippy 3.3+) one byte holding n + Byte/MIN_VALUE (0..255), "md"
;; a signed short and "lg" an int.

(def ^:private kinds
  {3 :nil
   34 :str, 105 :str, 96 :str, 16 :str, 13 :str
   106 :kw, 85 :kw
   53 :bytes, 7 :bytes, 15 :bytes, 2 :bytes
   112 :map, 99 :map})

(defn- read-count ^long [^DataInputStream in ^long id]
  (case id
    (34 53) 0
    (105 106 7 112) (long (.readByte in))
    ;; "sm*": n + Byte/MIN_VALUE, stored as a signed byte.
    (96 99) (- (long (.readByte in)) Byte/MIN_VALUE)
    (16 85 15) (long (.readShort in))
    (13 2) (long (.readInt in))))

(defn- read-ba ^bytes [^DataInputStream in ^long n fail]
  (when (or (neg? n) (> n (.available in)))
    (fail "a length beyond the end of the entry" {:length n :available (.available in)}))
  (let [ba (byte-array n)]
    (.readFully in ba)
    ba))

(declare read-item)

(defn- read-map
  "The one map konserve-rocksdb froze: exactly `{:header bytes :meta bytes}`."
  [^DataInputStream in ^long n fail]
  (when-not (== n 2)
    (fail "a map that is not {:header :meta}" {:count n}))
  (let [m (loop [i 0 m {}]
            (if (< i n)
              (let [k (read-item in #{:kw} fail)
                    v (read-item in #{:bytes} fail)]
                (recur (inc i) (assoc m k v)))
              m))]
    (when-not (= #{:header :meta} (set (keys m)))
      (fail "a map that is not {:header :meta}" {:keys (vec (keys m))}))
    m))

(defn- read-item
  "One value whose type id is of an `allowed` kind. Any other id is refused
  before its payload is read."
  [^DataInputStream in allowed fail]
  (let [id (long (.readUnsignedByte in))
        kind (get kinds id)]
    (when-not (contains? allowed kind)
      (fail (str "nippy type id " id
                 (if kind (str " (" (name kind) ") where it does not belong") " is not one konserve-rocksdb wrote"))
            {:type-id id}))
    (case kind
      :nil nil
      :str (String. ^bytes (read-ba in (read-count in id) fail) StandardCharsets/UTF_8)
      :kw (keyword (String. ^bytes (read-ba in (read-count in id) fail) StandardCharsets/UTF_8))
      :bytes (read-ba in (read-count in id) fail)
      :map (read-map in (read-count in id) fail))))

(defn- decode
  "The single value of an `allowed` kind that `ba` froze, refusing trailing
  bytes."
  [^bytes ba allowed store-key ^bytes raw-key]
  (let [fail (fn [what detail] (unreadable what store-key raw-key detail))
        in (DataInputStream. (ByteArrayInputStream. (payload ba fail)))
        v (try (read-item in allowed fail)
               (catch EOFException _ (fail "truncated" {})))]
    (when (pos? (.available in))
      (fail "trailing bytes after the value" {:trailing (.available in)}))
    v))

(defn decode-key
  "The store key a legacy RocksDB key froze."
  ^String [^bytes raw-key]
  (decode raw-key #{:str} nil raw-key))

(defn decode-value
  "The bytes of the value entry `ba` of `store-key` at `raw-key`, or nil (a
  backup copy of an absent key).

  A string comes back as its UTF-8 bytes. konserve-rocksdb up to 0.2.22 stored
  whatever `bassoc` was handed, so a string given to `bassoc` was frozen as a
  string, and reading it as a binary failed. konserve now turns a string given
  to `bassoc` into its bytes before any backend sees it (the platform default
  charset, UTF-8 on every supported JVM), so these are the bytes the same call
  stores today: what `bassoc` meant."
  [^bytes ba store-key ^bytes raw-key]
  (let [v (decode ba #{:nil :bytes :str} store-key raw-key)]
    (if (string? v) (.getBytes ^String v StandardCharsets/UTF_8) v)))

(defn decode-meta
  "`{:header bytes :meta bytes}` of the `.meta` entry `ba`, or nil."
  [^bytes ba store-key ^bytes raw-key]
  (decode ba #{:nil :map} store-key raw-key))

;; ---------------------------------------------------------------------------
;; Keys

(def encodings
  "The two ways a legacy key can encode a store key, in order of preference:
  `:released` (string id 105), as nippy 3.1, 3.2 and 3.4 to 3.8 froze
  strings, which is what released jars declared; and `:nippy-3-3` (id 96),
  as nippy 3.3.x and 3.9+ do: unreleased builds from late 2023 to late 2025,
  and any application whose dependencies resolved such a nippy over the
  declared one. They differ for strings of 1 to 255 UTF-8 bytes."
  [:released :nippy-3-3])

(defn key-bytes
  "The legacy RocksDB key for store key `s` in `encoding`, or nil when nippy
  would have compressed it (a frozen string over 8 KiB), which no store key
  is."
  ^bytes [encoding ^String s]
  (let [ba (.getBytes s StandardCharsets/UTF_8)
        n (alength ba)
        sm (case encoding :released Byte/MAX_VALUE :nippy-3-3 255)
        head (cond
               (zero? n) [34]
               (<= n sm) (case encoding
                           :released [105 n]
                           :nippy-3-3 [96 (+ n Byte/MIN_VALUE)])
               (<= n Short/MAX_VALUE) [16 (bit-shift-right n 8) (bit-and n 0xff)]
               :else [13 (bit-shift-right n 24) (bit-and (bit-shift-right n 16) 0xff)
                      (bit-and (bit-shift-right n 8) 0xff) (bit-and n 0xff)])]
    (when (<= (+ (count head) n) 8192)
      (let [out (java.io.ByteArrayOutputStream. (+ 4 (count head) n))]
        (.write out head-sig 0 3)
        (.write out 0)
        (doseq [b head] (.write out (int (bit-and (long b) 0xff))))
        (.write out ba 0 n)
        (.toByteArray out)))))

(defn key-variants
  "[encoding bytes] for each distinct legacy key of store key `s`, preferred
  first."
  [^String s]
  (reduce (fn [acc enc]
            (let [kb (key-bytes enc s)]
              (if (or (nil? kb) (some (fn [[_ b]] (Arrays/equals ^bytes b kb)) acc))
                acc
                (conj acc [enc kb]))))
          []
          encodings))
