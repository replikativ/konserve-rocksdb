(ns konserve-rocksdb.legacy-test
  "Stores written with nippy (konserve-rocksdb 0.2.26 and earlier) open, are
   converted to the raw-byte format, and keep every key. The fixtures are
   bytes written by released code; fixtures/*.clj are the scripts that wrote
   them."
  (:require [clj-rocksdb]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest testing is]]
            [konserve.core :as k]
            [konserve.impl.storage-layout :refer [header-size]]
            [konserve-rocksdb.core :as core :refer [connect-rocksdb-store release-rocksdb]]
            [konserve-rocksdb.legacy :as legacy]
            [taoensso.nippy :as nippy])
  (:import (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util Arrays Base64)
           (java.util.zip ZipInputStream)
           (org.rocksdb Options RocksDB RocksIterator)))

(defn- pattern [n] (byte-array (map #(unchecked-byte (* 7 %)) (range n))))
(defn- noise [n] (let [ba (byte-array n)] (.nextBytes (java.util.Random. 42) ba) ba))

(defn- temp-dir ^java.io.File []
  (.toFile (Files/createTempDirectory "krdb-legacy" (make-array FileAttribute 0))))

(defn- delete-tree [^java.io.File f]
  (when (.isDirectory f)
    (doseq [c (.listFiles f)] (delete-tree c)))
  (.delete f))

(defn- unzip-fixture
  "The zipped store fixture `resource`, extracted into a fresh directory: RocksDB
   writes to a database it opens, and the fixture must stay as released."
  ^java.io.File [resource]
  (let [dir (temp-dir)]
    (with-open [in (ZipInputStream. (io/input-stream (io/resource resource)))]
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
   itself."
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

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))
(defn- str-of ^String [^bytes ba] (String. ba StandardCharsets/UTF_8))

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
          {:sync? true}))

(defn- check-contents [store]
  (is (= (set (concat (keys expected) (keys expected-binary)))
         (set (map :key (k/keys store {:sync? true}))))
      "every key is listed, and :gone stays gone")
  (doseq [[key v] expected]
    (is (= v (k/get store key nil {:sync? true})) (str "value of " (pr-str key))))
  (doseq [[key ^bytes v] expected-binary]
    (is (Arrays/equals v ^bytes (bget store key)) (str "binary value of " (pr-str key)))))

(deftest a-store-written-by-0-2-26-opens-with-every-key
  (let [dir (unzip-fixture "konserve_rocksdb/fixtures/konserve-rocksdb-0.2.26-store.zip")
        path (str dir)]
    (try
      (testing "the fixture really is nippy-encoded"
        (let [ks (raw-keys path)]
          (is (seq ks))
          (is (every? legacy/legacy-bytes? ks))))
      (let [store (connect-rocksdb-store path)]
        (try
          (testing "opening converts it, and every key and value reads back"
            (check-contents store)
            (is (not-any? legacy/legacy-bytes? (raw-keys path))
                "no nippy key is left"))
          (testing "converted entries are in the raw format"
            (let [entries (raw-entries path)]
              (is (every? #(re-matches #"[0-9a-f-]{36}\.ksv(\.meta)?" (str-of (first %))) entries)
                  "keys are konserve's store keys as UTF-8")
              (doseq [[k ^bytes v] entries
                      :when (.endsWith (str-of k) ".meta")]
                (is (= 1 (aget v 0)) "a .meta entry starts with konserve's header (layout version 1)")
                (is (= (- (alength v) header-size)
                       (.getInt (java.nio.ByteBuffer/wrap v) 4))
                    "and the header's meta size is the rest of the entry"))))
          (testing "the converted store takes writes, including fenced ones"
            (k/assoc store :after 42 {:sync? true})
            (is (= 42 (k/get store :after nil {:sync? true})))
            (k/update-in store [:small :a] inc {:sync? true})
            (is (= 3 (k/get-in store [:small :a] nil {:sync? true}))))
          (finally (release-rocksdb store))))
      (testing "reopening finds nothing left to convert"
        (let [store (connect-rocksdb-store path)]
          (try
            (is (= 3 (k/get-in store [:small :a] nil {:sync? true})))
            (is (= 0 (core/migrate-legacy! @(:db (:backing store)))))
            (finally (release-rocksdb store)))))
      (finally (delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; The reader against nippy's own bytes

(defn- samples [version]
  (into {}
        (map (fn [[k s]] [k (.decode (Base64/getDecoder) ^String s)]))
        (edn/read-string (slurp (io/resource (str "konserve_rocksdb/fixtures/nippy-" version ".edn"))))))

(def ^:private sample-values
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

(defn- same? [a b]
  (cond (bytes? a) (and (bytes? b) (Arrays/equals ^bytes a ^bytes b))
        (map? a) (and (map? b) (= (set (keys a)) (set (keys b)))
                      (every? #(same? (get a %) (get b %)) (keys a)))
        :else (= a b)))

(deftest thaws-what-every-shipped-nippy-froze
  (doseq [version ["3.1.1" "3.3.0" "3.4.2"]
          [k ba] (samples version)
          :let [raw-key (.getBytes "test")
                thawed (case k
                         (:short-key :meta-key :empty-key :long-key) (legacy/thaw-key ba)
                         :meta (legacy/thaw-meta ba raw-key)
                         (legacy/thaw-value ba raw-key))]]
    (is (same? (get sample-values k) thawed)
        (str "nippy " version " " k))))

(deftest released-key-bytes-are-what-releases-wrote
  (doseq [version ["3.1.1" "3.4.2"]
          :let [s (samples version)]
          k [:short-key :meta-key :empty-key :long-key]]
    (is (Arrays/equals ^bytes (get s k) (legacy/released-key-bytes (get sample-values k)))
        (str "nippy " version " " k)))
  (testing "nippy 3.3.0 wrote short strings differently, which is how its keys are told apart"
    (let [s (samples "3.3.0")]
      (is (not (Arrays/equals ^bytes (:short-key s)
                              (legacy/released-key-bytes (:short-key sample-values))))))))

(defrecord SomeRecord [x])

(deftest unreadable-entries-are-refused
  (let [k (.getBytes "test")
        refused? (fn [f ba]
                   (try (f ba k) false
                        (catch clojure.lang.ExceptionInfo e
                          (= :konserve-rocksdb/unreadable-legacy-entry (:type (ex-data e))))))]
    (is (refused? legacy/thaw-value (byte-array [78 80 89 0 81])) "unknown type id")
    (is (refused? legacy/thaw-value (byte-array [78 80 89 2 3])) "encrypted")
    (is (refused? legacy/thaw-value (byte-array [78 80 89 0 13 127 0 0 0])) "truncated")
    (is (refused? legacy/thaw-value (byte-array [1 2 3 4])) "no nippy header")
    (testing "a well-formed entry of a type konserve-rocksdb never froze"
      (is (refused? legacy/thaw-value (nippy/freeze "a string")))
      (is (refused? legacy/thaw-value (nippy/freeze {:header (byte-array 20) :meta (byte-array 1)})))
      (is (refused? legacy/thaw-value (nippy/freeze (->SomeRecord 1))))
      (is (refused? legacy/thaw-value (nippy/freeze (java.util.concurrent.atomic.AtomicLong. 1)))
          "Serializable: the empty allowlist quarantines it, and the quarantine map is refused")
      (is (refused? legacy/thaw-meta (nippy/freeze (byte-array 3))))
      (is (refused? legacy/thaw-meta (nippy/freeze {:header (byte-array 20)})))
      (is (refused? legacy/thaw-meta (nippy/freeze {:header (byte-array 20) :meta "m"})))
      (is (refused? legacy/thaw-meta (nippy/freeze {:header (byte-array 20) :meta (byte-array 1) :x 1})))
      (is (refused? (fn [ba _] (legacy/thaw-key ba)) (nippy/freeze :keyword))))
    (testing "nil, a backup copy of an absent key, is accepted for values and metadata"
      (is (nil? (legacy/thaw-value (nippy/freeze nil) k)))
      (is (nil? (legacy/thaw-meta (nippy/freeze nil) k))))))

;; ---------------------------------------------------------------------------
;; Which of two twins survives

(defn- meta-bytes ^bytes [{:keys [^bytes header ^bytes meta]}]
  (let [out (byte-array (+ (alength header) (alength meta)))]
    (System/arraycopy header 0 out 0 (alength header))
    (System/arraycopy meta 0 out (alength header) (alength meta))
    out))

(defn- raw-put! [path kvs]
  (with-open [opts (doto (Options.) (.setCreateIfMissing true))
              db (RocksDB/open opts (str path))]
    (doseq [[^bytes k ^bytes v] kvs]
      (.put db k v))))

(deftest a-nippy-3-3-0-key-fills-gaps-but-never-replaces-a-released-one
  (let [s330 (samples "3.3.0")
        s342 (samples "3.4.2")
        long-key (:long-key sample-values)
        dir (temp-dir)
        path (str dir)]
    (try
      (raw-put! path [;; one store key in both encodings, short and 200 bytes
                      ;; long, so the 3.3.0 entry sorts after the released one
                      ;; once and before it once
                      [(:short-key s330) (:medium-bytes s330)]
                      [(:short-key s342) (:small-bytes s342)]
                      [(:long-key s330) (:medium-bytes s330)]
                      [(:long-key s342) (:small-bytes s342)]
                      ;; and one only a 3.3.0 build wrote
                      [(:meta-key s330) (:meta s330)]])
      (let [rdb (clj-rocksdb/create-db path core/rocks-db-config)]
        (try
          (is (= 5 (core/migrate-legacy! rdb)))
          (doseq [k [(:short-key sample-values) long-key]]
            (is (Arrays/equals ^bytes (pattern 100) ^bytes (clj-rocksdb/get rdb k))
                "the released encoding's entry is the one kept"))
          (is (Arrays/equals (meta-bytes (:meta sample-values))
                             ^bytes (clj-rocksdb/get rdb (:meta-key sample-values)))
              "a key only nippy 3.3.0 wrote is recovered")
          (finally (.close ^java.io.Closeable rdb))))
      (is (= 3 (count (raw-keys path))))
      (finally (delete-tree dir)))))

(deftest a-legacy-entry-beside-a-current-one-wins
  ;; Both encodings of one store key: what an older release leaves when it
  ;; writes to a store this version has (partly) converted. The legacy entry
  ;; is the later write, so it wins, in the batch that deletes it.
  (let [dir (temp-dir)
        path (str dir)
        sk "0123e4567-e89b-12d3-a456-426614174000.ksv"
        mk (str sk ".meta")
        gone "1123e4567-e89b-12d3-a456-426614174000.ksv.backup"
        current-only "2123e4567-e89b-12d3-a456-426614174000.ksv"
        legacy-only "3123e4567-e89b-12d3-a456-426614174000.ksv"
        old-meta {:header (byte-array 20 (byte 1)) :meta (pattern 7)}
        new-meta {:header (byte-array 20 (byte 1)) :meta (pattern 9)}]
    (try
      (raw-put! path [;; current format, older
                      [(utf8 sk) (pattern 10)]
                      [(utf8 mk) (meta-bytes old-meta)]
                      [(utf8 gone) (pattern 3)]
                      [(utf8 current-only) (pattern 4)]
                      ;; legacy, newer, keys in the encoding releases wrote
                      ;; (nippy 3.10 itself freezes strings like 3.3.0 did)
                      [(legacy/released-key-bytes sk) (nippy/freeze (pattern 11))]
                      [(legacy/released-key-bytes mk) (nippy/freeze new-meta)]
                      [(legacy/released-key-bytes gone) (nippy/freeze nil)]
                      [(legacy/released-key-bytes legacy-only) (nippy/freeze (pattern 5))]])
      (let [rdb (clj-rocksdb/create-db path core/rocks-db-config)]
        (try
          (is (= 4 (core/migrate-legacy! rdb)))
          (is (Arrays/equals (pattern 11) ^bytes (clj-rocksdb/get rdb sk)) "the legacy value wins")
          (is (Arrays/equals (meta-bytes new-meta) ^bytes (clj-rocksdb/get rdb mk))
              "the legacy metadata wins")
          (is (nil? (clj-rocksdb/get rdb gone))
              "a legacy nil (a backup of an absent key) wins too: the key is absent")
          (is (Arrays/equals (pattern 4) ^bytes (clj-rocksdb/get rdb current-only))
              "a current entry with no legacy twin is untouched")
          (is (Arrays/equals (pattern 5) ^bytes (clj-rocksdb/get rdb legacy-only)))
          (finally (.close ^java.io.Closeable rdb))))
      (is (= #{sk mk current-only legacy-only} (set (map str-of (raw-keys path)))))
      (finally (delete-tree dir)))))

(deftest an-unexpected-legacy-entry-aborts-and-deletes-nothing
  (doseq [[what bad-value] {"a non-allowlisted Serializable class"
                            (nippy/freeze (java.util.concurrent.atomic.AtomicLong. 7))
                            "a record" (nippy/freeze (->SomeRecord 1))
                            "a string where bytes belong" (nippy/freeze "not bytes")}]
    (testing what
      (let [dir (temp-dir)
            path (str dir)
            ok "0123e4567-e89b-12d3-a456-426614174000.ksv"
            bad "f123e4567-e89b-12d3-a456-426614174000.ksv"
            current "e123e4567-e89b-12d3-a456-426614174000.ksv"]
        (try
          (raw-put! path [[(nippy/freeze ok) (nippy/freeze (pattern 5))]
                          [(nippy/freeze bad) bad-value]
                          [(utf8 current) (pattern 6)]])
          (let [before (raw-entries path)
                e (try (connect-rocksdb-store path) nil
                       (catch Exception e e))]
            (is (some? e) "the store does not open")
            (is (= :konserve-rocksdb/unreadable-legacy-entry
                   (some #(:type (ex-data %)) (take-while some? (iterate ex-cause e))))
                "with the conversion's error")
            (let [after (raw-entries path)]
              (is (= (count before) (count after)))
              (is (every? true? (map (fn [[k1 v1] [k2 v2]]
                                       (and (Arrays/equals ^bytes k1 ^bytes k2)
                                            (Arrays/equals ^bytes v1 ^bytes v2)))
                                     before after))
                  "every entry is as it was: the batch holding the bad entry was not written")))
          (finally (delete-tree dir)))))))

(deftest no-current-key-starts-with-the-legacy-prefix
  (let [dir (temp-dir)
        path (str dir)]
    (try
      (let [rdb (clj-rocksdb/create-db path core/rocks-db-config)]
        (try
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"may not start with \"NPY\""
                                (clj-rocksdb/put rdb "NPY.ksv" (byte-array 1))))
          (clj-rocksdb/put rdb "NPX" (byte-array 1))
          (is (= ["NPX"] (map first (clj-rocksdb/iterator rdb))))
          (finally (.close ^java.io.Closeable rdb))))
      (finally (delete-tree dir)))))
