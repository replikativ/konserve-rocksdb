;; Writes the store fixture legacy_test.clj opens, with a RELEASED
;; konserve-rocksdb (here 0.2.26, the last on nippy):
;;
;;   clojure -Sdeps '{:deps {org.replikativ/konserve-rocksdb {:mvn/version "0.2.26"}}}' \
;;     -M test/konserve_rocksdb/fixtures/write_store.clj /tmp/store-0.2.26
;;
;; then zip the directory's contents (without the LOG files) into
;; konserve-rocksdb-0.2.26-store.zip. `expected` in legacy_test.clj must
;; match what is written here.
(require '[konserve-rocksdb.core :refer [connect-rocksdb-store release-rocksdb]]
         '[konserve.core :as k])

(defn pattern [n] (byte-array (map #(unchecked-byte (* 7 %)) (range n))))
(defn noise [n] (let [ba (byte-array n)] (.nextBytes (java.util.Random. 42) ba) ba))

(let [store (connect-rocksdb-store (first *command-line-args*) :opts {:sync? true})
      opts {:sync? true}]
  (k/assoc store :small {:a 1 :b "two"} opts)
  (k/update-in store [:small :a] inc opts)
  (k/assoc store "string-key" [1 2 3] opts)
  (k/assoc store [:vector :key] #{:x :y} opts)
  (k/assoc store :big (vec (range 5000)) opts)
  (k/bassoc store :blob (pattern 20000) opts)
  (k/bassoc store :noise (noise 12000) opts)
  (k/multi-assoc store {:m1 1 :m2 "two" :m3 {:three 3}} opts)
  (k/assoc store :gone 1 opts)
  (k/dissoc store :gone opts)
  (release-rocksdb store)
  (shutdown-agents))
