(ns konserve-rocksdb.gc-test
  "Paged key listing and batch deletion, the two things `konserve.gc/sweep!`
  uses to avoid listing every key at once."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.core.async :refer [<!!]]
            [clj-rocksdb :as rocksdb]
            [konserve.core :as k]
            [konserve.gc :as gc]
            [konserve.impl.storage-layout :as layout]
            [konserve-rocksdb.core :refer [connect-rocksdb-store
                                           delete-rocksdb-store
                                           release-rocksdb]])
  (:import (java.util Date)))

(defn- with-store [path f]
  (try (delete-rocksdb-store path) (catch Exception _ nil))
  (let [store (connect-rocksdb-store path)]
    (try (f store)
         (finally
           (release-rocksdb store)
           (delete-rocksdb-store path)))))

(defn- physical-keys
  "Every key in the database, `.meta` entries included."
  [store]
  (with-open [it (rocksdb/iterator @(:db (:backing store)))]
    (mapv first it)))

(defn- page [backing cursor limit sync?]
  (if sync?
    (layout/-key-page-blobs backing cursor {:sync? true :limit limit})
    (let [r (<!! (layout/-key-page-blobs backing cursor {:sync? false :limit limit}))]
      (if (instance? Throwable r) (throw r) r))))

(defn- all-pages
  "Pages from the start until the cursor ends, failing after `max-pages`."
  [backing limit sync?]
  (loop [cursor nil pages [] n 0]
    (when (> n 100) (throw (ex-info "pagination did not end" {:pages pages})))
    (let [p (page backing cursor limit sync?)
          pages (conj pages p)]
      (if-let [c (:cursor p)] (recur c pages (inc n)) pages))))

(defn- listed-keys [backing]
  (vec (layout/-keys backing {:sync? true})))

(deftest key-pages
  (doseq [sync? [true false]]
    (testing (str "sync? " sync?)
      (with-store (str "/tmp/krdb-test-pages-" sync?)
        (fn [store]
          (let [backing (:backing store)]
            (testing "an empty store is one empty, final page"
              (is (= {:keys [] :cursor nil} (page backing nil 5 sync?))))
            (dotimes [i 23] (k/assoc store [:k i] {:v i} {:sync? true}))
            ;; Not a konserve blob: pages list what `-keys` lists, artifacts
            ;; included, and leave it to konserve to skip them.
            (rocksdb/put @(:db backing) "artifact.tmp" (.getBytes "x"))
            (let [listed (listed-keys backing)
                  whole (page backing nil 1000 sync?)]
              (is (= 24 (count listed)))
              (testing "a page larger than the store holds every key and ends"
                (is (nil? (:cursor whole)))
                (is (= (set listed) (set (:keys whole))))
                (is (= (count listed) (count (:keys whole))) "no key twice"))
              (testing "several pages: each within the limit, together every key once, in order"
                (let [pages (all-pages backing 5 sync?)]
                  (is (<= 5 (count pages)))
                  (is (every? #(<= (count (:keys %)) 5) pages))
                  (is (= (:keys whole) (vec (mapcat :keys pages))))
                  (is (nil? (:cursor (peek pages))))))
              (testing "a limit of one"
                (is (= (:keys whole) (vec (mapcat :keys (all-pages backing 1 sync?))))))
              (testing "the cursor is the page's last key"
                (let [p (page backing nil 5 sync?)]
                  (is (= (peek (:keys p)) (:cursor p)))))
              (testing "a cursor at the last key ends the scan"
                (is (= {:keys [] :cursor nil} (page backing (peek (:keys whole)) 5 sync?))))
              (testing "a cursor deleted since its page resumes after it"
                (let [p1 (page backing nil 5 sync?)
                      cursor (:cursor p1)]
                  (rocksdb/delete @(:db backing) cursor)
                  (is (= (take 5 (drop 5 (:keys whole)))
                         (:keys (page backing cursor 5 sync?)))))))))))))

(deftest batch-deletion
  (doseq [sync? [true false]]
    (testing (str "sync? " sync?)
      (with-store (str "/tmp/krdb-test-batch-" sync?)
        (fn [store]
          (let [opts {:sync? sync?}
                run (fn [ch] (if sync? ch (let [r (<!! ch)] (if (instance? Throwable r) (throw r) r))))
                ks (mapv #(vector :k %) (range 150))
                missing [[:missing 1] [:missing 2]]]
            (is (k/batch-delete-capable? store)
                "derived from `-multi-delete-blobs`: the store is in place")
            (doseq [key ks] (k/assoc store key 1 {:sync? true}))
            (testing "deleted and missing keys are all reported deleted, in more than one chunk"
              (let [calls (atom 0)
                    orig @#'konserve-rocksdb.core/write!]
                (with-redefs [konserve-rocksdb.core/write! (fn [b puts deletes] (when (seq deletes) (swap! calls inc)) (orig b puts deletes))]
                  (is (= (set (concat ks missing))
                         (set (run (k/batch-dissoc store (concat ks missing) opts))))))
                (is (= 2 @calls) "152 keys, chunks of 100"))
              (is (empty? (k/keys store {:sync? true})))
              (is (empty? (physical-keys store)) "the .meta entries are gone too"))
            (testing "a key whose value is gone but whose .meta stayed is deleted whole"
              (k/assoc store [:orphan] 1 {:sync? true})
              (let [value-key (first (filter #(not (.endsWith ^String % ".meta")) (physical-keys store)))]
                (rocksdb/delete @(:db (:backing store)) value-key))
              (is (= 1 (count (physical-keys store))) "only the .meta entry is left")
              (is (= #{[:orphan]} (set (run (k/batch-dissoc store [[:orphan]] opts)))))
              (is (empty? (physical-keys store))))
            (testing "a single-key dissoc deletes the .meta entry too"
              (k/assoc store [:single] 1 {:sync? true})
              (is (= 2 (count (physical-keys store))))
              (k/dissoc store [:single] {:sync? true})
              (is (empty? (physical-keys store))))
            (testing "writes and deletes do not go through clj-rocksdb's batch,
                      which leaks a native WriteOptions per call"
              (with-redefs [rocksdb/batch (fn [& _] (throw (ex-info "rocksdb/batch used" {})))]
                (k/assoc store [:w] 1 {:sync? true})
                (k/assoc store [:w] 2 {:sync? true})
                (k/dissoc store [:w] {:sync? true})
                (k/assoc store [:w] 3 {:sync? true})
                (is (= #{[:w]} (set (run (k/batch-dissoc store [[:w]] opts))))))
              (is (empty? (physical-keys store))))
            (testing "an unfenced write puts the value and its .meta in one write"
              (let [orig @#'konserve-rocksdb.core/write!
                    orig-put rocksdb/put
                    writes (atom [])
                    puts (atom [])]
                (with-redefs [konserve-rocksdb.core/write! (fn [b puts deletes] (swap! writes conj {:put puts :delete deletes}) (orig b puts deletes))
                              rocksdb/put (fn [db k v] (swap! puts conj k) (orig-put db k v))]
                  (k/assoc store [:one-write] 1 {:sync? true}))
                (is (some #(= 2 (count (:put %))) @writes) "two entries, one write")
                (is (not-any? #(.endsWith ^String % ".meta") @puts) "no separate metadata put")
                (is (= 1 (k/get store [:one-write] nil {:sync? true})))
                (k/dissoc store [:one-write] {:sync? true})))
            (testing "a failed chunk is reported failed and its keys stay"
              (doseq [key ks] (k/assoc store key 1 {:sync? true}))
              (let [orig @#'konserve-rocksdb.core/write!
                    first-delete (atom true)
                    e (with-redefs [konserve-rocksdb.core/write!
                                    (fn [b puts deletes]
                                      (if (and (seq deletes) (compare-and-set! first-delete true false))
                                        (throw (ex-info "injected write failure" {}))
                                        (orig b puts deletes)))]
                        (try (run (k/batch-dissoc store ks opts)) nil
                             (catch Exception e e)))
                    {:keys [deleted failed]} (ex-data e)]
                (is (some? e) "a partial failure throws")
                (is (= 50 (count deleted)))
                (is (= 100 (count failed)))
                (is (= (set ks) (into (set deleted) (keys failed))))
                (is (every? #(= 1 (k/get store % nil {:sync? true})) (keys failed)))
                (is (every? #(nil? (k/get store % nil {:sync? true})) deleted))))))))))

(deftest sweep-reads-pages-and-deletes-in-batches
  (doseq [sync? [true false]]
    (testing (str "sync? " sync?)
      (with-store (str "/tmp/krdb-test-sweep-" sync?)
        (fn [store]
          (let [ks (mapv #(vector :k %) (range 20))
                reachable (set (take 7 ks))
                unreachable (set (drop 7 ks))
                pages (atom 0)
                multi-deletes (atom 0)
                page-fn @#'konserve-rocksdb.core/key-page
                batch-fn @#'konserve-rocksdb.core/write!
                refuse (fn [what] (fn [& _] (throw (ex-info (str "sweep used " what) {}))))]
            (doseq [key ks] (k/assoc store key {:v key} {:sync? true}))
            (is (k/batch-delete-capable? store) "so sweep! deletes through batch-dissoc")
            (Thread/sleep 5)
            (let [cutoff (Date.)
                  ;; Observed at the RocksDB calls and konserve's public API:
                  ;; konserve calls the backing's protocol methods through
                  ;; call-site caches, past any redef. `-keys` reads pages of
                  ;; 1000, so a full listing would be one page, not five;
                  ;; sweep!'s two other ways to delete are `k/multi-dissoc` and
                  ;; `k/dissoc`.
                  deleted (with-redefs [rocksdb/iterator (refuse "a full listing")
                                        k/multi-dissoc (refuse "the atomic multi-key fallback")
                                        k/dissoc (refuse "single-key deletes")
                                        konserve-rocksdb.core/key-page (fn [db c limit] (swap! pages inc) (page-fn db c limit))
                                        konserve-rocksdb.core/write! (fn [b puts deletes] (when (seq deletes) (swap! multi-deletes inc)) (batch-fn b puts deletes))]
                            (if sync?
                              (gc/sweep! store reachable cutoff 3 {:sync? true :page-size 4})
                              (let [r (<!! (gc/sweep! store reachable cutoff 3 {:sync? false :page-size 4}))]
                                (if (instance? Throwable r) (throw r) r))))]
              (is (= unreachable deleted) "exactly the unreachable keys")
              (is (<= 5 @pages) "20 keys in pages of 4: no full listing")
              (is (pos? @multi-deletes) "deleted through the derived batch path")
              (is (= reachable (set (map :key (k/keys store {:sync? true})))))
              (is (= 14 (count (physical-keys store))) "a value and a .meta entry per reachable key")
              (is (every? #(= {:v %} (k/get store % nil {:sync? true})) reachable)))))))))
