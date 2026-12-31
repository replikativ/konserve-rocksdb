(ns konserve-rocksdb.core-test
  (:require [clojure.test :refer [deftest testing is]]
            [konserve.core :as k]
            [konserve.secret :as secret]
            [konserve.store :as store]
            [clojure.java.io :as io]
            [clojure.core.async :refer [<!!]]
            [konserve.compliance-test :refer [compliance-test
                                              conditional-write-compliance-test]]
            [konserve.impl.defaults :refer [key->store-key]]
            [konserve.impl.storage-layout :refer [header-size]]
            [konserve-rocksdb.core :refer [connect-rocksdb-store
                                           delete-rocksdb-store
                                           release-rocksdb]])
  (:import (java.nio ByteBuffer)
           (java.nio.charset StandardCharsets)
           (java.util Arrays)
           (org.rocksdb FlushOptions OptimisticTransactionDB Options RocksDB RocksIterator)))

(deftest rocksdb-compliance-sync-test
  (let [path "/tmp/rocks-db-sync-test"
        _ (delete-rocksdb-store path :opts {:sync? true})
        store  (connect-rocksdb-store path :opts {:sync? true})]
    (testing "Compliance test with synchronous store"
      (compliance-test store))
    (release-rocksdb store)
    (delete-rocksdb-store path :opts {:sync? true})))

(deftest rocksdb-compliance-async-test
  (let [path2 "/tmp/rocks-db-async-test"
        _ (<!! (delete-rocksdb-store path2 :opts {:sync? false}))
        store (<!! (connect-rocksdb-store path2 :opts {:sync? false}))]
    (testing "Compliance test with asynchronous store"
      (compliance-test store))
    (release-rocksdb store)
    (<!! (delete-rocksdb-store path2 :opts {:sync? false}))))

(deftest config-reaches-connect-default-store
  (testing "this built a LITERAL config map and destructured only `:opts`, so
            everything else a caller passed was discarded -- a request for a
            different serializer produced Fressian and said nothing. It also
            shipped `:compressor null-compressor` and `:encryptor
            null-encryptor`, which `connect-default-store` never reads.

            Asserted through a real round trip, because the serializer that
            matters is the one that actually wrote the bytes."
    (let [mk (fn [d & args]
               (try (delete-rocksdb-store d) (catch Exception _ nil))
               (let [s (apply connect-rocksdb-store d args)
                     v {:a (vec (range 50)) :b "x"}]
                 (k/assoc s "c" v {:sync? true})
                 [(:default-serializer s) (= v (k/get s "c" nil {:sync? true}))]))]
      (testing "the default is unchanged"
        (is (= [:FressianSerializer true] (mk "/tmp/krdb-test-default"))))
      (testing "the old top-level spelling reaches the store"
        (is (= [:BoringSerializer true]
               (mk "/tmp/krdb-test-old" :default-serializer :BoringSerializer))))
      (testing "and so does :config :encoding"
        (is (= [:BoringSerializer true]
               (mk "/tmp/krdb-test-enc"
                   :config {:encoding {:serializer :BoringSerializer}})))))))

(deftest rocksdb-conditional-write-test
  (testing "the `:expected-revision` contract.

            The comparison happens inside an optimistic transaction, and both the
            metadata entry and the value entry are written inside it — this backend
            stores a blob as two RocksDB keys, so a fenced write has to cover both
            or it could leave the metadata ahead of the value."
    (let [path "/tmp/rocks-db-cas-test"
          _ (delete-rocksdb-store path :opts {:sync? true})
          store (connect-rocksdb-store path :opts {:sync? true})]
      (try
        (is (= :process (k/conditional-write-domain store))
            "RocksDB holds an exclusive OS lock on the directory, so no other process can reach it")
        (is (k/conditional-dissoc? store) "the contract must not pass by refusing deletes")
        (conditional-write-compliance-test store)
        (finally
          (release-rocksdb store)
          (delete-rocksdb-store path :opts {:sync? true}))))))

(deftest conditional-delete-keeps-a-newer-value
  (testing "a write lands after konserve read the key for a conditional delete and
            before RocksDB deletes. konserve's own check has passed by then, so only
            the transaction can refuse. The other writer is `multi-assoc` and
            `multi-dissoc`, which take no per-key lock."
    (let [path "/tmp/krdb-test-cond-delete"
          opts {:sync? true}
          _ (delete-rocksdb-store path)
          store (connect-rocksdb-store path)
          write-fenced! @#'konserve-rocksdb.core/write-fenced!]
      (try
        (doseq [sync? [true false]
                [change meanwhile] {:replaced #(k/multi-assoc store {% :newer} opts)
                                    :deleted #(k/multi-dissoc store [%] opts)}
                :let [key [:contested sync? change]
                      delete! (fn [rev]
                                (try (let [r (k/dissoc store key {:sync? sync? :expected-revision rev})]
                                       (if sync? r (<!! r)))
                                     (catch Exception e e)))]]
          (k/assoc store key :read opts)
          (let [rev (k/revision store key opts)
                refusal (with-redefs [konserve-rocksdb.core/write-fenced!
                                      (fn [& args]
                                        (meanwhile key)
                                        (apply write-fenced! args))]
                          (delete! rev))]
            (is (= :konserve/revision-mismatch (:type (ex-data refusal)))))
          (when (= :replaced change)
            (is (= :newer (k/get store key nil opts)))
            (is (true? (delete! (k/revision store key opts)))))
          (is (false? (k/exists? store key opts)))
          (with-open [^RocksIterator it (.newIterator ^RocksDB (:db @(:db (:backing store))))]
            (.seekToFirst it)
            (is (false? (.isValid it)) "neither entry is left"))
          (k/assoc store key :again (assoc opts :expected-revision k/absent))
          (is (= :again (k/get store key nil opts)))
          (k/dissoc store key opts))
        (finally
          (release-rocksdb store)
          (delete-rocksdb-store path))))))

(deftest rocksdb-concurrent-fenced-counter-test
  (testing "concurrent increments converge and none is lost.

            READ WHAT THIS DOES AND DOES NOT SHOW. The threads share one store
            instance, because that is the only shape reachable here: RocksDB takes
            an exclusive OS lock on the directory, so a second process cannot open
            it and `connect-rocksdb-store` cannot be called twice.

            konserve's `go-locked` therefore serialises these threads per key, and
            that — not the storage-level fence — is what makes them converge.
            Verified: with `compare-and-put!` replaced by two plain puts, this test
            stays green. It is a test of the whole stack behaving correctly under
            threads, not evidence that the fence works.

            What the fence buys here: the metadata entry and the value entry land
            in ONE transaction, where they used to be two puts that could tear."
    (let [path "/tmp/rocks-db-conc-test"
          _ (delete-rocksdb-store path :opts {:sync? true})
          store (connect-rocksdb-store path :opts {:sync? true})
          threads 4 per-thread 15
          expected (* threads per-thread)
          conflicts (atom 0)
          unexpected (atom [])]
      (try
        (k/assoc-in store [:counter] 0 {:sync? true})
        (let [fs (doall
                  (for [_ (range threads)]
                    (let [store store]
                      (future
                        (dotimes [_ per-thread]
                          (loop [tries 0]
                            (let [rev (k/revision store :counter {:sync? true})
                                  r (try (k/update-in store [:counter] (fnil inc 0)
                                                      {:sync? true :expected-revision rev})
                                         ::ok
                                         (catch Exception e (or (:type (ex-data e)) ::other)))]
                              (cond
                                (= ::ok r) :done
                                (= :konserve/revision-mismatch r)
                                (do (swap! conflicts inc)
                                    (if (< tries 1000)
                                      (recur (inc tries))
                                      (swap! unexpected conj :retries-exhausted)))
                                :else (swap! unexpected conj r)))))))))]
          (doseq [f fs] @f))
        (is (empty? @unexpected) (str "unexpected failures: " (pr-str @unexpected)))
        (is (= expected (k/get-in store [:counter] nil {:sync? true}))
            "every increment must survive")
        (finally
          (release-rocksdb store)
          (delete-rocksdb-store path :opts {:sync? true}))))))

(deftest an-existing-store-opens-with-its-data
  (testing "konserve 0.9.39x connects through the backing's `-store-exists?`,
            then `-open-store` for a store that exists. A second connect to the
            same path must open it, not create it, and must see what the first
            connection wrote."
    (let [path "/tmp/krdb-test-reopen"]
      (try (delete-rocksdb-store path) (catch Exception _ nil))
      (let [s1 (connect-rocksdb-store path)]
        (k/assoc s1 "k" {:v 1} {:sync? true})
        (release-rocksdb s1))
      (let [s2 (connect-rocksdb-store path)]
        (try
          (is (= {:v 1} (k/get s2 "k" nil {:sync? true})))
          (k/assoc s2 "k2" 2 {:sync? true})
          (is (= #{"k" "k2"} (set (map :key (k/keys s2 {:sync? true})))))
          (finally (release-rocksdb s2))))
      (delete-rocksdb-store path))))

(deftest an-empty-directory-is-not-a-store
  (testing "the config-level `store/` functions agree with the backing: a
            directory without RocksDB's CURRENT file is not a store. They
            checked only the directory, so an empty one existed, could not be
            created, and connected as a new database."
    (let [path "/tmp/krdb-test-empty-dir"
          config {:backend :rocksdb :path path :id #uuid "6b3f1c1e-2a9d-4c55-9a51-0d9a1f6f1e01"}]
      (try (delete-rocksdb-store path) (catch Exception _ nil))
      (.mkdirs (io/file path))
      (try
        (is (.isDirectory (io/file path)))
        (is (false? (store/store-exists? config {:sync? true})))
        (is (false? (<!! (store/store-exists? config {:sync? false}))))
        (is (thrown-with-msg? Exception #"does not exist"
                              (store/connect-store config {:sync? true})))
        (let [s (store/create-store config {:sync? true})]
          (try
            (k/assoc s "k" 1 {:sync? true})
            (is (true? (store/store-exists? config {:sync? true})))
            (finally (store/release-store config s {:sync? true}))))
        (is (thrown-with-msg? Exception #"already exists"
                              (store/create-store config {:sync? true})))
        (finally
          (delete-rocksdb-store path))))))

(deftest create-store-in-nested-missing-directory
  (testing "a path whose parent directories do not exist yet is created, not
            rejected by RocksDB's single-level mkdir"
    (let [root (str "/tmp/krdb-test-nested-" (System/nanoTime))
          path (str root "/a/b/cache")
          config {:backend :rocksdb :path path :id #uuid "7a1e0000-0000-0000-0000-000000000001"}]
      (try
        (let [s (store/create-store config {:sync? true})]
          (try
            (k/assoc s :x 1 {:sync? true})
            (is (= 1 (k/get s :x nil {:sync? true})))
            (finally (store/release-store config s {:sync? true}))))
        (is (store/store-exists? config {:sync? true}))
        (finally
          (delete-rocksdb-store path)
          (doseq [f (reverse (file-seq (io/file root)))] (io/delete-file f true)))))))

(deftest the-on-disk-format-has-no-serializer
  (testing "a key is its store key's UTF-8 bytes, a value konserve's bytes as
            they are, and a .meta entry konserve's header followed by its meta"
    (let [path (str "/tmp/krdb-test-format-" (System/nanoTime))
          blob (byte-array (map unchecked-byte (range 300)))]
      (try
        (let [s (connect-rocksdb-store path)]
          (try
            (k/assoc s :edn {:a 1} {:sync? true})
            (k/bassoc s :bin blob {:sync? true})
            (finally (release-rocksdb s))))
        (let [entries (with-open [opts (Options.)
                                  db (RocksDB/openReadOnly opts path)
                                  ^RocksIterator it (.newIterator db)]
                        (.seekToFirst it)
                        (loop [acc {}]
                          (if (.isValid it)
                            (let [k (String. (.key it) StandardCharsets/UTF_8)
                                  v (.value it)]
                              (.next it)
                              (recur (assoc acc k v)))
                            acc)))
              ks (map key->store-key [:edn :bin])]
          (is (= (set (mapcat (fn [sk] [sk (str sk ".meta")]) ks)) (set (keys entries))))
          (is (Arrays/equals blob ^bytes (get entries (key->store-key :bin)))
              "a binary value is stored as written")
          (doseq [sk ks
                  :let [^bytes m (get entries (str sk ".meta"))]]
            (is (= 1 (aget m 0)) "konserve's header comes first (layout version 1)")
            (is (= (- (alength m) header-size) (.getInt (ByteBuffer/wrap m) 4))
                "then exactly the meta-size bytes the header announces")))
        (finally
          (delete-rocksdb-store path))))))

(deftest a-fenced-write-survives-lost-history-but-not-a-write
  (testing "an optimistic transaction validates against the memtables only. When
            enough writes to OTHER keys are flushed between its read and its
            commit, the history is gone and the commit fails with TryAgain
            although nobody wrote the fenced key. `write-fenced!` retries such a
            conflict with a fresh read; a real write in between still refuses it.
            A tiny write buffer makes the lost history cheap to provoke."
    (let [path (str "/tmp/krdb-test-fence-history-" (System/nanoTime))
          write-fenced! @#'konserve-rocksdb.core/write-fenced!
          fences @#'konserve-rocksdb.core/fences
          k (.getBytes "fenced-key")
          v1 (byte-array [1])
          v2 (byte-array [2])]
      (RocksDB/loadLibrary)
      (try
        (with-open [opts (doto (Options.) (.setCreateIfMissing true) (.setWriteBufferSize 65536))
                    db (OptimisticTransactionDB/open opts path)]
          (let [backing {:db (atom {:db db})}
                churn! (fn [tag]
                         (dotimes [i 4]
                           (.put db (.getBytes (str tag "-" i)) (byte-array 100000))
                           (with-open [fo (FlushOptions.)] (.flush db fo))))]
            (.put db k v1)
            (testing "other keys written and flushed after the read"
              (let [attempts (atom 0)
                    check (fn [current]
                            (let [ok ((fences [[k v1]]) current)]
                              (when (= 1 (swap! attempts inc)) (churn! "a"))
                              ok))]
                (is (true? (write-fenced! backing check [[k v2]] [])))
                (is (= 2 @attempts) "the first commit hit TryAgain and was retried")
                (is (Arrays/equals v2 (.get db k)))))
            (testing "the fenced key written after the read, and the history lost too"
              (let [attempts (atom 0)
                    check (fn [current]
                            (let [ok ((fences [[k v2]]) current)]
                              (when (= 1 (swap! attempts inc))
                                (.put db k (byte-array [9]))
                                (churn! "b"))
                              ok))]
                (is (false? (write-fenced! backing check [[k v1]] [])))
                (is (= 2 @attempts) "retried once, and the fresh read saw the write")
                (is (Arrays/equals (byte-array [9]) (.get db k)))))))
        (finally
          (doseq [f (reverse (file-seq (io/file path)))] (io/delete-file f true)))))))

(deftest wrapped-encryption-through-store-api
  (let [id (random-uuid)
        opts {:sync? true}
        key (secret/secret (apply str (repeat 64 "a")))
        spec (assoc {:backend :rocksdb :id id :path (str "/tmp/konserve-rocksdb-" id)}
                    :config {:encoding {:encryptor {:type :aes-gcm :key key}}})]
    (try
      (let [created (store/create-store spec opts)]
        (try
          (is (= key (get-in created [:config :encryptor :key])))
          (k/assoc created :example 42 opts)
          (finally (store/release-store spec created opts))))
      (let [connected (store/connect-store spec opts)]
        (try
          (is (= key (get-in connected [:config :encryptor :key])))
          (is (= 42 (k/get connected :example nil opts)))
          (finally (store/release-store spec connected opts))))
      (finally (store/delete-store spec opts)))))
