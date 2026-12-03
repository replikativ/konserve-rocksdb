;; Writes the nippy samples legacy_test.clj reads, as EDN of base64 strings, to
;; stdout. Run once per nippy version konserve-rocksdb shipped with:
;;
;;   clojure -Sdeps '{:deps {com.taoensso/nippy {:mvn/version "3.1.1"}}}' \
;;     -M test/konserve_rocksdb/fixtures/nippy_samples.clj > nippy-3.1.1.edn
;;
;; The values mirror what konserve-rocksdb froze: string keys, byte-array
;; values (over 8 KiB nippy compresses them with LZ4), {:header :meta} maps of
;; byte arrays, and nil.
(require '[taoensso.nippy :as nippy])

(defn pattern [n] (byte-array (map #(unchecked-byte (* 7 %)) (range n))))
(defn noise [n] (let [ba (byte-array n)] (.nextBytes (java.util.Random. 42) ba) ba))

(def samples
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

(prn (into (sorted-map)
           (map (fn [[k v]] [k (.encodeToString (java.util.Base64/getEncoder) (nippy/freeze v))]))
           samples))
