(ns cider-ci.server.db.migrations.repair-ssh-signatures
  "Migration 48, Clojure part: until then only PGP blocks were taken out of
   a commit's gpgsig header, so an SSH-signed commit was stored as unsigned
   with the whole block left inside signed_message. Move the block into
   signature and mark the kind; nothing is verified here (that happens when
   a trusted key arrives, see repositories.commits/retroactive-verify-ssh!)."
  (:require
    [cider-ci.utils.ssh-sig :as ssh-sig]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as jdbc-rs]
    [taoensso.timbre :refer [info]]))

(defn repair! [ds]
  (let [rows (jdbc/execute! ds
               ["SELECT id, signed_message FROM commits
                 WHERE signature IS NULL AND signed_message LIKE '%BEGIN SSH SIGNATURE%'"]
               {:builder-fn jdbc-rs/as-unqualified-lower-maps})]
    (doseq [{:keys [id signed_message]} rows]
      (when-let [armored (ssh-sig/extract-armored-signature signed_message)]
        (jdbc/execute-one! ds
          ["UPDATE commits SET signature = ?, signed_message = ?, signature_type = 'ssh' WHERE id = ?"
           armored (ssh-sig/cat-file-commit-wo-signature signed_message) id])))
    (info "migration 48: SSH signatures moved out of signed_message for" (count rows) "commits")))
