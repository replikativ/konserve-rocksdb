(ns konserve-rocksdb.legacy-test
  "Stores written with nippy (konserve-rocksdb 0.2.26 and earlier) open, are
   converted to boring, and keep every key. The fixtures are bytes written by
   released code; fixtures/*.clj are the scripts that wrote them."
  (:require [clj-rocksdb]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest testing is]]
            [konserve.core :as k]
            [konserve-rocksdb.core :as core :refer [connect-rocksdb-store release-rocksdb]]
            [konserve-rocksdb.legacy :as legacy])
  (:import (java.nio.file Files)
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

(defn- raw-keys
  "Every key of the database at `path`, as raw bytes, through RocksDB itself."
  [path]
  (with-open [opts (Options.)
              db (RocksDB/openReadOnly opts (str path))
              ^RocksIterator it (.newIterator db)]
    (.seekToFirst it)
    (loop [acc []]
      (if (.isValid it)
        (let [k (.key it)] (.next it) (recur (conj acc k)))
        acc))))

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
          [k ba] (samples version)]
    (is (same? (get sample-values k) (legacy/thaw ba))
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

(deftest unreadable-entries-are-refused
  (is (thrown? clojure.lang.ExceptionInfo (legacy/thaw (byte-array [78 80 89 0 81]))))
  (is (thrown? clojure.lang.ExceptionInfo (legacy/thaw (byte-array [78 80 89 2 3])))
      "encrypted")
  (is (thrown? clojure.lang.ExceptionInfo (legacy/thaw (byte-array [78 80 89 0 3 3])))
      "trailing bytes")
  (is (thrown? clojure.lang.ExceptionInfo (legacy/thaw (byte-array [78 80 89 0 13 127 0 0 0])))
      "truncated"))

;; ---------------------------------------------------------------------------
;; Which of two legacy twins survives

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
          (is (same? (:meta sample-values) (clj-rocksdb/get rdb (:meta-key sample-values)))
              "a key only nippy 3.3.0 wrote is recovered")
          (finally (.close ^java.io.Closeable rdb))))
      (is (= 3 (count (raw-keys path))))
      (finally (delete-tree dir)))))
