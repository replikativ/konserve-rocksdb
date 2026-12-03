;; Writes the oracle samples legacy_test.clj checks the hand-written decoder
;; against: what one nippy version froze, for values whose expected form the
;; test derives from their description. Run once per nippy version
;; konserve-rocksdb shipped with or that might be met (3.10.0):
;;
;;   clojure -Sdeps '{:deps {com.taoensso/nippy {:mvn/version "3.4.2"}}}' \
;;     -M test/konserve_rocksdb/fixtures/nippy_oracle.clj \
;;     test/konserve_rocksdb/fixtures/nippy-oracle-3.4.2.edn.gz
;;
;; Output: gzipped EDN, {:version v :samples [[description envelope base64] ...]}.
;; Descriptions (see `oracle-value` in legacy_test.clj):
;;   [:str n]   n ASCII chars          [:ustr n]  n two-byte chars
;;   [:bytes n] the pattern of n bytes [:meta h m] {:header pattern-h :meta pattern-m}
;;   [:nil]
;; Envelopes: :auto (what konserve-rocksdb's plain `freeze` produced), :none,
;; :lz4, and :zstd where this nippy version has it.
(require '[taoensso.nippy :as nippy])

(defn pattern [n] (byte-array (map #(unchecked-byte (* 7 %)) (range n))))

(defn value [[kind a b]]
  (case kind
    :str (apply str (map #(char (+ 97 (mod % 26))) (range a)))
    :ustr (apply str (repeat a \é))
    :bytes (pattern a)
    :meta {:header (pattern a) :meta (pattern b)}
    :nil nil))

(def str-lengths [0 1 2 31 32 63 64 100 126 127 128 129 200 254 255 256 257 1000
                  8180 8183 8184 8185 8186 8187 8188 8189 8190 8191 8192 8193 9000
                  32767 32768 40000])
(def bytes-sizes [0 1 2 100 127 128 129 254 255 256 257 1000 8191 8192 8193
                  32767 32768 65535 65536 65537 100000])

(def descriptions
  (concat (map (fn [n] [:str n]) str-lengths)
          (map (fn [n] [:ustr n]) [1 63 64 127 128 4096 16384 16385])
          (map (fn [n] [:bytes n]) bytes-sizes)
          [[:meta 20 0] [:meta 20 1] [:meta 20 300] [:meta 20 70000] [:nil]]))

(def envelopes
  (cond-> {:auto nil :none {:compressor nil} :lz4 {:compressor nippy/lz4-compressor}}
    (resolve 'taoensso.nippy/zstd-compressor)
    (assoc :zstd {:compressor @(resolve 'taoensso.nippy/zstd-compressor)})))

(let [enc (java.util.Base64/getEncoder)
      out (first *command-line-args*)
      samples (vec (for [d descriptions
                         [env opts] (sort-by key envelopes)]
                     [d env (.encodeToString enc (if opts (nippy/freeze (value d) opts) (nippy/freeze (value d))))]))]
  (with-open [w (java.io.OutputStreamWriter.
                 (java.util.zip.GZIPOutputStream. (java.io.FileOutputStream. ^String out)) "UTF-8")]
    (binding [*out* w]
      (prn {:version (str (some-> (resolve 'taoensso.nippy/nippy-version) deref)) :samples samples})))
  (println "wrote" (count samples) "samples to" out))
