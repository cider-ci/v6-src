(ns cider-ci.executor.accepted-gpg-keys
  "The executor's accepted signing keys.

   GPG: a YAML (or JSON) list of ASCII armored public keys from env
   CIDER_CI_EXECUTOR_ACCEPTED_GPG_KEYS, else from
   /etc/cider-ci/accepted-gpg-keys.yml.
   SSH: a YAML (or JSON) list of public key lines (`ssh-ed25519 AAAA...
   comment`) from env CIDER_CI_EXECUTOR_ACCEPTED_SSH_SIGNING_KEYS, else from
   /etc/cider-ci/accepted-ssh-signing-keys.yml.
   With neither every commit is accepted; otherwise the commit must be signed
   with a key from either list. See cider-ci.utils.accepted-gpg-keys.

   Read on every use, like the accepted repositories, so config changes
   apply without a restart; parsing is cached by the config text. A file
   that is not a list yields one error entry, which accepts nothing; so do
   SSH keys on a host without a usable ssh-keygen."
  (:require
    [cider-ci.utils.accepted-gpg-keys :as agk]
    [cider-ci.utils.ssh-sig :as ssh-sig]
    [clj-yaml.core :as yaml]
    [clojure.java.io :as io]
    [clojure.string :as str]
    [taoensso.timbre :refer [warn]]))


(def ^:private gpg-source ["CIDER_CI_EXECUTOR_ACCEPTED_GPG_KEYS" "/etc/cider-ci/accepted-gpg-keys.yml"])
(def ^:private ssh-source ["CIDER_CI_EXECUTOR_ACCEPTED_SSH_SIGNING_KEYS" "/etc/cider-ci/accepted-ssh-signing-keys.yml"])

(defonce ^:private cache* (atom nil))

;; once per process: the tools do not change under a running executor
(defonce ^:private openssh-version* (delay (ssh-sig/openssh-version)))

(defn openssh-version
  "\"10.0\" or nil: reported to the server with every sync."
  []
  (some->> @openssh-version* (str/join ".")))

(defn- parse [source text]
  (try
    (let [data (yaml/parse-string text)]
      (cond
        (nil? data) []
        (sequential? data) (vec data)
        :else (do (warn "Accepted keys in" source "are not a list; accepting nothing")
                  ::invalid)))
    (catch Exception e
      (warn "Cannot parse accepted keys in" source ":" (.getMessage e) "; accepting nothing")
      ::invalid)))

(defn- config-text [[env-name file]]
  (if-let [env-value (System/getenv env-name)]
    [env-name env-value]
    (when (.exists (io/file file))
      [file (slurp file)])))

(defn- gpg-part [source text]
  (let [ascii-keys (when text (parse source text))]
    (if (= ::invalid ascii-keys)
      {:ascii-keys [] :entries [{:error (str "invalid configuration in " source)}]}
      {:ascii-keys (mapv str ascii-keys)
       :entries    (agk/parse-keys ascii-keys)})))

(defn- ssh-part [source text]
  (let [ssh-keys (when text (parse source text))]
    (cond
      (= ::invalid ssh-keys)
      {:ssh-keys [] :entries [{:type "ssh" :error (str "invalid configuration in " source)}]}

      (empty? ssh-keys)
      {:ssh-keys [] :entries []}

      (not (ssh-sig/ssh-keygen-usable?))
      {:ssh-keys []
       :entries  [{:type "ssh"
                   :error (str "SSH signing keys are configured, but ssh-keygen of OpenSSH "
                               (str/join "." ssh-sig/minimum-version) " or newer is needed to verify "
                               "SSH signatures (found: " (or (openssh-version) "none") ")")}]}

      :else
      {:ssh-keys (mapv str ssh-keys)
       :entries  (agk/parse-ssh-keys ssh-keys)})))

(defn current
  "{:ascii-keys [...] :ssh-keys [...] :entries [...]}; without keys all are
   empty."
  []
  (let [[gsource gtext] (config-text gpg-source)
        [ssource stext] (config-text ssh-source)
        cached @cache*]
    (if (and cached (= (:text cached) [gtext stext]))
      (:value cached)
      (let [g (gpg-part gsource gtext)
            s (ssh-part ssource stext)
            value {:ascii-keys (:ascii-keys g)
                   :ssh-keys   (:ssh-keys s)
                   :entries    (into (vec (:entries g)) (:entries s))}]
        (reset! cache* {:text [gtext stext] :value value})
        value))))

(defn entries [] (:entries (current)))

(defn assert-signed!
  "Fails closed: an invalid configuration accepts nothing."
  [{:keys [ascii-keys ssh-keys entries]} cat-file-commit commit-id]
  (when (some :error entries)
    (throw (ex-info (str "The accepted signing keys of this executor are not valid; refusing the commit " commit-id ".")
                    {:commit-id commit-id :cider-ci.utils.accepted-gpg-keys/rejected true})))
  (agk/assert-signed! ascii-keys ssh-keys cat-file-commit commit-id))
