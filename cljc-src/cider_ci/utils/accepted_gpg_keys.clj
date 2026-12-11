(ns cider-ci.utils.accepted-gpg-keys
  "Which commit signatures an executor accepts trials for: a list of public
   GPG keys (ASCII armored) and a list of SSH signing keys (public key
   lines). With keys the executor only runs trials of commits signed with
   one of them; with no keys at all it accepts any commit, signed or not.

   The executor reports its keys as one list of entries on every sync: for
   a GPG key {:fingerprint (primary key) :fingerprints (primary and subkeys)
   :key_id :user_ids}, for an SSH key {:type \"ssh\" :fingerprint
   :fingerprints :key_type :comment}. The server stores them and only
   dispatches matching trials (`cider_ci_signature_accepted` in SQL, by the
   commit's verified signature_fingerprint). The executor verifies the
   signature itself before anything runs, with the keys as the only trust
   anchor. A key that cannot be parsed becomes {:error ...} without
   fingerprints: it matches nothing (fail closed) and is shown on the
   executor's page.

   See docs/executors/accepted-gpg-keys.md."
  (:require
    [cider-ci.utils.fingerprints :as fingerprints]
    [cider-ci.utils.git-gpg :as git-gpg]
    [cider-ci.utils.ssh-sig :as ssh-sig]
    [clojure.string :as str]
    [taoensso.timbre :refer [warn]]))


(defn- key-entries
  "One entry per primary key of the armored key (ring), with the fingerprints
   of the primary key and its subkeys."
  [ascii-key]
  (->> (git-gpg/pub-keys ascii-key)
       (partition-by #(.isMasterKey %))
       (partition-all 2)
       (keep (fn [[[master] subkeys]]
               (when (.isMasterKey master)
                 {:fingerprint  (git-gpg/hex-fingerprint master)
                  :fingerprints (mapv git-gpg/hex-fingerprint (cons master subkeys))
                  :key_id       (format "%016X" (.getKeyID master))
                  :user_ids     (vec (iterator-seq (.getUserIDs master)))})))))

(defn parse-keys
  "Entries for a list of ASCII armored public keys; a key that cannot be
   parsed becomes {:error message} (never matches)."
  [ascii-keys]
  (vec (mapcat (fn [ascii-key]
                 (try
                   (let [entries (key-entries (str ascii-key))]
                     (if (seq entries)
                       entries
                       [{:error "no public key found"}]))
                   (catch Exception e
                     (warn "Cannot parse an accepted GPG key:" (.getMessage e))
                     [{:error (str "cannot parse the key: " (.getMessage e))}])))
               ascii-keys)))

(defn parse-ssh-keys
  "Entries for a list of SSH public key lines; a line that is no key becomes
   {:error message} (never matches)."
  [key-lines]
  (vec (map (fn [line]
              (if-let [k (ssh-sig/parse-public-key line)]
                {:type         "ssh"
                 :fingerprint  (:fingerprint k)
                 :fingerprints [(:fingerprint k)]
                 :key_type     (:key_type k)
                 :comment      (:comment k)}
                (do (warn "Cannot parse an accepted SSH signing key:" (subs (str line) 0 (min 40 (count (str line)))))
                    {:type "ssh" :error "cannot parse the SSH public key line"})))
            key-lines)))

(defn normalize-entries
  "Entries as reported by an executor (string keys from JSON allowed), with
   comparable fingerprints (hex upper-cased, SHA256: as it is); everything
   else is dropped."
  [entries]
  (->> entries
       (filter map?)
       (mapv (fn [e]
               (let [g #(or (get e %) (get e (name %)))
                     fps (->> (or (g :fingerprints) []) (keep fingerprints/normalize) vec)]
                 (cond-> {:fingerprints fps}
                   (g :fingerprint) (assoc :fingerprint (fingerprints/normalize (g :fingerprint)))
                   (g :type)        (assoc :type (str (g :type)))
                   (g :key_type)    (assoc :key_type (str (g :key_type)))
                   (g :comment)     (assoc :comment (str (g :comment)))
                   (g :key_id)      (assoc :key_id (str (g :key_id)))
                   (g :user_ids)    (assoc :user_ids (mapv str (g :user_ids)))
                   (g :error)       (assoc :error (str (g :error)))))))))

(defn accept-all? [entries]
  (empty? entries))

(defn signature-accepted?
  "Whether a commit verified by fingerprint (nil: unsigned or not verified)
   is accepted; same rule as `cider_ci_signature_accepted`."
  [entries fingerprint]
  (or (accept-all? entries)
      (boolean (and fingerprint
                    (some #(some #{(fingerprints/normalize fingerprint)} (:fingerprints %)) entries)))))

(defn verified-fingerprint
  "The fingerprint of the accepted key that signed the commit (`git cat-file
   -p` output), or nil."
  [ascii-keys cat-file-commit]
  (some (fn [ascii-key]
          (try (git-gpg/valid-signature-fingerprint cat-file-commit ascii-key)
               (catch Exception e
                 (warn "Signature check against an accepted GPG key failed:" (.getMessage e))
                 nil)))
        ascii-keys))

(defn assert-signed!
  "Throws unless the commit is signed with one of the accepted keys: a GPG
   signature against the armored keys, an SSH signature against the SSH key
   lines. With no keys of either kind every commit is accepted."
  ([ascii-keys cat-file-commit commit-id]
   (assert-signed! ascii-keys [] cat-file-commit commit-id))
  ([ascii-keys ssh-keys cat-file-commit commit-id]
   (when (or (seq ascii-keys) (seq ssh-keys))
     (or (and (seq ascii-keys) (verified-fingerprint ascii-keys cat-file-commit))
         (and (seq ssh-keys) (ssh-sig/verify cat-file-commit ssh-keys))
         (throw (ex-info (str "The commit " commit-id " is not signed with an accepted key of this executor"
                              (cond
                                (git-gpg/extract-ascii-commit-signature cat-file-commit)
                                " (signed with another GPG key)."
                                (ssh-sig/ssh-signed? cat-file-commit)
                                (str " (signed with "
                                     (if-let [fp (:fingerprint (ssh-sig/commit-signature-info cat-file-commit))]
                                       (str "the SSH key " fp)
                                       "an SSH key that cannot be read")
                                     (if (seq ssh-keys) ", not accepted here)." "; this executor accepts no SSH keys)."))
                                :else " (unsigned)."))
                         {:commit-id commit-id ::rejected true}))))))

(defn rejected? [e]
  (boolean (::rejected (ex-data e))))
