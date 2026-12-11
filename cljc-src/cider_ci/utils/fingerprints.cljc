(ns cider-ci.utils.fingerprints
  "Key fingerprints as compared throughout: GPG fingerprints are hex and
   compared case-insensitively (stored upper case, as BouncyCastle prints
   them); SSH fingerprints are `SHA256:<base64>` and case sensitive. The same
   rule lives in SQL as cider_ci_normalize_fingerprint (migration 48)."
  (:require [clojure.string :as str]))

(defn normalize
  "The comparable form of a fingerprint: hex upper-cased, anything else
   (SHA256:...) as it is; nil for nil or blank."
  [fp]
  (when-let [s (some-> fp str str/trim not-empty)]
    (if (re-matches #"[0-9a-fA-F]+" s) (str/upper-case s) s)))

(defn ssh? [fp]
  (boolean (some-> fp str (str/starts-with? "SHA256:"))))
