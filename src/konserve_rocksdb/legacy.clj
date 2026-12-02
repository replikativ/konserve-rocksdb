(ns konserve-rocksdb.legacy
  "Reads the keys and values konserve-rocksdb wrote with nippy, without nippy.

  Up to 0.2.26 every RocksDB key and value was `taoensso.nippy/freeze` output.
  What was frozen is narrow: a key is a string, a value entry a byte array (or
  nil, from copying an absent key), a metadata entry a map of keywords to byte
  arrays. This reads exactly those types, as written by every nippy release
  konserve-rocksdb shipped with (3.1.1, 3.3.0, 3.4.2), including nippy's LZ4
  compression of payloads over 8 KiB. It refuses anything else rather than
  guess: a store holding something unexpected stops migrating, loudly, with
  nothing deleted.

  Only `konserve-rocksdb.core/migrate-legacy!` uses it."
  (:import (java.io ByteArrayInputStream DataInputStream EOFException)
           (java.nio.charset StandardCharsets)
           (java.util Arrays)
           (net.jpountz.lz4 LZ4Factory LZ4SafeDecompressor)))

(set! *warn-on-reflection* true)

(def ^:private ^bytes head-sig
  "nippy's header: \"NPY\" and one byte naming compressor and encryptor."
  (.getBytes "NPY" StandardCharsets/US_ASCII))

(defn legacy-bytes?
  "Does `ba` start with nippy's header? No boring (CBOR) encoding can: a CBOR
  item starting with byte 0x4E is the integer -15, a whole item by itself."
  [^bytes ba]
  (and ba
       (>= (alength ba) 4)
       (Arrays/equals (Arrays/copyOf ba 3) head-sig)))

(defn legacy-prefix
  "The bytes every legacy key starts with; RocksDB keeps them together."
  ^bytes []
  (aclone head-sig))

(defn- unsupported [what detail]
  (throw (ex-info (str "konserve-rocksdb: cannot read this legacy (nippy) entry: " what)
                  (merge {:type :konserve-rocksdb/unreadable-legacy-entry} detail))))

;; ---------------------------------------------------------------------------
;; Payload

(def ^:private ^:const max-count
  "Larger than anything konserve-rocksdb wrote, smaller than an array can be."
  (- Integer/MAX_VALUE 8))

(defn- checked-count ^long [^long n]
  (when (or (neg? n) (> n max-count))
    (unsupported "invalid length" {:length n}))
  n)

(defn- read-ba ^bytes [^DataInputStream in ^long n]
  (let [ba (byte-array (checked-count n))]
    (.readFully in ba)
    ba))

(defn- read-str ^String [^DataInputStream in ^long n]
  (String. (read-ba in n) StandardCharsets/UTF_8))

;; nippy counts: "sm*" ids store n + Byte/MIN_VALUE in one byte (0..255), the
;; older signed "sm" ids store n itself (0..127), "md" a short, "lg" an int.
(defn- sm* ^long [^DataInputStream in] (- (long (.readByte in)) Byte/MIN_VALUE))
(defn- sm ^long [^DataInputStream in] (long (.readByte in)))
(defn- md ^long [^DataInputStream in] (long (.readShort in)))
(defn- lg ^long [^DataInputStream in] (long (.readInt in)))

(declare read-value)

(defn- read-map [^DataInputStream in ^long n]
  (loop [i 0 m (transient {})]
    (if (< i (checked-count n))
      (let [k (read-value in)
            v (read-value in)]
        (recur (inc i) (assoc! m k v)))
      (persistent! m))))

(defn- read-value
  "One nippy value of the types konserve-rocksdb stored. Type ids are nippy's
  (`taoensso.nippy/types-spec`), current and the ones 3.1.1 still wrote."
  [^DataInputStream in]
  (let [id (.readUnsignedByte in)]
    (case (int id)
      3 nil
      8 true
      9 false
      ;; strings
      34 ""
      96 (read-str in (sm* in))   ; str-sm*, nippy >= 3.3
      105 (read-str in (sm in))   ; str-sm_, nippy <= 3.2
      16 (read-str in (md in))
      13 (read-str in (lg in))
      11 (.readUTF in)            ; str_, nippy < 0.9.2
      ;; keywords
      106 (keyword (read-str in (sm in)))
      85 (keyword (read-str in (md in)))
      77 (keyword (read-str in (lg in)))   ; kw-md_, the 3.1.0 size bug
      14 (keyword (read-str in (lg in)))   ; kw-lg_
      12 (keyword (.readUTF in))           ; kw_
      ;; byte arrays
      53 (byte-array 0)
      7 (read-ba in (sm in))
      15 (read-ba in (md in))
      2 (read-ba in (lg in))
      ;; maps
      19 {}
      99 (read-map in (sm* in))   ; map-sm*, nippy >= 3.3
      112 (read-map in (sm in))   ; map-sm_, nippy <= 3.2
      33 (read-map in (md in))
      30 (read-map in (lg in))
      (unsupported (str "nippy type id " id) {:type-id id}))))

;; ---------------------------------------------------------------------------
;; Envelope

(def ^:private ^LZ4SafeDecompressor lz4
  ;; The pure-Java safe decompressor: it checks every offset against the
  ;; buffers, whatever the input claims.
  (.safeDecompressor (LZ4Factory/safeInstance)))

(defn- lz4-decompress
  "nippy's LZ4 framing: a big-endian int with the uncompressed length, then
  one raw LZ4 block. The same in every nippy 3.x, whichever LZ4 library it
  used."
  ^bytes [^bytes ba ^long off]
  (let [in (DataInputStream. (ByteArrayInputStream. ba (int off) (- (alength ba) off)))
        n (checked-count (.readInt in))
        out (byte-array n)
        src-off (+ off 4)
        written (.decompress lz4 ba (int src-off) (int (- (alength ba) src-off)) out 0 (int n))]
    (when-not (== written n)
      (unsupported "LZ4 payload shorter than its declared length"
                   {:declared n :decompressed written}))
    out))

(defn thaw
  "The value nippy froze into `ba`. Accepts the uncompressed (header byte 0)
  and LZ4 (header byte 8) envelopes, which is all nippy's defaults ever
  produced; refuses encrypted or otherwise compressed ones, and trailing
  bytes."
  [^bytes ba]
  (when-not (legacy-bytes? ba)
    (unsupported "no nippy header" {}))
  (let [meta-id (aget ba 3)
        ^bytes payload (case (int meta-id)
                         0 (Arrays/copyOfRange ba 4 (alength ba))
                         8 (lz4-decompress ba 4)
                         (unsupported (str "nippy header byte " meta-id
                                           " (only uncompressed and LZ4 are supported)")
                                      {:header-byte meta-id}))
        in (DataInputStream. (ByteArrayInputStream. payload))
        v (try (read-value in)
               (catch EOFException e
                 (throw (ex-info "konserve-rocksdb: truncated legacy (nippy) entry"
                                 {:type :konserve-rocksdb/unreadable-legacy-entry} e))))]
    (when (pos? (.available in))
      (unsupported "trailing bytes after the value" {:trailing (.available in)}))
    v))

(defn current-key-bytes
  "The bytes nippy 3.3 to 3.10 freeze string `s` to, when they are not LZ4
  compressed (frozen strings shorter than 8 KiB), else nil. A legacy key equal
  to this was written by konserve-rocksdb 0.2.x on nippy >= 3.3; one that
  differs, by an older release on nippy 3.1.1, which wrote short strings with
  a different type id."
  ^bytes [^String s]
  (let [ba (.getBytes s StandardCharsets/UTF_8)
        n (alength ba)
        head (cond
               (zero? n) [34]
               (<= n 255) [96 (+ n Byte/MIN_VALUE)]
               (<= n Short/MAX_VALUE) [16 (bit-shift-right n 8) (bit-and n 0xff)]
               :else nil)]
    (when (and head (<= (+ (count head) n) 8192))
      (let [out (java.io.ByteArrayOutputStream. (+ 4 (count head) n))]
        (.write out head-sig 0 3)
        (.write out 0)
        (doseq [b head] (.write out (int (bit-and (long b) 0xff))))
        (.write out ba 0 n)
        (.toByteArray out)))))
