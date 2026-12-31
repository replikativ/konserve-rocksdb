(ns konserve-rocksdb.legacy-test
  "Entries written with nippy (konserve-rocksdb 0.2.26 and earlier) are read
   where they are, by a decoder that knows only what konserve-rocksdb froze,
   and replaced by the current format when their key is written.

   nippy is on the test classpath only, as the oracle: the fixtures are bytes
   frozen by nippy 3.1.1, 3.3.0, 3.4.2 and 3.10.0 and a store written by the
   released 0.2.26 jar; fixtures/*.clj are the scripts that wrote them."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [konserve.core :as k]
            [konserve.impl.defaults :refer [key->store-key]]
            [konserve.impl.storage-layout :as layout :refer [header-size]]
            [konserve-rocksdb.core :as core :refer [connect-rocksdb-store release-rocksdb]]
            [konserve-rocksdb.legacy :as legacy]
            [taoensso.nippy :as nippy])
  (:import (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util Arrays Base64 Random)
           (java.util.zip GZIPInputStream ZipInputStream)
           (org.rocksdb Options RocksDB RocksIterator)))

(defn- pattern [n] (byte-array (map #(unchecked-byte (* 7 %)) (range n))))
(defn- noise [n] (let [ba (byte-array n)] (.nextBytes (Random. 42) ba) ba))
(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))
(defn- str-of ^String [^bytes ba] (String. ba StandardCharsets/UTF_8))

(defn- same? [a b]
  (cond (bytes? a) (and (bytes? b) (Arrays/equals ^bytes a ^bytes b))
        (map? a) (and (map? b) (= (set (keys a)) (set (keys b)))
                      (every? #(same? (get a %) (get b %)) (keys a)))
        :else (= a b)))

;; ---------------------------------------------------------------------------
;; Stores on disk

(defn- temp-dir ^java.io.File []
  (.toFile (Files/createTempDirectory "krdb-legacy" (make-array FileAttribute 0))))

(defn- delete-tree [^java.io.File f]
  (when (.isDirectory f)
    (doseq [c (.listFiles f)] (delete-tree c)))
  (.delete f))

(defn- unzip-fixture
  "The zipped store fixture, extracted into a fresh directory: RocksDB writes
   to a database it opens, and the fixture must stay as released."
  ^java.io.File []
  (let [dir (temp-dir)]
    (with-open [in (ZipInputStream. (io/input-stream (io/resource "konserve_rocksdb/fixtures/konserve-rocksdb-0.2.26-store.zip")))]
      (loop []
        (when-let [e (.getNextEntry in)]
          (let [f (io/file dir (.getName e))]
            (if (.isDirectory e)
              (.mkdirs f)
              (do (.mkdirs (.getParentFile f))
                  (io/copy in f))))
          (recur))))
    dir))

(defn- raw-entries
  "Every [key value] of the database at `path`, as raw bytes, through RocksDB
   itself. The database must be closed."
  [path]
  (with-open [opts (Options.)
              db (RocksDB/openReadOnly opts (str path))
              ^RocksIterator it (.newIterator db)]
    (.seekToFirst it)
    (loop [acc []]
      (if (.isValid it)
        (let [e [(.key it) (.value it)]] (.next it) (recur (conj acc e)))
        acc))))

(defn- raw-keys [path] (mapv first (raw-entries path)))
(defn- legacy-count [path] (count (filter legacy/legacy-bytes? (raw-keys path))))

(defn- raw-edit!
  "Put [k v] pairs and delete keys in the closed database at `path`."
  [path puts deletes]
  (with-open [opts (doto (Options.) (.setCreateIfMissing true))
              db (RocksDB/open opts (str path))]
    (doseq [[^bytes k ^bytes v] puts] (.put db k v))
    (doseq [^bytes k deletes] (.delete db k))))

(defn- same-entries? [a b]
  (and (= (count a) (count b))
       (every? true? (map (fn [[k1 v1] [k2 v2]]
                            (and (Arrays/equals ^bytes k1 ^bytes k2)
                                 (Arrays/equals ^bytes v1 ^bytes v2)))
                          a b))))

(defmacro ^:private with-store [[sym path] & body]
  `(let [~sym (connect-rocksdb-store (str ~path))]
     (try ~@body (finally (release-rocksdb ~sym)))))

(def ^:private sync {:sync? true})

;; What fixtures/write_store.clj wrote with konserve-rocksdb 0.2.26.
(def ^:private expected
  {:small {:a 2 :b "two"}
   "string-key" [1 2 3]
   [:vector :key] #{:x :y}
   :big (vec (range 5000))
   :m1 1
   :m2 "two"
   :m3 {:three 3}})

(def ^:private expected-binary
  {:blob (pattern 20000)
   :noise (noise 12000)})

(defn- bget [store key]
  (k/bget store key (fn [{:keys [input-stream]}]
                      (let [out (java.io.ByteArrayOutputStream.)]
                        (io/copy input-stream out)
                        (.toByteArray out)))
          sync))

(defn- check-contents
  ([store] (check-contents store expected))
  ([store expected]
   (is (= (set (concat (keys expected) (keys expected-binary)))
          (set (map :key (k/keys store sync))))
       "every key is listed, and :gone stays gone")
   (doseq [[key v] expected]
     (is (= v (k/get store key nil sync)) (str "value of " (pr-str key))))
   (doseq [[key ^bytes v] expected-binary]
     (is (Arrays/equals v ^bytes (bget store key)) (str "binary value of " (pr-str key))))))

(defn- legacy-keys-of
  "The legacy RocksDB keys of `key`'s value and `.meta` entries, released
  encoding."
  [key]
  (let [sk (key->store-key key)]
    [(legacy/key-bytes :released sk) (legacy/key-bytes :released (str sk ".meta"))]))

;; ---------------------------------------------------------------------------
;; The 0.2.26 store

(deftest a-store-written-by-0-2-26-reads-without-conversion
  (let [dir (unzip-fixture)]
    (try
      (let [before (raw-entries dir)]
        (testing "the fixture really is nippy-encoded"
          (is (seq before))
          (is (every? (comp legacy/legacy-bytes? first) before)))
        (with-store [store dir]
          (check-contents store)
          (is (= {:m1 1 :m2 "two" :small {:a 2 :b "two"}}
                 (k/multi-get store [:m1 :m2 :small :missing] sync))
              "multi-get finds legacy keys too"))
        (is (same-entries? before (raw-entries dir))
            "reading changed nothing on disk"))
      (testing "a write converts exactly that key"
        (let [before (set (map legacy/hex (raw-keys dir)))]
          (with-store [store dir]
            (k/update-in store [:small :a] inc sync)
            (is (= 3 (k/get-in store [:small :a] nil sync))))
          (let [after (raw-keys dir)
                sk (key->store-key :small)
                removed (remove (set (map legacy/hex after)) before)]
            (is (= (set (map legacy/hex (legacy-keys-of :small))) (set removed))
                "its legacy value and .meta entries are gone, and no other")
            (is (= #{sk (str sk ".meta")}
                   (set (map str-of (remove legacy/legacy-bytes? after))))
                "it has current-format entries, and nothing else does")
            (doseq [[k ^bytes v] (raw-entries dir)
                    :when (= (str sk ".meta") (str-of k))]
              (is (= 1 (aget v 0)) "a .meta entry starts with konserve's header (layout version 1)")
              (is (= (- (alength v) header-size) (.getInt (java.nio.ByteBuffer/wrap v) 4))
                  "and holds exactly the meta size the header announces")))
          (with-store [store dir]
            (check-contents store (assoc-in expected [:small :a] 3)))))
      (testing "deleting a legacy key deletes both of its entries"
        (with-store [store dir]
          (k/dissoc store :m1 sync)
          (is (nil? (k/get store :m1 nil sync)))
          (is (not (k/exists? store :m1 sync)))
          (is (not (contains? (set (map :key (k/keys store sync))) :m1))))
        (let [ks (set (map legacy/hex (raw-keys dir)))]
          (is (not-any? ks (map legacy/hex (legacy-keys-of :m1))))))
      (finally (delete-tree dir)))))

(deftest port-rewrites-every-legacy-entry
  (let [dir (unzip-fixture)]
    (try
      (with-store [store dir]
        (is (true? @(:legacy? (:backing store))))
        (let [{:keys [ported failed orphans-deleted superseded]} (core/port! store)]
          (is (= (+ (count expected) (count expected-binary)) ported)
              "one per store key with entries")
          (is (zero? orphans-deleted))
          (is (zero? superseded))
          (is (empty? failed)))
        (is (false? @(:legacy? (:backing store))) "nothing left to probe for")
        (check-contents store)
        (is (= {:ported 0 :superseded 0 :orphans-deleted 0 :failed []} (core/port! store))
            "a second run has nothing to do"))
      (is (zero? (legacy-count dir)) "the store is fully in the current format")
      (with-store [store dir]
        (is (false? @(:legacy? (:backing store))))
        (check-contents store))
      (finally (delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; Listing and paging over a mixed store

(defn- pages [backing limit]
  (loop [cursor nil acc [] n 0]
    (assert (< n 10000))
    (let [p (layout/-key-page-blobs backing cursor {:sync? true :limit limit})]
      (is (<= (count (:keys p)) limit))
      (when (:cursor p) (is (not= cursor (:cursor p)) "the cursor moves"))
      (if-let [c (:cursor p)] (recur c (conj acc p) (inc n)) (conj acc p)))))

(deftest listing-and-paging-a-mixed-store
  (let [dir (unzip-fixture)
        small (key->store-key :small)]
    (try
      ;; A twin of :small in nippy 3.3.0's encoding, sorting apart from it.
      (let [[_ v] (first (filter #(Arrays/equals ^bytes (first %) (legacy/key-bytes :released small))
                                 (raw-entries dir)))]
        (raw-edit! dir [[(legacy/key-bytes :nippy-3-3 small) v]] []))
      (with-store [store dir]
        ;; Current-format keys, some sorting before the legacy range and some
        ;; after it, and some legacy keys rewritten.
        (doseq [i (range 40)] (k/assoc store [:new i] i sync))
        (k/assoc store :m2 "rewritten" sync)
        (k/assoc store "string-key" [4 5 6] sync)
        (let [backing (:backing store)
              listed (vec (layout/-keys backing sync))
              logical (set (map :key (k/keys store sync)))]
          (is (= (count listed) (count (set listed))) "-keys lists every store key once")
          (is (= (into (set (concat (keys expected) (keys expected-binary)))
                       (map (fn [i] [:new i]) (range 40)))
                 logical))
          (is (some #(str/starts-with? % "NPY:") (map :cursor (pages backing 1)))
              "the scan passes through the legacy range")
          (doseq [limit [1 2 3 5 7 100]]
            (is (= listed (vec (mapcat :keys (pages backing limit))))
                (str "pages of " limit " list the same keys in the same order")))
          (testing "a cursor deleted since its page resumes after it, in either range"
            (let [ps (pages backing 3)]
              (doseq [[p next-p] (map vector ps (rest ps))
                      :let [c (:cursor p)]
                      :when (and c (str/starts-with? c "NPY:"))]
                (is (= (:keys next-p) (:keys (layout/-key-page-blobs backing c {:sync? true :limit 3})))))))))
      (finally (delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; Twins in the two legacy encodings, and conditional writes

(defn- current-entries
  "[value-bytes meta-entry-bytes] of `key` as written by this release into a
   fresh store at `dir`, `value` first written and then each of `values`
   after a pause, returning the entries after each write."
  [dir key values]
  (with-store [store dir]
    (vec (for [v values]
           (do (Thread/sleep 5)
               (k/assoc store key v sync)
               (let [^RocksDB db (:db @(:db (:backing store)))
                     sk (key->store-key key)]
                 [(.get db (utf8 sk)) (.get db (utf8 (str sk ".meta")))]))))))

(defn- as-legacy
  "Value and .meta entries of `key` frozen like 0.2.26 did, in `encoding`."
  [key encoding [^bytes value ^bytes entry]]
  (let [sk (key->store-key key)]
    [[(legacy/key-bytes encoding sk) (nippy/freeze value)]
     [(legacy/key-bytes encoding (str sk ".meta"))
      (nippy/freeze {:header (Arrays/copyOfRange entry 0 (int header-size))
                     :meta (Arrays/copyOfRange entry (int header-size) (alength entry))})]]))

(defn- make-legacy!
  "Turn `key`'s current entries in the closed store at `dir` into legacy ones:
   one generation per [encoding entries]."
  [dir key generations]
  (let [sk (key->store-key key)]
    (raw-edit! dir
               (mapcat (fn [[enc entries]] (as-legacy key enc entries)) generations)
               [(utf8 sk) (utf8 (str sk ".meta"))])))

(deftest twins-the-newer-write-wins
  (doseq [[older newer] [[:released :nippy-3-3] [:nippy-3-3 :released]]]
    (testing (str (name newer) " written after " (name older))
      (let [dir (temp-dir)]
        (try
          (let [[old new] (current-entries dir :t ["old" "new"])]
            (make-legacy! dir :t [[older old] [newer new]]))
          (is (= 4 (legacy-count dir)))
          (with-store [store dir]
            (is (= "new" (k/get store :t nil sync)) "value and metadata of the later write")
            (is (= [:t] (mapv :key (k/keys store sync))) "listed once")
            (k/assoc store :t "newest" sync)
            (is (= "newest" (k/get store :t nil sync))))
          (is (zero? (legacy-count dir)) "a write deletes both twins")
          (finally (delete-tree dir)))))))

(deftest conditional-writes-against-a-legacy-entry
  (let [dir (temp-dir)]
    (try
      (let [[e] (current-entries dir :c [1])]
        (make-legacy! dir :c [[:released e]]))
      (with-store [store dir]
        (let [r (k/revision store :c sync)]
          (is (some? r) "the legacy metadata carries a revision")
          (k/assoc store :c 2 (assoc sync :expected-revision r))
          (is (= 2 (k/get store :c nil sync)))
          (is (thrown? clojure.lang.ExceptionInfo
                       (k/assoc store :c 3 (assoc sync :expected-revision r)))
              "the revision read from the legacy entry is spent")))
      (is (zero? (legacy-count dir)) "the fenced write deleted the legacy entries")
      (finally (delete-tree dir))))
  (testing "a conditional delete compares the legacy entry and deletes it"
    (let [dir (temp-dir)]
      (try
        (let [[e] (current-entries dir :c [1])]
          (make-legacy! dir :c [[:released e]]))
        (with-store [store dir]
          (let [r (k/revision store :c sync)]
            (is (= :konserve/revision-mismatch
                   (try (k/dissoc store :c (assoc sync :expected-revision (str r "-other")))
                        (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
            (is (true? (k/dissoc store :c (assoc sync :expected-revision r))))
            (is (false? (k/exists? store :c sync)))))
        (is (zero? (legacy-count dir)))
        (finally (delete-tree dir)))))
  (testing "a write landing between the read of a legacy entry and the fenced write fails it"
    (let [dir (temp-dir)]
      (try
        (let [[e] (current-entries dir :c [1])]
          (make-legacy! dir :c [[:released e]]))
        (with-store [store dir]
          (let [backing (:backing store)
                sk (key->store-key :c)
                env (assoc sync :expected-revision 1 :fence-cell (atom nil))
                reader (layout/-create-blob backing sk sync)
                header (layout/-read-header reader env)
                meta (layout/-read-meta reader 0 sync)]
            (is (some? header) "read from the legacy entry")
            ;; Someone else writes the key: legacy entries go, current ones come.
            (k/assoc store :c 5 sync)
            (let [writer (layout/-create-blob backing sk sync)]
              (layout/-write-header writer header sync)
              (layout/-write-meta writer meta sync)
              (layout/-write-value writer (byte-array 3) 0 sync)
              (is (= :konserve/revision-mismatch
                     (try (layout/-sync writer env) nil
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))))
          (is (= 5 (k/get store :c nil sync)) "the other write stands"))
        (finally (delete-tree dir))))))

;; ---------------------------------------------------------------------------
;; Unreadable entries and envelopes, at the store

(defrecord SomeRecord [x])

(deftest an-unreadable-legacy-entry-fails-only-its-own-key
  (let [dir (unzip-fixture)
        [vk] (legacy-keys-of :m3)]
    (try
      (raw-edit! dir [[vk (nippy/freeze (->SomeRecord 1))]] [])
      (with-store [store dir]
        (let [e (try (k/get store :m3 nil sync) nil
                     (catch Exception e e))
              data (some ex-data (take-while some? (iterate ex-cause e)))]
          (is (= :konserve-rocksdb/unreadable-legacy-entry
                 (some #(:type (ex-data %)) (take-while some? (iterate ex-cause e)))))
          (is (some? data)))
        (testing "every other key reads, and the key is still listed"
          (doseq [[key v] (dissoc expected :m3)]
            (is (= v (k/get store key nil sync))))
          (is (contains? (set (map :key (k/keys store sync))) :m3)))
        (testing "port! reports it and rewrites the rest"
          (let [{:keys [failed]} (core/port! store)]
            (is (= [(key->store-key :m3)] (distinct (map :store-key failed))))
            (is (true? @(:legacy? (:backing store))) "still probing: it is still there")))
        (testing "update-in needs the old value, so it fails"
          (is (thrown? Exception (k/update-in store [:m3] (fn [_] :updated) sync))))
        (testing "a plain assoc replaces it: konserve does not need the old value,
                  and the backup copy of an undecodable value is skipped"
          (k/assoc store :m3 :fixed sync)
          (is (= :fixed (k/get store :m3 nil sync)))))
      (is (zero? (legacy-count dir)))
      (finally (delete-tree dir)))))

(deftest legacy-values-in-every-envelope-read-back
  (doseq [[envelope opts] {:lz4 {:compressor nippy/lz4-compressor}
                           :zstd {:compressor nippy/zstd-compressor}
                           :none {:compressor nil}}]
    (testing (name envelope)
      (let [dir (unzip-fixture)
            [vk] (legacy-keys-of :blob)
            v (pattern 50000)]
        (try
          (raw-edit! dir [[vk (nippy/freeze v opts)]] [])
          (with-store [store dir]
            (is (Arrays/equals v ^bytes (bget store :blob))))
          (finally (delete-tree dir))))))
  (testing "a string a 0.2.22 bassoc stored reads as its UTF-8 bytes"
    (let [dir (unzip-fixture)
          [vk] (legacy-keys-of :blob)]
      (try
        (raw-edit! dir [[vk (nippy/freeze "grüße")]] [])
        (with-store [store dir]
          (is (= "grüße" (str-of (bget store :blob)))))
        (finally (delete-tree dir))))))

;; ---------------------------------------------------------------------------
;; The decoder against nippy

(defn- decode-as [kind ^bytes ba]
  (case kind
    (:str :ustr) (legacy/decode-key ba)
    :meta (legacy/decode-meta ba "k" nil)
    (:bytes :nil) (legacy/decode-value ba "k" nil)))

(def ^:private sample-values
  ;; What fixtures/nippy_samples.clj froze into nippy-<version>.edn.
  {:short-key "0123e4567-e89b-12d3-a456-426614174000.ksv"
   :meta-key "0123e4567-e89b-12d3-a456-426614174000.ksv.meta"
   :empty-key ""
   :long-key (apply str (repeat 200 "k"))
   :nil nil
   :small-bytes (pattern 100)
   :medium-bytes (pattern 1000)
   :compressed-bytes (pattern 20000)
   :incompressible-bytes (noise 12000)
   :meta {:header (pattern 20) :meta (pattern 300)}})

(deftest the-decoder-reads-the-shipped-samples
  (doseq [version ["3.1.1" "3.3.0" "3.4.2"]
          [k s] (edn/read-string (slurp (io/resource (str "konserve_rocksdb/fixtures/nippy-" version ".edn"))))
          :let [ba (.decode (Base64/getDecoder) ^String s)
                kind (case k
                       (:short-key :meta-key :empty-key :long-key) :str
                       :meta :meta
                       :bytes)]]
    (is (same? (get sample-values k) (decode-as kind ba)) (str "nippy " version " " k))
    (when (= :str kind)
      (is (Arrays/equals ba (legacy/key-bytes (if (= "3.3.0" version) :nippy-3-3 :released)
                                              (get sample-values k)))
          (str "the legacy key encoder: nippy " version " " k)))))

(defn- oracle-value [[kind a b]]
  (case kind
    :str (apply str (map #(char (+ 97 (mod % 26))) (range a)))
    :ustr (apply str (repeat a \é))
    :bytes (pattern a)
    :meta {:header (pattern a) :meta (pattern b)}
    :nil nil))

(def ^:private versions ["3.1.1" "3.3.0" "3.4.2" "3.10.0"])

(defn- oracle [version]
  (with-open [r (io/reader (GZIPInputStream. (io/input-stream (io/resource (str "konserve_rocksdb/fixtures/nippy-oracle-" version ".edn.gz")))))]
    (map (fn [[d env b64]] [d env (.decode (Base64/getDecoder) ^String b64)])
         (:samples (edn/read (java.io.PushbackReader. r))))))

(deftest the-decoder-reads-what-every-nippy-version-froze
  (doseq [version versions
          [[kind :as d] env ^bytes ba] (oracle version)]
    (let [actual (decode-as kind ba)]
      (is (same? (oracle-value d) actual) (str "nippy " version " " d " " env))
      (is (same? (nippy/thaw ba) actual) (str "and nippy's own thaw agrees: " version " " d " " env))))
  (testing "every envelope occurs"
    (is (= #{0 8 20} (set (for [v versions [_ _ ^bytes ba] (oracle v)] (long (aget ba 3))))))))

(deftest the-legacy-key-encoder-is-what-nippy-froze
  (doseq [version versions
          :let [enc (if (#{"3.1.1" "3.4.2"} version) :released :nippy-3-3)]
          [[kind :as d] env ^bytes ba] (oracle version)
          :when (and (#{:str :ustr} kind) (= :auto env))
          :let [kb (legacy/key-bytes enc (oracle-value d))]]
    (if (zero? (aget ba 3))
      (is (Arrays/equals ba kb) (str "nippy " version " " d))
      (is (nil? kb) (str "nippy " version " compressed " d ", which no key is")))))

(defn- random-string [^Random rnd n]
  (let [sb (StringBuilder.)]
    (dotimes [_ n]
      (case (.nextInt rnd 4)
        0 (.append sb (char (+ 32 (.nextInt rnd 95))))
        1 (.append sb (char (+ 0xa0 (.nextInt rnd 0x700))))
        2 (.append sb (char (+ 0x3000 (.nextInt rnd 0x5000))))
        3 (.appendCodePoint sb (+ 0x1f300 (.nextInt rnd 0x300)))))
    (str sb)))

(deftest generative-against-nippy-3-10
  (let [rnd (Random. 20261202)
        envelopes [nil {:compressor nil} {:compressor nippy/lz4-compressor}
                   {:compressor nippy/zstd-compressor}]]
    (dotimes [_ 400]
      (let [n (case (.nextInt rnd 3) 0 (.nextInt rnd 300) 1 (.nextInt rnd 70000) 2 (.nextInt rnd 300000))
            opts (nth envelopes (.nextInt rnd (count envelopes)))
            freeze #(if opts (nippy/freeze % opts) (nippy/freeze %))]
        (case (.nextInt rnd 3)
          0 (let [s (random-string rnd (min n 20000))
                  ba (freeze s)]
              (is (= (nippy/thaw ba) (legacy/decode-key ba)) (str "string of " (count s))))
          1 (let [v (if (.nextBoolean rnd) (noise n) (pattern n))
                  ba (freeze v)]
              (is (same? (nippy/thaw ba) (legacy/decode-value ba "k" nil)) (str "bytes of " n)))
          2 (let [m {:header (noise 20) :meta (pattern n)}
                  ba (freeze m)]
              (is (same? (nippy/thaw ba) (legacy/decode-meta ba "k" nil)) (str "meta of " n))))))
    (testing "keys: released and 3.3.0 encodings of random store keys"
      (dotimes [_ 300]
        (let [s (random-string rnd (.nextInt rnd 600))
              ba (nippy/freeze s)]
          (when (zero? (aget ba 3))
            (is (Arrays/equals ba (legacy/key-bytes :nippy-3-3 s))
                "nippy 3.10 freezes strings as 3.3.0 did")))))))

;; ---------------------------------------------------------------------------
;; What the decoder refuses

(def ^:private supported-ids #{3 34 105 96 16 13 106 85 53 7 15 2 112 99})

(defn- refusal [f ^bytes ba]
  (try (f ba) ::accepted
       (catch clojure.lang.ExceptionInfo e
         (if (= :konserve-rocksdb/unreadable-legacy-entry (:type (ex-data e)))
           (ex-data e)
           (throw e)))))

(def ^:private decoders
  {:key legacy/decode-key
   :value #(legacy/decode-value % "k" nil)
   :meta #(legacy/decode-meta % "k" nil)})

(deftest every-other-type-id-is-refused-by-number
  (doseq [id (range 256)
          :when (not (supported-ids id))
          [what f] decoders]
    (is (= id (:type-id (refusal f (byte-array [78 80 89 0 id 0 0 0 1 65])))) (str what " id " id))))

(deftest types-outside-their-place-are-refused
  (doseq [[what f values] [[:key (:key decoders) [nil (byte-array 3) :kw {:header (byte-array 20) :meta (byte-array 1)}]]
                           [:value (:value decoders) [:kw {:header (byte-array 20) :meta (byte-array 1)} 1 [1] #{1}]]
                           [:meta (:meta decoders) [(byte-array 3) "m" :kw {:header (byte-array 20)}
                                                    {:header (byte-array 20) :meta "m"}
                                                    {:header (byte-array 20) :meta (byte-array 1) :x (byte-array 1)}
                                                    {"header" (byte-array 20) "meta" (byte-array 1)}
                                                    {:header (byte-array 20) :other (byte-array 1)}]]]
          v values]
    (is (map? (refusal f (nippy/freeze v))) (str what " " (pr-str v))))
  (testing "classes are never reached: a record, a Serializable, a deftype-ish value"
    (doseq [v [(->SomeRecord 1) (java.util.concurrent.atomic.AtomicLong. 1) (java.util.Date.) 'sym (java.util.UUID/randomUUID)]
            [what f] decoders]
      (is (map? (refusal f (nippy/freeze v))) (str what " " (class v))))))

(deftest envelopes-and-lengths-are-checked
  (let [f (:value decoders)]
    (is (map? (refusal f (byte-array [1 2 3 4 5]))) "no nippy header")
    (is (map? (refusal f (nippy/freeze (pattern 10) {:password [:salted "p"]}))) "encrypted")
    (is (map? (refusal f (nippy/freeze (pattern 10000) {:compressor nippy/lzma2-compressor}))) "lzma2")
    (is (map? (refusal f (nippy/freeze (pattern 10000) {:compressor nippy/snappy-compressor}))) "snappy")
    (is (map? (refusal f (byte-array [78 80 89 0 13 127 0 0 0]))) "a length beyond the entry")
    (is (map? (refusal f (byte-array [78 80 89 0 7 5 1 2]))) "truncated")
    (is (map? (refusal f (byte-array [78 80 89 0 3 3]))) "trailing bytes")
    (testing "declared decompressed sizes are bounded before allocating"
      (is (= (bit-shift-left 1 30)
             (:declared (refusal f (byte-array [78 80 89 8 64 0 0 0 1 2 3 4 5 6])))))
      (let [;; a zstd frame header: magic, single segment with an 8-byte content size
            frame (byte-array (concat [78 80 89 20 0x28 (unchecked-byte 0xb5) 0x2f (unchecked-byte 0xfd) (unchecked-byte 0xe0)]
                                      [0 0 0 64 0 0 0 0] [1 0 0 0]))
            r (refusal f frame)]
        (is (map? r))
        (is (= (bit-shift-left 1 30) (:declared r)))))))

(deftest the-runtime-needs-no-nippy
  (doseq [f ["konserve_rocksdb/legacy.clj" "konserve_rocksdb/core.clj"]
          :let [ns-form (read-string (slurp (io/resource f)))]]
    (is (not-any? #(str/includes? (pr-str %) "taoensso") (remove string? ns-form))
        (str f " requires and imports nothing of nippy's")))
  (let [deps (edn/read-string (slurp "deps.edn"))]
    (is (not (contains? (:deps deps) 'com.taoensso/nippy)) "not a runtime dependency")
    (is (contains? (get-in deps [:aliases :test :extra-deps]) 'com.taoensso/nippy) "a test one")))

(deftest no-current-key-starts-with-the-legacy-prefix
  (let [encode-key @#'core/encode-key]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"may not start with \"NPY\""
                          (encode-key "NPY.ksv")))
    (is (= "NPX" (str-of (encode-key "NPX"))))))

;; ---------------------------------------------------------------------------
;; Orphans: a value without its .meta, or a .meta without its value

(deftest orphan-legacy-entries-are-absent
  ;; Releases up to 0.2.24 deleted only the value on `dissoc`, leaving the
  ;; legacy .meta; a backup copy is a value with no .meta.
  (let [dir (unzip-fixture)
        [m1-value] (legacy-keys-of :m1)
        backup (legacy/key-bytes :released (str (key->store-key :m2) ".backup"))]
    (try
      (raw-edit! dir [[backup (nippy/freeze (pattern 9))]] [m1-value])
      (with-store [store dir]
        (is (not (k/exists? store :m1 sync)))
        (is (nil? (k/get store :m1 nil sync)))
        (is (= {:m2 "two" :m3 {:three 3}} (k/multi-get store [:m1 :m2 :m3] sync))
            "multi-get leaves the orphan out, as 0.2.26 did")
        (is (not (contains? (set (map :key (k/keys store sync))) :m1)))
        (is (not-any? #(str/includes? % ".backup") (layout/-keys (:backing store) sync))
            "a stray backup value is not listed")
        (let [r (core/port! store)]
          (is (= 2 (:orphans-deleted r)) "the .meta orphan and the backup value")
          (is (= (- (+ (count expected) (count expected-binary)) 1) (:ported r)))))
      (is (zero? (legacy-count dir)))
      (is (not-any? #(str/starts-with? (str-of %) (key->store-key :m1)) (raw-keys dir))
          "the orphan was deleted, not rewritten as a current-format orphan")
      (finally (delete-tree dir)))))

(deftest an-incomplete-twin-is-never-chosen
  (doseq [[complete partial] [[:released :nippy-3-3] [:nippy-3-3 :released]]]
    (testing (str "complete " (name complete) ", newer " (name partial) " .meta only")
      (let [dir (temp-dir)
            sk (key->store-key :t)]
        (try
          (let [[old new] (current-entries dir :t ["old" "new"])]
            (make-legacy! dir :t [[complete old] [partial new]])
            (raw-edit! dir [] [(legacy/key-bytes partial sk)]))
          (with-store [store dir]
            (is (= "old" (k/get store :t nil sync)) "the complete pair, though older")
            (is (= {:t "old"} (k/multi-get store [:t] sync)))
            (is (= [:t] (mapv :key (k/keys store sync))))
            (k/dissoc store :t sync)
            (is (nil? (k/get store :t nil sync)) "and nothing resurrects after a delete"))
          (is (zero? (legacy-count dir)))
          (finally (delete-tree dir)))))))

;; ---------------------------------------------------------------------------
;; :in-place? false moves a whole blob

(deftest a-rename-mode-write-over-a-legacy-key
  (let [dir (unzip-fixture)
        sk (key->store-key :m2)]
    (try
      (let [store (connect-rocksdb-store (str dir) :config {:in-place? false})]
        (try
          (k/assoc store :m2 "moved" sync)
          (is (= "moved" (k/get store :m2 nil sync)))
          (is (contains? (set (map :key (k/keys store sync))) :m2))
          (finally (release-rocksdb store))))
      (let [names (set (map str-of (remove legacy/legacy-bytes? (raw-keys dir))))]
        (is (= #{sk (str sk ".meta")} names)
            "value and .meta under the key, no staging entry left"))
      (is (not-any? (set (map legacy/hex (legacy-keys-of :m2))) (map legacy/hex (raw-keys dir))))
      (finally (delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; A fenced write racing port!

(deftest port-does-not-fail-a-fenced-write-in-flight
  (let [dir (temp-dir)]
    (try
      (let [[e] (current-entries dir :c [1])]
        (make-legacy! dir :c [[:released e]]))
      (with-store [store dir]
        (let [backing (:backing store)
              sk (key->store-key :c)
              env (assoc sync :expected-revision 1 :fence-cell (atom nil))
              reader (layout/-create-blob backing sk sync)
              header (layout/-read-header reader env)
              meta (layout/-read-meta reader 0 sync)]
          ;; port! rewrites the very write that was read, in the new format.
          (is (= 1 (:ported (core/port! store))))
          (let [writer (layout/-create-blob backing sk sync)]
            (layout/-write-header writer header sync)
            (layout/-write-meta writer meta sync)
            (layout/-write-value writer (byte-array [1 2 3]) 0 sync)
            (layout/-sync writer env))
          (is (Arrays/equals (byte-array [1 2 3])
                             ^bytes (.get ^RocksDB (:db @(:db backing)) (utf8 sk)))
              "the fenced write went through")))
      (finally (delete-tree dir)))))

(deftest a-key-with-a-current-value-and-a-legacy-pair-is-listed-once
  ;; A current value without its .meta (not a complete pair) beside a complete
  ;; legacy pair: reads use the legacy pair, and the listing names the key
  ;; once, at the current value's position.
  (let [dir (unzip-fixture)
        sk (key->store-key :m2)]
    (try
      (raw-edit! dir [[(utf8 sk) (byte-array [1 2 3])]] [])
      (with-store [store dir]
        (let [listed (vec (layout/-keys (:backing store) sync))]
          (is (= 1 (count (filter #{sk} listed))))
          (is (= (count listed) (count (set listed)))))
        (is (= "two" (k/get store :m2 nil sync)) "the complete pair is what reads see")
        (is (= 1 (count (filter #{:m2} (map :key (k/keys store sync)))))))
      (finally (delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; port! interleaved with reads: it takes no per-key lock

(defn- with-port-inside
  "Run `f` with a fresh 0.2.26 store whose private fn `v` runs `port!` once,
   on its first call matching `when?`, before doing its work."
  [v when? f]
  (let [dir (unzip-fixture)]
    (try
      (with-store [store dir]
        (let [orig @v
              fired (atom false)]
          (with-redefs-fn {v (fn [& args]
                               (when (and (apply when? args) (compare-and-set! fired false true))
                                 (core/port! store))
                               (apply orig args))}
            #(f store))
          (is @fired "port! ran in between")))
      (finally (delete-tree dir)))))

(def ^:private legacy-source? (fn [_ _ r] (contains? #{:released :nippy-3-3} (:source r))))
(def ^:private any-call (constantly true))

(deftest reads-interleaved-with-port-see-the-moved-pair
  (testing "port! between the metadata read and the value read"
    (with-port-inside #'core/read-value-from legacy-source?
      #(is (= {:a 2 :b "two"} (k/get % :small nil sync))))
    (with-port-inside #'core/read-value-from legacy-source?
      #(is (Arrays/equals ^bytes (:blob expected-binary) ^bytes (bget % :blob))))
    (with-port-inside #'core/read-value-from legacy-source?
      #(is (= {:m1 1 :m2 "two"} (k/multi-get % [:m1 :m2] sync)))))
  (testing "port! between the miss in the current format and the look at the legacy one"
    (with-port-inside #'core/legacy-pairs any-call
      #(is (k/exists? % :m3 sync)))
    (with-port-inside #'core/legacy-pairs any-call
      #(is (= {:three 3} (k/get % :m3 nil sync))))
    (with-port-inside #'core/legacy-pairs any-call
      #(is (= {:m3 {:three 3}} (k/multi-get % [:m3] sync))))))

(deftest a-twin-moved-mid-resolve-is-read-as-moved
  ;; Both encodings hold a complete pair; the reader has read the older
  ;; twin's .meta when port! moves the key, so the newer twin's .meta is gone
  ;; when the reader gets to it. It must not settle for the older twin.
  (let [dir (temp-dir)]
    (try
      (let [[old new] (current-entries dir :t ["old" "new"])]
        (make-legacy! dir :t [[:released old] [:nippy-3-3 new]]))
      (with-store [store dir]
        (let [orig legacy/decode-meta
              fired (atom false)]
          (with-redefs [legacy/decode-meta (fn [& args]
                                             (let [r (apply orig args)]
                                               (when (compare-and-set! fired false true)
                                                 (core/port! store))
                                               r))]
            (is (= "new" (k/get store :t nil sync))))
          (is @fired)))
      (finally (delete-tree dir)))))

(deftest port-retries-a-key-written-while-it-reads-it
  (let [dir (unzip-fixture)]
    (try
      (with-store [store dir]
        (let [orig @#'core/read-value-from
              fired (atom false)
              result (with-redefs-fn {#'core/read-value-from
                                      (fn [b sk r]
                                        (when (and (contains? #{:released :nippy-3-3} (:source r))
                                                   (= sk (key->store-key :m1))
                                                   (compare-and-set! fired false true))
                                          ;; a normal write lands between port!'s
                                          ;; metadata read and its value read
                                          (k/assoc store :m1 99 sync))
                                        (orig b sk r))}
                       #(core/port! store))]
          (is @fired)
          (is (empty? (:failed result)) "not reported as failed")
          (is (= 99 (k/get store :m1 nil sync)))
          (is (false? @(:legacy? (:backing store))))))
      (finally (delete-tree dir)))))

(deftest a-fenced-read-that-never-wrote-does-not-poison-a-later-create
  (let [dir (temp-dir)]
    (try
      (with-store [store dir]
        (k/assoc store :z 1 sync)
        ;; A fenced read of :z, whose write never comes (it threw, or
        ;; konserve's revision check refused it).
        (layout/-read-header (layout/-create-blob (:backing store) (key->store-key :z) sync)
                             (assoc sync :expected-revision 1 :fence-cell (atom nil)))
        (k/dissoc store :z sync)
        (k/assoc store :z 2 (assoc sync :expected-revision k/absent))
        (is (= 2 (k/get store :z nil sync))))
      (finally (delete-tree dir)))))
