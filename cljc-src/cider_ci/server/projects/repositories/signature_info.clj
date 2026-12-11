(ns cider-ci.server.projects.repositories.signature-info
  "What the pages say about a commit's signature: unsigned, signed with a
   GPG or SSH key, and whether a trusted key (and whose) verified it. For an
   SSH signature the signing key's fingerprint is known from the signature
   itself, also when no trusted key matches."
  (:require
    [cider-ci.utils.ssh-sig :as ssh-sig]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as jdbc-rs]))

(defn signature-info
  "{:is_signed :signature_type :signature_fingerprint (verified)
    :signature_key_fingerprint (SSH: as the signature says, verified or not)
    :signing_key_name :signing_key_user_id :signing_key_user_name
    :signing_key_user_login}, or nil for an unknown commit."
  [tx commit-id]
  (when-let [row (jdbc/execute-one! tx
                   ["SELECT (c.signature IS NOT NULL) AS is_signed, c.signature_type,
                            c.signature_fingerprint,
                            CASE WHEN c.signature_type = 'ssh' THEN c.signature END AS ssh_signature,
                            COALESCE(gk.name, sk.name) AS signing_key_name,
                            u.id AS signing_key_user_id,
                            u.name AS signing_key_user_name,
                            COALESCE(u.login, u.github_login) AS signing_key_user_login
                     FROM commits c
                     LEFT JOIN gpg_keys gk ON gk.fingerprint = c.signature_fingerprint
                     LEFT JOIN ssh_signing_keys sk ON sk.fingerprint = c.signature_fingerprint
                     LEFT JOIN users u ON u.id = COALESCE(gk.user_id, sk.user_id)
                     WHERE c.id = ?" commit-id]
                   {:builder-fn jdbc-rs/as-unqualified-lower-maps})]
    (-> row
        (assoc :signature_key_fingerprint
               (some-> (:ssh_signature row) ssh-sig/armored-signature-info :fingerprint))
        (dissoc :ssh_signature))))
