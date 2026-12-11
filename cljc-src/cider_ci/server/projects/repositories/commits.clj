; Copyright © 2013 - 2016 Dr. Thomas Schank <Thomas.Schank@AlgoCon.ch>
; Licensed under the terms of the GNU Affero General Public License v3.
; See the "LICENSE.txt" file provided with this software.

(ns cider-ci.server.projects.repositories.commits
  (:refer-clojure :exclude [str keyword import])
  (:require [cider-ci.utils.core :refer [keyword str]])
  (:require
    [cider-ci.server.projects.repositories.git.commits :as git-commits]
    [cider-ci.server.projects.repositories.sql.commits :as sql.commits]
    [cider-ci.utils.git-gpg :as git-gpg]
    [cider-ci.utils.ssh-sig :as ssh-sig]
    [cider-ci.utils.system :as system]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as jdbc-rs]
    [next.jdbc.sql :refer [insert! query update!]]
    [taoensso.timbre :refer [info warn]]
    ))

;### GPG retroactive verification / revocation #################################

(defn- unverified-commits
  "The commits with a signature of `kind` and no fingerprint yet; with a
   user-id only those whose author or committer email is the user's."
  [tx kind user-id]
  (jdbc/execute! tx
    (if user-id
      [(str "SELECT id, signature, signed_message FROM commits "
            "WHERE signature IS NOT NULL AND signature_type = ? AND signature_fingerprint IS NULL "
            "AND (lower(author_email) IN "
            "  (SELECT lower(email_address) FROM email_addresses WHERE user_id = ?::uuid) "
            "OR lower(committer_email) IN "
            "  (SELECT lower(email_address) FROM email_addresses WHERE user_id = ?::uuid))")
       kind user-id user-id]
      ["SELECT id, signature, signed_message FROM commits
        WHERE signature IS NOT NULL AND signature_type = ? AND signature_fingerprint IS NULL" kind])
    {:builder-fn jdbc-rs/as-unqualified-lower-maps}))

(defn retroactive-verify!
  "For all PGP-signed commits with no fingerprint yet, check if the given key
  signed them (by matching the PGP issuer key-id) and set signature_fingerprint.
  user-id non-nil: restrict to commits whose author/committer email is in that
  user's email_addresses (i.e. a user key); nil = global key, check all commits."
  [tx ascii-key fingerprint user-id]
  (let [pkeys   (git-gpg/pub-keys ascii-key)
        key-ids (set (map #(.getKeyID %) pkeys))]
    (doseq [{:keys [id signature]} (unverified-commits tx "pgp" user-id)]
      (when-let [sigs (git-gpg/decoded-signatures signature)]
        (when (some #(key-ids (.getKeyID %)) sigs)
          (update! tx :commits {:signature_fingerprint fingerprint} ["id = ?" id]))))))

(defn- revoke-unless-remaining! [tx fingerprint table deleting-key-id]
  (jdbc/execute! tx
    [(str "UPDATE commits SET signature_fingerprint = NULL "
          "WHERE signature_fingerprint = ? "
          "AND NOT EXISTS "
          "  (SELECT 1 FROM " table " WHERE fingerprint = ? AND id != ?::uuid)")
     fingerprint fingerprint deleting-key-id]))

(defn revoke-fingerprint!
  "NULL out signature_fingerprint on commits verified by the given fingerprint,
  but only if no other gpg_keys row with the same fingerprint remains (i.e. the
  key being deleted was the sole trust anchor for that fingerprint)."
  [tx fingerprint deleting-key-id]
  (revoke-unless-remaining! tx fingerprint "gpg_keys" deleting-key-id))

;### SSH retroactive verification / revocation #################################

(defn- reassemble-commit
  "The cat-file form of a stored SSH-signed commit: the gpgsig header back in
   front of the message. The verification needs the block as git wrote it,
   indented by one space; git puts the header after the committer line."
  [signed-message armored]
  (let [header (->> (clojure.string/split-lines armored)
                    (map #(str " " %))
                    (clojure.string/join "\n")
                    (#(str "gpgsig" % "\n")))
        [head body] (clojure.string/split signed-message #"\n\n" 2)]
    (str head "\n" header "\n" body)))

(defn retroactive-verify-ssh!
  "For all SSH-signed commits with no fingerprint yet whose signature names
  the given key, verify and set signature_fingerprint. user-id as above."
  [tx public-key fingerprint user-id]
  (doseq [{:keys [id signature signed_message]} (unverified-commits tx "ssh" user-id)]
    (when (= fingerprint (:fingerprint (ssh-sig/armored-signature-info signature)))
      (if (ssh-sig/verify (reassemble-commit signed_message signature) [public-key])
        (update! tx :commits {:signature_fingerprint fingerprint} ["id = ?" id])
        (warn "SSH signature of commit" id "names the key" fingerprint "but does not verify")))))

(defn revoke-ssh-fingerprint!
  [tx fingerprint deleting-key-id]
  (revoke-unless-remaining! tx fingerprint "ssh_signing_keys" deleting-key-id))

;### create / update ###########################################################

(defn insert-submodules [tx id repository-path]
  (doseq [submodule (git-commits/get-submodules id repository-path)]
    (insert! tx :submodules
             (assoc submodule :commit_id id))))

(defn- trusted-keys
  "The keys of `table` that may verify the commit: global ones and those of
   the user owning the author's or committer's email address."
  [tx table column params]
  (->> (jdbc/execute! tx
         [(str "SELECT " column " FROM " table " "
               "WHERE user_id IS NULL "
               "OR user_id IN ("
               "  SELECT user_id FROM email_addresses "
               "  WHERE lower(email_address) IN (lower(?), lower(?)))")
          (:author_email params) (:committer_email params)]
         {:builder-fn jdbc-rs/as-unqualified-lower-maps})
       (map (keyword column))))

(defn- verify-and-store-fingerprint! [tx params repository-path]
  (when (:signature params)
    (let [id (:id params)
          cat-file-commit (:out (system/exec! ["git" "cat-file" "-p" id]
                                              {:dir repository-path}))
          fp (case (:signature_type params)
               "ssh" (ssh-sig/verify cat-file-commit (trusted-keys tx "ssh_signing_keys" "public_key" params))
               "pgp" (some #(git-gpg/valid-signature-fingerprint cat-file-commit %)
                           (trusted-keys tx "gpg_keys" "ascii_key" params))
               nil)]
      (when fp
        (sql.commits/update! tx {:signature_fingerprint fp} ["id = ?" id])))))

(defn- create [tx id repository-path]
  (let [params (git-commits/get id repository-path)
        commit (sql.commits/create! tx params)]
    (insert-submodules tx id repository-path)
    (verify-and-store-fingerprint! tx params repository-path)
    commit))

;### arcs ######################################################################

(defn find-arc [ds arc]
  (first (query ds ["SELECT * FROM commit_arcs
                    WHERE child_id = ? AND parent_id = ?",
                    (:child_id arc), (:parent_id arc)])))

(defn find-or-create-arc! [ds arc]
  (or
    (find-arc  ds arc)
    (insert! ds :commit_arcs arc)))

(defn- create-arcs [tx id repository-path]
  (loop [to-be-imported-arcs (git-commits/arcs-to-parents id repository-path)]
    (when-let [current-arc (first to-be-imported-arcs)]
      (let [parent-id (:parent_id current-arc)
            discovered-arcs (if (sql.commits/find tx parent-id)
                              []
                              (do (create tx parent-id repository-path)
                                (git-commits/arcs-to-parents parent-id repository-path)))]
        (find-or-create-arc! tx current-arc)
        (recur (concat (rest to-be-imported-arcs) discovered-arcs))))))

;### import-recursively #######################################################

(defn import-recursively [tx id repository-path]
  (or (sql.commits/find tx id)
      (let [commit (create tx id repository-path)]
        (create-arcs tx id repository-path)
        (sql.commits/update-depths tx)
        commit)))


;#### debug ###################################################################
;(logging-config/set-logger! :level :debug)
;(logging-config/set-logger! :level :info)
;(debug/debug-ns *ns*)
